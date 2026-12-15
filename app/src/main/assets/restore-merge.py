#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DSHA 备份恢复整理（在 rootfs 内运行，宽容优先）。

设计原则：**能恢复多少就恢复多少，绝不因为一处不认识就整包失败。**
兼容以下差异（都实测过或按用户报告覆盖）：
  · 包内布局不同：.dsh / root/.dsh / 任意层级/.dsh / stage 本身就是 .dsh 内容
  · 工作目录名不同：备份里 old-wd/.env → 落到本机当前 workdir/.env
  · 跨设备的本机路径插件：link:/root/plugin-src/x 在新机不存在 →
    优先还原工作区、插件源码和归档。无法加载时保留依赖，只隔离失效的启动项。
  · 老备份（无 manifest）：走启发式推断，不报错

用法：
  python3 restore-merge.py --stage /root/.dsha-restore-stage \
      --root /root --workdir deepseek-harness
输出：人话报告；最后一行 RESTORE_OK / RESTORE_PARTIAL / RESTORE_EMPTY。
全量 .dsh 原子提交后额外输出 RESTORE_DSH_COMMITTED，供宿主决定是否可以
轮换本机凭据；校验/rename 失败时绝不输出该标记。
"""
import hashlib
import json
import os
import re
import shutil
import sys
import tarfile
import tempfile
import time
from backup_credentials import stage_credentials

TS = time.strftime("%Y%m%d-%H%M%S")
GLOBAL_NM = (
    "/usr/local/lib/node_modules/@deepseek-ai/dsh/node_modules",
    "/usr/local/lib/node_modules",
)
PLUGIN_SRC_DIRNAME = os.path.join(".dsh", "plugin-src")
INLINE_DIRNAME = ".dsha-plugin-src"
report = []
partial = False
# 全量恢复失败时，stage 是唯一可供排查/重试的副本，绝不能在 main() 末尾清掉。
retain_stage = False
restore_committed = False


def say(msg):
    report.append(msg)


def arg(name, default=""):
    key = "--" + name
    if key in sys.argv:
        i = sys.argv.index(key)
        if i + 1 < len(sys.argv):
            return sys.argv[i + 1]
    return default


def alpha_runtime():
    """Alpha restores user data transparently and leaves plugin/profile repair to dsh."""
    return arg("alpha", "") == "1"


def local_path_dep(spec):
    if not isinstance(spec, str):
        return None
    for prefix in ("link:", "file:"):
        if spec.startswith(prefix):
            return spec[len(prefix):]
    return None


# 老版本 dsh 的配置文件名和现在不一样（config.yaml / dsh.yaml），而「刚配好
# API key 还没对话过」的备份里连 sessions 都没有。原先只认
# sessions/profiles/settings.* 四个探针，上面这两类老备份会被判成
# 「备份里没找到 .dsh」→ 配置和 API key 全丢，用户看到的就是「和老版本不兼容」。
DSH_PROBES = ("sessions", "profiles", "settings.yaml", "settings.json",
              "config.yaml", "config.json", "dsh.yaml", "dsh.json",
              ".env", "agents", "skills", "credentials.json", "auth.json",
              "mcp.json", "history", ".dsha-apikey", ".credentials.yaml")


def looks_like_dsh(path):
    """目录内容像不像 .dsh 本体。判据故意放宽 —— 漏认的代价是用户配置全丢。"""
    for probe in DSH_PROBES:
        # sessions 等公开数据在跨设备恢复时可能暂时是悬空软链；软链本身仍是
        # 有效的 dsh 布局，不能因为 exists() 跟随失败就误判整份候选为空。
        if os.path.lexists(os.path.join(path, probe)):
            return True
    return False


def count_sessions(dsh_dir):
    """数一下 .dsh 里有多少个会话文件（用于恢复前后对比）"""
    n = 0
    root = os.path.join(dsh_dir, "sessions")
    if not os.path.isdir(root):
        return 0
    for _r, _d, files in os.walk(root):
        n += sum(1 for f in files if f.startswith("session.jsonl"))
    return n


def dir_nonempty(path):
    try:
        return bool(os.listdir(path))
    except OSError:
        return False


def find_dsh_dir(stage):
    """在 stage 里定位 .dsh：优先名为 .dsh 且内容像的最浅路径；
    其次 stage 自身就是 .dsh 内容（老包/手工包）。"""
    best = None
    fallback = None
    best_depth = 10 ** 6
    for root, dirs, _files in os.walk(stage):
        dirs[:] = [d for d in dirs if d != "node_modules"]
        for d in list(dirs):
            if d != ".dsh":
                continue
            p = os.path.join(root, d)
            depth = p.count(os.sep)
            if looks_like_dsh(p) and depth < best_depth:
                best, best_depth = p, depth
            elif fallback is None and dir_nonempty(p):
                # 内容不匹配任何已知探针，但目录名就叫 .dsh 且非空 ——
                # 名字本身已是强信号，宁可多恢复一个目录，也不能漏掉用户的配置。
                fallback = p
    if best:
        return best
    if fallback:
        return fallback
    if looks_like_dsh(stage) and not os.path.isdir(os.path.join(stage, ".dsha-tools")):
        return stage
    return None


def find_env_file(stage, workdir):
    """定位备份里的 .env：优先同名工作目录下的，其次任意 .env（取最浅）。"""
    cands = []
    for root, dirs, files in os.walk(stage):
        dirs[:] = [d for d in dirs if d not in ("node_modules", ".dsh")]
        for f in files:
            if f == ".env":
                cands.append(os.path.join(root, f))
    if not cands:
        return None
    cands.sort(key=lambda p: (os.path.basename(os.path.dirname(p)) != workdir, p.count(os.sep)))
    return cands[0]


def move_aside(path):
    """把已存在的路径挪成 .pre-restore-<ts> 备份。

    rename 失败必须向上抛出：旧数据仍在原路径，任何调用方都不能用删除或覆盖
    作为兜底。用 lexists 也能保护指向已删除目标的软链。
    """
    if not os.path.lexists(path):
        return None
    bak = "%s.pre-restore-%s" % (path, TS)
    suffix = 0
    while os.path.lexists(bak):
        suffix += 1
        bak = "%s.pre-restore-%s-%d" % (path, TS, suffix)
    try:
        os.rename(path, bak)
        return bak
    except Exception as e:
        # 绝不能 rm -rf path：这里失败时 path 仍是用户唯一的完整副本。
        raise OSError("无法保留原数据（rename %s -> %s 失败）" % (path, bak)) from e


def validate_dsh_candidate(path):
    """在触碰旧 .dsh 之前验证候选目录确实是可读的 dsh 数据目录。

    这是故意的结构校验，而不是猜测/修复会话格式：新版 dsh 可能使用 zstd/packed
    session，恢复端只验证目录、已知探针和 profile JSON，绝不改写会话内容。
    """
    if not os.path.isdir(path) or os.path.islink(path):
        raise ValueError("候选 .dsh 不是独立目录")
    if not looks_like_dsh(path):
        raise ValueError("候选 .dsh 缺少可识别的数据探针")
    try:
        def walk_error(error):
            raise error

        for base, dirs, files in os.walk(path, followlinks=False, onerror=walk_error):
            # lstat 只验证 stage 中的条目本身；sessions 等指向公开目录的软链是合法布局，
            # 不跟随它们，也不因换设备后暂时悬空就改写或删除。
            for name in dirs + files:
                entry = os.path.join(base, name)
                os.lstat(entry)
                if os.path.islink(entry) and not os.readlink(entry):
                    raise ValueError("候选 .dsh 含空软链：%s" % entry)
    except (OSError, ValueError) as e:
        raise ValueError("候选 .dsh 不完整：%s" % e) from e

    profiles = os.path.join(path, "profiles")
    if os.path.isdir(profiles):
        for prof in os.listdir(profiles):
            pkg_path = os.path.join(profiles, prof, "package.json")
            if not os.path.isfile(pkg_path):
                continue
            try:
                with open(pkg_path, encoding="utf-8") as f:
                    pkg = json.load(f)
                if not isinstance(pkg, dict):
                    raise ValueError("根值不是对象")
            except (OSError, ValueError, json.JSONDecodeError) as e:
                raise ValueError("profile %s/package.json 无法读取：%s" % (prof, e)) from e
    return True


def _restore_backup_at_path(backup, dst):
    """回滚旧目录；rename 被注入失败时，以复制保留原目录和备份副本。"""
    if not backup or os.path.lexists(dst):
        return os.path.lexists(dst)
    try:
        os.rename(backup, dst)
        return True
    except BaseException:
        # 这是仅用于回滚的最后一道保险，不删除 backup；即便复制不完整，
        # 带时间戳的备份仍完整留在磁盘上供人工恢复。
        try:
            if os.path.isdir(backup) and not os.path.islink(backup):
                shutil.copytree(backup, dst, symlinks=True)
            else:
                shutil.copy2(backup, dst, follow_symlinks=False)
            return True
        except Exception:
            return False


def _alpha_quarantine_name(root):
    """Return a collision-free sibling name for legacy Alpha profile data."""
    seed = ".dsha-alpha-legacy-%s-%s" % (TS, os.getpid())
    candidate = os.path.join(root, seed)
    suffix = 0
    while os.path.lexists(candidate):
        suffix += 1
        candidate = os.path.join(root, "%s-%d" % (seed, suffix))
    return candidate


def _quarantine_alpha_profile_tree(dsh, quarantine_parent):
    """Remove legacy web/profile patch state from a disposable candidate tree.

    The caller invokes this before the candidate is renamed over the live
    ``.dsh``.  A failure therefore discards only the new copy and cannot leave
    the existing user data without its original profile.  Renaming the profile
    entries (rather than deleting or parsing package.json) preserves every
    byte for manual inspection while keeping the upstream Alpha template free
    to initialize ``profiles/web`` on first launch.
    """
    if not os.path.isdir(dsh) or os.path.islink(dsh):
        return None
    profiles = os.path.join(dsh, "profiles")
    home_patch = os.path.join(dsh, "cordis.patch.yml")
    entries = []
    if os.path.islink(profiles):
        entries.append((profiles, "profiles"))
    elif os.path.isdir(profiles):
        for name, label in (("web", "profiles-web"),
                            ("node_modules", "profiles-node_modules")):
            path = os.path.join(profiles, name)
            if os.path.lexists(path):
                entries.append((path, label))
    if os.path.lexists(home_patch):
        entries.append((home_patch, "cordis.patch.yml"))
    if not entries:
        return None
    quarantine = _alpha_quarantine_name(quarantine_parent)
    os.makedirs(quarantine)
    for source, label in entries:
        # The candidate is disposable, so same-filesystem rename is both
        # atomic and faithful for regular files, directories, and symlinks.
        os.rename(source, os.path.join(quarantine, label))
    return quarantine


def _copy_alpha_profile_quarantine(src, root):
    """Copy a partial-backup profile tree into a timestamped quarantine.

    Partial restore keeps the existing active ``.dsh`` untouched in Alpha;
    this helper still retains the requested plugin/profile bytes and publishes
    the quarantine atomically after the copy has completed.
    """
    if not os.path.lexists(src):
        return None
    final = _alpha_quarantine_name(root)
    temp = final + ".stage"
    try:
        os.makedirs(temp)
        target = os.path.join(temp, "profiles")
        if os.path.isdir(src) and not os.path.islink(src):
            shutil.copytree(src, target, symlinks=True)
        else:
            shutil.copy2(src, target, follow_symlinks=False)
        os.rename(temp, final)
        return final
    except BaseException:
        try:
            if os.path.lexists(temp):
                if os.path.isdir(temp) and not os.path.islink(temp):
                    shutil.rmtree(temp)
                else:
                    os.unlink(temp)
        except Exception:
            pass
        raise


def _copy_candidate_to_parent(src, root, alpha=False):
    """将 stage 中的候选复制到 root 同一文件系统，供最后一步原子 rename。"""
    name = ".dsh.restore-stage-%s-%s" % (TS, os.getpid())
    tmp = os.path.join(root, name)
    suffix = 0
    while os.path.lexists(tmp):
        suffix += 1
        tmp = os.path.join(root, "%s-%d" % (name, suffix))
    try:
        shutil.copytree(src, tmp, symlinks=True)
        # 旧包可能带远程登录。只合入目标设备的授权，失败时保留整份原目录。
        stage_credentials(tmp, os.path.join(root, '.dsh'), restoring=True)
        quarantine = _quarantine_alpha_profile_tree(tmp, root) if alpha else None
        validate_dsh_candidate(tmp)
        return tmp, quarantine
    except BaseException:
        # tmp 是本次新建的副本，清理它不会触及用户数据；stage 保留。
        try:
            if os.path.lexists(tmp):
                if os.path.isdir(tmp) and not os.path.islink(tmp):
                    shutil.rmtree(tmp)
                else:
                    os.unlink(tmp)
        except Exception:
            pass
        raise


SSH_TRUST_REL = os.path.join("state", "environment-ssh", "known_hosts")


def _prepare_ssh_trust_parent(dsh_dir):
    """Create an ordinary candidate path without following archive symlinks."""
    parent = dsh_dir
    for component in ("state", "environment-ssh"):
        parent = os.path.join(parent, component)
        if os.path.islink(parent) or (os.path.lexists(parent) and not os.path.isdir(parent)):
            if os.path.isdir(parent) and not os.path.islink(parent):
                shutil.rmtree(parent)
            else:
                os.unlink(parent)
        os.makedirs(parent, exist_ok=True)
    return parent


def _validate_ssh_trust_parent(dsh_dir):
    """Reject a live trust path whose ancestors redirect outside .dsh."""
    if os.path.islink(dsh_dir):
        raise ValueError("DSH 主目录是软链，已拒绝恢复 SSH known_hosts")
    parent = dsh_dir
    for component in ("state", "environment-ssh"):
        parent = os.path.join(parent, component)
        if os.path.islink(parent):
            raise ValueError("DSH SSH known_hosts 父目录是软链，已拒绝恢复")
        if os.path.lexists(parent) and not os.path.isdir(parent):
            raise ValueError("DSH SSH known_hosts 父路径不是目录，已拒绝恢复")


def preserve_ssh_trust(candidate, root, include_ssh=False):
    """Keep existing DSH trust; import archive trust only with explicit consent."""
    rel = SSH_TRUST_REL
    _prepare_ssh_trust_parent(candidate)
    _validate_ssh_trust_parent(os.path.join(root, ".dsh"))
    staged = os.path.join(candidate, rel)
    live = os.path.join(root, ".dsh", rel)
    staged_is_file = os.path.isfile(staged) and not os.path.islink(staged)
    preserve_live = not include_ssh or not staged_is_file
    if preserve_live:
        if os.path.lexists(staged):
            if os.path.isdir(staged) and not os.path.islink(staged):
                shutil.rmtree(staged)
            else:
                os.unlink(staged)
    if preserve_live and os.path.lexists(live):
        if os.path.islink(live) or not os.path.isfile(live):
            raise ValueError("现有 DSH SSH known_hosts 不是普通文件，已拒绝覆盖")
        os.makedirs(os.path.dirname(staged), exist_ok=True)
        shutil.copy2(live, staged)
    if os.path.isfile(staged) and not os.path.islink(staged):
        os.chmod(staged, 0o600)


def restore_dsh(stage, root, alpha=False, include_ssh=False):
    global partial, retain_stage, restore_committed
    src = find_dsh_dir(stage)
    if src is None:
        say("· 备份里没找到 .dsh（配置/对话）——跳过，其余内容照常恢复")
        partial = True
        retain_stage = True
        return False
    dst = os.path.join(root, ".dsh")
    try:
        validate_dsh_candidate(src)
        # 最终 rename 必须发生在 root 下；直接从 stage move 会把解压暂存目录
        # 变成半消费状态，且跨文件系统时会退化为非原子复制。
        staged, quarantine = _copy_candidate_to_parent(src, root, alpha=alpha)
        preserve_ssh_trust(staged, root, include_ssh)
        if quarantine:
            say("· Alpha 已隔离旧 web profile/plugin/bundle 到 %s，未激活旧 patch"
                % os.path.basename(quarantine))
    except BaseException as e:
        say("· .dsh 候选校验/暂存失败：%s（旧数据未改，暂存目录保留）" % e)
        partial = True
        retain_stage = True
        # KeyboardInterrupt 等中断交给上层，不能被伪装成成功恢复。
        if isinstance(e, KeyboardInterrupt):
            raise
        return False

    bak = None
    try:
        # 旧目录只在候选已经验证并复制完成后才离开原路径。
        bak = move_aside(dst)
        # dst 此时不存在，rename 是同一父目录内的原子落位。
        os.rename(staged, dst)
    except BaseException as e:
        # 若新目录落位中断/失败，先恢复旧目录；失败时保留带时间戳副本并尽力复制回
        # 原路径，绝不删除任何一份旧数据。staged 也故意不清理供排查。
        rolled_back = _restore_backup_at_path(bak, dst)
        retain_stage = True
        partial = True
        if rolled_back:
            say("· .dsh 恢复切换失败：%s（旧数据已原样保留，暂存目录保留）" % e)
        else:
            say("· .dsh 恢复切换失败：%s（旧数据备份仍在 %s，暂存目录保留）"
                % (e, os.path.basename(bak) if bak else "原路径"))
        if isinstance(e, KeyboardInterrupt):
            raise
        return False

    restore_committed = True
    say("· 已恢复 .dsh（配置 + 对话记录）%s" % ("，原数据留存在 " + os.path.basename(bak) if bak else ""))
    # 健全性对比：恢复后的会话数远少于恢复前，说明这个备份很可能不完整
    # （选错文件、备份中断都会这样）。数据其实还在 .pre-restore-* 里，
    # 但用户看到 RESTORE_OK 就以为万事大吉，过几天才发现「历史没了」，
    # 那时已经分不清该回退哪个目录了。所以这里必须说出来。
    if bak:
        old_n, new_n = count_sessions(bak), count_sessions(dst)
        if old_n > 0 and new_n * 2 < old_n:
            partial = True
            say("· ⚠ 恢复前有 %d 个对话，恢复后只剩 %d —— 这个备份可能不完整。"
                "原数据完整保留在 %s，要回退就把它改名回 .dsh"
                % (old_n, new_n, os.path.basename(bak)))
    return True


def _link_target_or_self(path):
    """目标是有效软链时给出它指向的真实路径。

    数据要落在公开目录里，保持「主体在 Documents/dshdata、私有目录只留链接」这个
    迁移后的布局 —— 直接把链接换成目录，卸载 App 时数据就又跟着私有目录一起没了。
    """
    if os.path.islink(path) and os.path.exists(path):
        try:
            return os.path.realpath(path)
        except Exception:
            return path
    return path


def _land(src, dst):
    """把 src 原子落到 dst，失败时把旧目标恢复到原路径。

    部分恢复也不能在 rename/copy 失败后把旧子树留在隐藏备份名下；先复制到同父
    目录临时名，再用 rename 落位，和全量 .dsh 采用同一条失败安全路径。
    """
    bak = move_aside(dst)
    parent = os.path.dirname(dst)
    if parent:
        os.makedirs(parent, exist_ok=True)
    tmp = dst + ".dsha-land-%s-%s" % (TS, os.getpid())
    suffix = 0
    while os.path.lexists(tmp):
        suffix += 1
        tmp = dst + ".dsha-land-%s-%s-%d" % (TS, os.getpid(), suffix)
    try:
        if os.path.isdir(src) and not os.path.islink(src):
            shutil.copytree(src, tmp, symlinks=True)
        else:
            shutil.copy2(src, tmp, follow_symlinks=False)
        os.rename(tmp, dst)
        return bak
    except BaseException:
        try:
            if os.path.lexists(tmp):
                if os.path.isdir(tmp) and not os.path.islink(tmp):
                    shutil.rmtree(tmp)
                else:
                    os.unlink(tmp)
        except Exception:
            pass
        if bak and not os.path.lexists(dst):
            _restore_backup_at_path(bak, dst)
        raise


def find_stage_dir(stage, name):
    """在 stage 里找名为 name 的目录（最浅优先）；找不到返回 None。"""
    best, best_depth = None, 10 ** 6
    for root, dirs, _files in os.walk(stage):
        dirs[:] = [d for d in dirs if d != "node_modules"]
        if name in dirs:
            p = os.path.join(root, name)
            depth = p.count(os.sep)
            if depth < best_depth:
                best, best_depth = p, depth
    return best


def restore_pub_snapshot(stage, root, only=None):
    """把包里的 .dsha-pub/<name> 写回真实位置。

    sessions / storages / attachments / settings.yaml 在设备上通常是指向内部存储
    Documents/dshdata 的**符号链接**，而 tar 默认只存链接本身（实测包里只有一行
    lrwxrwxrwx，对话一条都没进去）。同机恢复看不出问题 —— 链接指回公开目录，数据
    还在那儿；换设备恢复就是悬空链接、对话全空。备份端因此额外做了一份解引用快照，
    这里把它落回去，且优先于 .dsh/ 下的同名链接。
    """
    global partial, retain_stage
    src_dir = find_stage_dir(stage, ".dsha-pub")
    if not src_dir:
        return False
    done = []
    try:
        names = sorted(os.listdir(src_dir))
    except OSError:
        return False
    for name in names:
        if name == ".credentials.yaml" or name.startswith(".credentials.yaml."):
            continue  # 公开快照不能覆盖已过滤的私有凭据库。
        if only and name not in only:
            continue
        src = os.path.join(src_dir, name)
        dst = _link_target_or_self(os.path.join(root, ".dsh", name))
        try:
            bak = _land(src, dst)
            done.append(name + ("（原数据留存 %s）" % os.path.basename(bak) if bak else ""))
        except Exception as e:
            partial = True
            retain_stage = True
            say("· 从快照恢复 %s 失败：%s" % (name, e))
    if done:
        say("· 已从快照恢复热数据：%s" % "、".join(done))
        return True
    return False


def restore_dsh_subtree(stage, root, subdirs, alpha=False):
    """部分备份：只把指定子树合并进现有 .dsh，其余内容一律不动。

    **绝不能走 restore_dsh** —— 那是「整个 .dsh 挪走再替换」。拿一个只含对话的包
    那么做，等于把用户的配置和插件全换掉；原数据虽然留在 .pre-restore-*，但用户
    看到 RESTORE_OK 就不会去找，等发现时已经分不清该回退哪个目录。
    """
    global partial, retain_stage
    src_dsh = find_dsh_dir(stage)
    if src_dsh is None:
        return False
    dst_dsh = os.path.join(root, ".dsh")
    try:
        os.makedirs(dst_dsh, exist_ok=True)
    except OSError:
        pass
    done = 0
    for sub in subdirs:
        src = os.path.join(src_dsh, sub)
        if not os.path.lexists(src):
            continue
        if alpha and sub == "profiles":
            try:
                quarantine = _copy_alpha_profile_quarantine(src, root)
                if quarantine:
                    say("· Alpha 已将备份里的旧 profiles 隔离到 %s，未覆盖官方 profile"
                        % os.path.basename(quarantine))
                    partial = True
                    done += 1
            except Exception as e:
                partial = True
                retain_stage = True
                say("· Alpha 隔离旧 profiles 失败：%s" % e)
            continue
        if sub == 'plugin-archives':
            # 同一目录里还有本机回滚包。逐文件合并，不能把整个目录换掉。
            archive_dir = os.path.join(dst_dsh, sub)
            try:
                if os.path.islink(src) or os.path.islink(archive_dir):
                    raise ValueError('归档目录不能是软链')
                os.makedirs(archive_dir, mode=0o700, exist_ok=True)
                for filename in os.listdir(src):
                    path = os.path.join(src, filename)
                    if not filename.endswith(('.tgz', '.tar.gz')) or os.path.islink(path) or not os.path.isfile(path):
                        continue
                    target = os.path.join(archive_dir, filename)
                    with open(path, 'rb') as f:
                        digest = hashlib.file_digest(f, 'sha256').hexdigest()
                    stem = filename.split('.')[0]
                    if re.fullmatch('[0-9a-f]{64}', stem) and digest != stem:
                        raise ValueError('归档摘要不符：' + filename)
                    if os.path.isfile(target) and not os.path.islink(target):
                        with open(target, 'rb') as f:
                            if hashlib.file_digest(f, 'sha256').hexdigest() == digest:
                                continue
                    _land(path, target)
                say('· 已合并插件归档，保留本机回滚包')
            except (ValueError, OSError) as e:
                partial = True
                retain_stage = True
                say('· 插件归档合并失败，跳过后续插件覆盖：%s' % e)
                return False
            continue
        dst = _link_target_or_self(os.path.join(dst_dsh, sub))
        try:
            bak = _land(src, dst)
            say("· 已恢复 .dsh/%s%s"
                % (sub, "，原数据留存在 " + os.path.basename(bak) if bak else ""))
            done += 1
        except Exception as e:
            partial = True
            retain_stage = True
            say("· 恢复 .dsh/%s 失败：%s" % (sub, e))
    return done > 0


def restore_env(stage, root, workdir):
    global partial, retain_stage
    src = find_env_file(stage, workdir)
    if src is None:
        say("· 备份里没有 .env（API Key）——跳过（可在配置页重新填）")
        return False
    dst_dir = os.path.join(root, workdir)
    dst = os.path.join(dst_dir, ".env")
    tmp = dst + ".dsha-env-stage-%s-%s" % (TS, os.getpid())
    suffix = 0
    while os.path.lexists(tmp):
        suffix += 1
        tmp = dst + ".dsha-env-stage-%s-%s-%d" % (TS, os.getpid(), suffix)
    bak = None
    try:
        os.makedirs(dst_dir, exist_ok=True)
        # 完整复制到同父目录临时文件并落盘，再切走旧 .env；这样复制或
        # rename 任一步失败都不会把旧 API key 留成半个文件。
        with open(src, "rb") as sf, open(tmp, "xb") as tf:
            shutil.copyfileobj(sf, tf)
            tf.flush()
            os.fsync(tf.fileno())
        bak = move_aside(dst)
        try:
            os.rename(tmp, dst)
        except BaseException:
            if bak and not os.path.lexists(dst):
                _restore_backup_at_path(bak, dst)
            raise
        from_wd = os.path.basename(os.path.dirname(src))
        if from_wd and from_wd != workdir:
            say("· 已恢复 .env（备份里的工作目录是「%s」，已落到本机的「%s」%s）"
                % (from_wd, workdir,
                   "，原数据留存在 " + os.path.basename(bak) if bak else ""))
        else:
            say("· 已恢复 .env（API Key%s）"
                % ("，原数据留存在 " + os.path.basename(bak) if bak else ""))
        return True
    except BaseException as e:
        try:
            if os.path.lexists(tmp):
                if os.path.isdir(tmp) and not os.path.islink(tmp):
                    shutil.rmtree(tmp)
                else:
                    os.unlink(tmp)
        except Exception:
            pass
        say("· .env 恢复失败：%s" % e)
        partial = True
        retain_stage = True
        if isinstance(e, KeyboardInterrupt):
            raise
        return False


def valid_package_name(name):
    return isinstance(name, str) and re.fullmatch(r'(?:@[\w~-][\w.~-]*/)?[\w~-][\w.~-]*', name, re.ASCII)


def restore_inlined_plugins(stage, root):
    """兼容老包的 .dsha-plugin-src，按单个包落地，不能替换整个 @scope。"""
    global partial
    landed = {}
    src_root = find_stage_dir(stage, INLINE_DIRNAME)
    if not src_root or os.path.islink(src_root):
        return landed
    dst_root = os.path.join(root, PLUGIN_SRC_DIRNAME)
    names = []
    for entry in sorted(os.listdir(src_root)):
        path = os.path.join(src_root, entry)
        if os.path.islink(path) or not os.path.isdir(path):
            continue
        if entry.startswith('@'):
            names.extend(entry + '/' + sub for sub in os.listdir(path))
        else:
            names.append(entry)
    for name in names:
        s = os.path.join(src_root, name)
        if not valid_package_name(name) or os.path.islink(s) or not pkg_dir_ok(s, name):
            continue
        d = os.path.join(dst_root, name)
        try:
            if os.path.islink(dst_root) or os.path.islink(os.path.dirname(d)):
                raise ValueError('源码父目录不能是软链')
            _land(s, d)
            landed[name] = d
        except Exception as e:
            partial = True
            say("· 插件源码 %s 落地失败：%s" % (name, e))
    if landed:
        say("· 已从备份还原 %d 个本机插件源码：%s" % (len(landed), "、".join(sorted(landed))))
    return landed


def pkg_dir_ok(path, name=None, version=None):
    manifest = os.path.join(path, 'package.json')
    if not os.path.isfile(manifest):
        return False
    try:
        with open(manifest, encoding='utf-8') as f:
            pkg = json.load(f)
        if not isinstance(pkg, dict) or (name and pkg.get('name') != name):
            return False
        if version and pkg.get('version') != version:
            return False
        patch = ((pkg.get('dsh') or {}).get('bundle') or {}).get('patch')
        return not isinstance(patch, str) or os.path.isfile(os.path.join(path, patch))
    except (OSError, ValueError, AttributeError):
        return False


def restore_archive(path, prof_dir, name, expected=None, version=None):
    """校验 file: 归档。仅在安装实体缺失时从标准 npm 包离线补齐，不运行安装脚本。"""
    nm = os.path.join(prof_dir, 'node_modules')
    dst = os.path.join(nm, name)
    if os.path.islink(nm) or os.path.islink(os.path.dirname(dst)) or os.path.islink(path):
        raise ValueError('插件目录或归档为软链')
    stem = os.path.basename(path).split('.')[0]
    with open(path, 'rb') as f:
        digest = hashlib.file_digest(f, 'sha256').hexdigest()
    if (expected and digest != expected) or (re.fullmatch('[0-9a-f]{64}', stem) and digest != stem):
        raise ValueError('SHA-256 校验失败')
    with tarfile.open(path, 'r:gz') as archive:
        total = 0
        entries = []
        manifest = None
        for item in archive:
            total += item.size
            if total > 768 * 1024 * 1024 or len(entries) >= 50000:
                raise ValueError('插件归档过大')
            rel = item.name.removeprefix('./')
            if rel.startswith('/') or '..' in rel.split('/') or not (item.isfile() or item.isdir()):
                raise ValueError('插件归档含非法路径或非普通文件')
            entries.append((rel, item))
            if rel in ('package/package.json', 'package.json') and item.isfile():
                if manifest or item.size > 1024 * 1024:
                    raise ValueError('插件清单重复或过大')
                manifest = item
        if manifest is None:
            raise ValueError('缺少插件清单')
        with archive.extractfile(manifest) as f:
            meta = json.load(f)
        if meta.get('name') != name:
            raise ValueError('归档包名不符')
        if version and meta.get('version') != version:
            raise ValueError('归档版本与备份清单不符')
        if pkg_dir_ok(dst, name, meta.get('version')):
            return
        os.makedirs(nm, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=nm, prefix='.restore-') as temp:
            for rel, item in entries:
                if item.isdir():
                    continue
                target = os.path.join(temp, rel)
                os.makedirs(os.path.dirname(target), exist_ok=True)
                with archive.extractfile(item) as src, open(target, 'xb') as out:
                    shutil.copyfileobj(src, out)
                os.chmod(target, 0o755 if item.mode & 0o111 else 0o644)
            source = os.path.dirname(os.path.join(temp, manifest.name))
            if not pkg_dir_ok(source, name, meta.get('version')):
                raise ValueError('插件实体不完整')
            _land(source, dst)
            say('· 已从归档离线还原插件 %s' % name)


def ensure_nm_link(prof_dir, name, target):
    """在 profile 的 node_modules 里补一条指向本机插件目录的符号链接。

    只改 package.json 的 link: 路径还不够：dsh 解析 bundle 走 node 的模块解析，
    node_modules/<name> 没有条目时依然报 cannot resolve profile bundle
    （正常是 pnpm install 建的链接，恢复后还没跑过 install）。
    """
    nm = os.path.join(prof_dir, "node_modules")
    link = os.path.join(nm, name)
    try:
        if os.path.islink(nm):
            raise ValueError('node_modules 为软链，跳过写入')
        parent = os.path.dirname(link)
        if os.path.islink(parent):
            try:
                os.unlink(parent)
            except OSError:
                pass
        os.makedirs(parent, exist_ok=True)
        try:
            cur = os.readlink(link)
        except OSError:
            cur = None
        if cur is not None:
            if os.path.realpath(link) == os.path.realpath(target):
                return True
            os.unlink(link)
        elif os.path.islink(link):
            os.unlink(link)
        elif os.path.isdir(link):
            if not os.path.isfile(os.path.join(link, "package.json")):
                shutil.rmtree(link, ignore_errors=True)
            else:
                return True  # 已有实体目录（pnpm 装的真包），不动
        elif os.path.exists(link):
            os.remove(link)
        os.symlink(target, link)
        return True
    except Exception as e:
        say("· node_modules 补链失败（%s）：%s" % (name, e))
        return False


def bundle_resolvable(name, prof_dir, deps):
    if not valid_package_name(name):
        return False
    if pkg_dir_ok(os.path.join(prof_dir, "node_modules", name), name if local_path_dep(deps.get(name)) else None):
        return True
    for base in GLOBAL_NM:
        if pkg_dir_ok(os.path.join(base, name)):
            return True
    return False


def fix_profiles(root, landed, manifest=None):
    """插件实体落地后补链。依赖是安装登记，bundles 只决定是否启动。"""
    global partial
    profiles = os.path.join(root, ".dsh", "profiles")
    if not os.path.isdir(profiles) or os.path.islink(profiles):
        return
    remapped, unresolved, kept_missing, auto_installable = [], [], [], []
    snapshots = (manifest or {}).get('pluginSnapshot') or {}
    for prof in sorted(os.listdir(profiles)):
        prof_dir = os.path.join(profiles, prof)
        pkg_path = os.path.join(prof_dir, "package.json")
        if os.path.islink(prof_dir) or not os.path.isfile(pkg_path) or os.path.islink(pkg_path):
            continue
        try:
            with open(pkg_path) as f:
                pkg = json.load(f)
        except Exception as e:
            say("· profile「%s」的 package.json 读不动（%s），跳过修正" % (prof, e))
            partial = True
            continue
        snapshot = snapshots.get(prof, {}) if isinstance(snapshots, dict) else {}
        groups = {}
        for section in ('devDependencies', 'dependencies', 'optionalDependencies'):
            group = pkg.get(section)
            if isinstance(group, dict):
                groups.update({name: group for name in group})
        deps = {name: group[name] for name, group in groups.items()}
        changed = False
        for name, spec in deps.items():
            if not valid_package_name(name):
                continue
            local = local_path_dep(spec)
            installed = os.path.join(prof_dir, 'node_modules', name)
            record = snapshot.get(name) if isinstance(snapshot, dict) else None
            record = record if isinstance(record, dict) else {}
            if not local:
                if record.get('installed') and not pkg_dir_ok(installed, version=record.get('version')):
                    unresolved.append(name)
                continue
            p = os.path.normpath(os.path.join(prof_dir, local))
            if spec.startswith('file:') and p.lower().endswith(('.tgz', '.tar.gz')):
                # 旧包用原路径；外部归档和换机后的绝对路径按内容摘要定位。
                digest = record.get('sha256')
                filename = digest + '.tgz' if isinstance(digest, str) and re.fullmatch('[a-f0-9]{64}', digest) else os.path.basename(p)
                archived = os.path.join(root, '.dsh', 'plugin-archives', filename)
                target = archived if os.path.isfile(archived) else p
                try:
                    if not os.path.isfile(target):
                        raise ValueError('找不到原安装包')
                    restore_archive(target, prof_dir, name, digest, record.get('version'))
                    if target != p:
                        groups[name][name] = 'file:' + target
                        changed = True
                        remapped.append('%s→%s' % (name, target))
                except (OSError, EOFError, ValueError, tarfile.TarError, AttributeError) as e:
                    say('· %s 归档无法还原，保留安装登记和已有实体：%s' % (name, e))
                    unresolved.append(name)
                continue
            if not pkg_dir_ok(p, name, record.get('version')):
                cand = landed.get(name) or os.path.join(root, PLUGIN_SRC_DIRNAME, name)
                if not pkg_dir_ok(cand, name, record.get('version')):
                    unresolved.append(name)
                    continue
                p = cand
                groups[name][name] = 'link:' + p
                remapped.append('%s→%s' % (name, p))
                changed = True
            if not ensure_nm_link(prof_dir, name, p):
                unresolved.append(name)
        # 2. bundles 预检：解析不了的摘掉（内置插件由 App 启动时自动补回）
        dsh = pkg.get("dsh")
        prof_node = (dsh or {}).get("profile") if isinstance(dsh, dict) else None
        bundles = prof_node.get("bundles") if isinstance(prof_node, dict) else None
        if isinstance(bundles, list):
            keep = []
            for b in bundles:
                if not isinstance(b, str) or not b:
                    changed = True
                    continue
                if bundle_resolvable(b, prof_dir, deps):
                    keep.append(b)
                else:
                    kept_missing.append(b)
                    # 依赖里还留着 registry 版本号（^1.2.3 / npm:… ）→ 可以自动装回
                    spec = deps.get(b)
                    if isinstance(spec, str) and spec and local_path_dep(spec) is None:
                        auto_installable.append(b)
                    changed = True
            if keep != bundles:
                prof_node["bundles"] = keep
        if changed:
            try:
                # 原子写 + fsync：这是 profile 的核心文件，
                # 半个 JSON 会让 dsh 完全无法加载该 profile
                with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', dir=prof_dir, delete=False) as f:
                    tmp_pkg = f.name
                    json.dump(pkg, f, ensure_ascii=False, indent=2)
                    f.write("\n")
                    f.flush()
                    os.fsync(f.fileno())
                os.replace(tmp_pkg, pkg_path)
            except Exception as e:
                say("· profile「%s」写回失败：%s" % (prof, e))
                partial = True
    if remapped:
        say("· 插件路径已按本机重映射：%s" % "、".join(remapped))
    if unresolved:
        partial = True
        say("· 插件资源缺失或版本异常，已保留安装登记：%s" % "、".join(sorted(set(unresolved))))
    if kept_missing:
        partial = True
        say("· 以下插件本机缺失，已暂时从启用列表摘掉：%s" % "、".join(sorted(set(kept_missing))))
    # 机器可读：仍有 registry 版本号（^1.2.3 / npm: 之类）的缺失插件可以自动补装，
    # App 侧据此在后台静默 dsh plugin add 装回；源码彻底丢失的只能人工重装。
    if auto_installable:
        print("MISSING_PLUGINS: %s" % ",".join(sorted(set(auto_installable))))


def read_manifest(stage):
    for root_dir, dirs, files in os.walk(stage):
        dirs[:] = [d for d in dirs if d != "node_modules"]
        for f in files:
            if f == ".dsha-backup-manifest.json" or f == "backup-manifest.json":
                p = os.path.join(root_dir, f)
                try:
                    with open(p, "r", encoding="utf-8") as fh:
                        raw = fh.read().strip()
                    try:
                        return json.loads(raw)
                    except Exception:
                        cleaned = raw.replace('\\"', '"')
                        return json.loads(cleaned)
                except Exception:
                    pass
    return None


def dsh_project_key(cwd):
    """1:1 严格对齐 DSH 官方 projectKey 转义算法，用于会话目录与工作区路径映射"""
    if not cwd:
        return "--root--"
    readable = []
    separator_run = False
    for ch in cwd:
        code = ord(ch)
        if ch in ("/", "\\", ":"):
            if not separator_run:
                readable.append("-")
            separator_run = True
        elif ch != "~" and (("a" <= ch <= "z") or ("A" <= ch <= "Z") or ("0" <= ch <= "9") or ch in "._-"):
            readable.append(ch)
            separator_run = False
        else:
            readable.append("~%04X" % code)
            separator_run = False
    s = "".join(readable).lstrip("-")
    if not s:
        s = "root"
    return "--%s--" % s[:251]


def _validate_ssh_source(src):
    """Reject links and special files so archive entries cannot redirect SSH restore."""
    if not os.path.isdir(src) or os.path.islink(src):
        raise ValueError("备份 .ssh 不是独立目录")
    for base, dirs, files in os.walk(src, followlinks=False):
        for name in dirs + files:
            path = os.path.join(base, name)
            mode = os.lstat(path).st_mode
            if os.path.islink(path) or not (os.path.isdir(path) or os.path.isfile(path)):
                raise ValueError("备份 .ssh 含不安全条目：%s" % name)
    return True


def restore_dsh_ssh_trust(stage, root):
    """Restore DSH's separate known_hosts file for explicitly opted-in partial backups."""
    src_dsh = find_dsh_dir(stage)
    src = os.path.join(src_dsh, SSH_TRUST_REL) if src_dsh else ""
    if not src or not os.path.lexists(src):
        return False
    _validate_ssh_trust_parent(src_dsh)
    if os.path.islink(src) or not os.path.isfile(src):
        raise ValueError("归档中的 DSH SSH known_hosts 不是普通文件")
    dst = os.path.join(root, ".dsh", SSH_TRUST_REL)
    if os.path.lexists(dst) and (os.path.islink(dst) or not os.path.isfile(dst)):
        raise ValueError("现有 DSH SSH known_hosts 不是普通文件，已拒绝覆盖")
    _validate_ssh_trust_parent(os.path.join(root, ".dsh"))
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    temp = dst + ".restore-stage-%s-%s" % (TS, os.getpid())
    if os.path.lexists(temp):
        raise ValueError("DSH SSH known_hosts 暂存文件已存在，拒绝覆盖")
    backup = None
    try:
        with open(src, "rb") as sf, open(temp, "xb") as tf:
            shutil.copyfileobj(sf, tf)
            tf.flush()
            os.fsync(tf.fileno())
        os.chmod(temp, 0o600)
        backup = move_aside(dst)
        try:
            os.rename(temp, dst)
        except BaseException:
            if backup:
                _restore_backup_at_path(backup, dst)
            raise
        say("· 已恢复 DSH SSH known_hosts（权限 600）"
            + ("；原文件保留在 " + os.path.basename(backup) if backup else ""))
        return True
    except BaseException:
        if backup and not os.path.lexists(dst):
            _restore_backup_at_path(backup, dst)
        if os.path.lexists(temp):
            os.unlink(temp)
        raise


def restore_ssh(stage, root, manifest, full_restore=False):
    """Restore explicitly opted-in SSH data transactionally, preserving old keys."""
    global partial, retain_stage
    if not isinstance(manifest, dict) or manifest.get("includeSshKey") is not True:
        return False
    src = os.path.join(stage, ".ssh")
    dst = os.path.join(root, ".ssh")
    temp = os.path.join(root, ".ssh.restore-stage-%s-%s" % (TS, os.getpid()))
    if not os.path.lexists(src):
        src_dsh = find_dsh_dir(stage)
        trust_src = os.path.join(src_dsh, SSH_TRUST_REL) if src_dsh else ""
        if trust_src and os.path.isfile(trust_src) and not os.path.islink(trust_src):
            if not full_restore:
                restore_dsh_ssh_trust(stage, root)
            say("· 备份只包含 DSH SSH known_hosts，没有标准 .ssh 目录")
            return True
        raise ValueError("清单声明包含 SSH，但归档中缺少 .ssh 与 DSH known_hosts")
    _validate_ssh_source(src)
    if os.path.lexists(dst) and (os.path.islink(dst) or not os.path.isdir(dst)):
        raise ValueError("现有 .ssh 不是独立目录，已拒绝覆盖")
    if os.path.lexists(temp):
        raise ValueError("SSH 暂存目录已存在，拒绝覆盖")

    backup = None
    ssh_committed = False
    try:
        shutil.copytree(src, temp, symlinks=False,
                        ignore=shutil.ignore_patterns("askpass.sh", "dsha-ssh.py"))
        for base, dirs, files in os.walk(temp):
            os.chmod(base, 0o700)
            for name in files:
                path = os.path.join(base, name)
                mode = 0o644 if name.endswith(".pub") else 0o600
                os.chmod(path, mode)
        validate_temp = os.path.isdir(temp) and not os.path.islink(temp)
        if not validate_temp:
            raise ValueError("SSH 暂存目录校验失败")
        backup = move_aside(dst)
        try:
            os.rename(temp, dst)
        except BaseException:
            if backup:
                _restore_backup_at_path(backup, dst)
            raise
        ssh_committed = True
        say("· 已恢复 SSH 主机配置与密钥，归档 askpass.sh / dsha-ssh.py 已丢弃，权限已收紧为目录 700、私钥 600、公钥 644"
            + ("；原 .ssh 保留在 " + os.path.basename(backup) if backup else ""))
        if not full_restore:
            restore_dsh_ssh_trust(stage, root)
        config = os.path.join(dst, "config")
        if os.path.isfile(config):
            with open(config, "r", encoding="utf-8", errors="replace") as fh:
                legacy = any(("stricthostkeychecking no" in line.lower()
                              or "userknownhostsfile /dev/null" in line.lower())
                             for line in fh)
            if legacy:
                say("· SSH 配置仍含旧版 StrictHostKeyChecking no / UserKnownHostsFile /dev/null；未自动改写，请用户检查")
        return True
    except BaseException as e:
        if ssh_committed:
            partial = True
            retain_stage = True
            say("· 标准 .ssh 已提交，但 DSH SSH known_hosts 或配置诊断失败；原 .ssh 备份仍保留：%s" % e)
            if isinstance(e, KeyboardInterrupt):
                raise
            return True
        if backup and not os.path.lexists(dst):
            if not _restore_backup_at_path(backup, dst):
                raise OSError("SSH 发布失败；原数据仍保留在 %s；原因：%s"
                              % (os.path.basename(backup), e)) from e
        if os.path.lexists(temp):
            if os.path.isdir(temp) and not os.path.islink(temp):
                shutil.rmtree(temp, ignore_errors=True)
            else:
                os.unlink(temp)
        raise


def restore_workspaces(stage, root):
    """全量恢复：将备份包内的 .dsha-workspaces 恢复到实际工作区目录。
    智能兼容跨设备路径与原生 Linux / 手机共享双轨：
    若原路径存在且可写（含原生 Linux /root/workspaces 路径）则完整恢复（含软链接）；
    若换机后原路径不可写，则安全迁移至本机共享存储（/sdcard/Download/DSHA/<title>）；
    若路径发生迁移，自动自愈重映射 .dsh/sessions/ 下的会话目录，确保对话历史绝不丢失！
    """
    ws_stage = os.path.join(stage, ".dsha-workspaces")
    if not os.path.isdir(ws_stage):
        ws_stage = os.path.join(stage, "workspaces")
        if not os.path.isdir(ws_stage):
            return False

    meta_file = os.path.join(ws_stage, "meta.json")
    meta = {}
    if os.path.isfile(meta_file):
        try:
            with open(meta_file, "r", encoding="utf-8") as f:
                meta = json.load(f)
        except Exception:
            pass

    ws_json_path = os.path.join(root, ".dsh", "storages", "workspace.json")
    ws_data = None
    if os.path.isfile(ws_json_path):
        try:
            with open(ws_json_path, "r", encoding="utf-8") as f:
                ws_data = json.load(f)
        except Exception:
            pass

    sessions_dir = os.path.join(root, ".dsh", "sessions")
    restored = []
    restored_real_paths = set()
    first_active_path = None
    try:
        entries = os.listdir(ws_stage)
    except OSError:
        return False

    for wid in entries:
        wid_dir = os.path.join(ws_stage, wid)
        if not os.path.isdir(wid_dir) or wid == "meta.json":
            continue
        info = meta.get(wid, {})
        orig_path = info.get("orig_path")
        title = info.get("title", "工作区")

        target_path = orig_path
        can_write = False
        if target_path and target_path.startswith("/") and target_path not in ("/", "/root", "/sdcard", "/storage/emulated/0"):
            try:
                os.makedirs(target_path, exist_ok=True)
                probe = os.path.join(target_path, ".dsha-write-test-%s" % os.getpid())
                with open(probe, "w") as pf:
                    pf.write("ok")
                os.remove(probe)
                can_write = True
            except Exception:
                can_write = False

        if not can_write:
            target_path = os.path.join("/sdcard/Download/DSHA", title)
            try:
                os.makedirs(target_path, exist_ok=True)
            except Exception as e:
                say("· 恢复工作区「%s」目录失败（%s）：%s" % (title, target_path, e))
                continue

        real_target = os.path.realpath(target_path)
        if real_target in restored_real_paths:
            say("· 工作区目标路径 %s 已恢复过，跳过冗余解压" % target_path)
            continue
        restored_real_paths.add(real_target)

        try:
            shutil.copytree(wid_dir, target_path, dirs_exist_ok=True)
            restored.append("%s → %s" % (title, target_path))
            if not first_active_path:
                first_active_path = target_path

            # 关键：路径发生迁移自愈，同步把会话目录重定向对齐，防对话历史丢失
            if orig_path and target_path and orig_path.rstrip("/") != target_path.rstrip("/"):
                orig_key = dsh_project_key(orig_path)
                target_key = dsh_project_key(target_path)
                if orig_key != target_key and os.path.isdir(sessions_dir):
                    src_sess = os.path.join(sessions_dir, orig_key)
                    dst_sess = os.path.join(sessions_dir, target_key)
                    if os.path.isdir(src_sess) and not os.path.isdir(dst_sess):
                        try:
                            os.rename(src_sess, dst_sess)
                            say("· 已自动自愈会话历史映射：%s → %s" % (orig_key, target_key))
                        except Exception as se:
                            say("· 迁移会话目录失败: %s" % se)

            if ws_data:
                tbl = ws_data.setdefault("tables", {}).setdefault("workspaces", {})
                if wid in tbl:
                    tbl[wid]["path"] = target_path
        except Exception as e:
            say("· 恢复工作区「%s」文件失败：%s" % (title, e))

    if ws_data and restored:
        try:
            with open(ws_json_path, "w", encoding="utf-8") as f:
                json.dump(ws_data, f, ensure_ascii=False, indent=2)
        except Exception as e:
            say("· 同步工作区注册表路径失败: %s" % e)

    # 写入当前活跃工作区标记，供 APK 恢复完成后自动对齐当前工作区
    if first_active_path:
        try:
            marker = os.path.join(root, ".dsh", ".dsha_restored_active_workdir")
            with open(marker, "w", encoding="utf-8") as mf:
                mf.write(first_active_path)
        except Exception:
            pass

    if restored:
        say("· 已恢复工作区代码与文件：%s" % "；".join(restored))
        return True
    return False


def heal_plugin_links(root):
    """恢复完成后在 Linux 原生层自动为所有内置与第三方插件补齐软链，彻底根除 ERR_MODULE_NOT_FOUND。"""
    target_nm = "/usr/local/lib/node_modules/@deepseek-ai/dsh/node_modules/@deepseek-ai"
    global_nm = "/usr/local/lib/node_modules"
    prof_nm = os.path.join(root, ".dsh", "profiles", "web", "node_modules")
    try:
        os.makedirs(prof_nm, exist_ok=True)
        os.makedirs(global_nm, exist_ok=True)
    except Exception:
        pass

    # 1. 修复第三方插件 (如 dsh-agy, @easytz/dsh-git)
    src_dir = os.path.join(root, ".dsh", "plugin-src")
    if os.path.isdir(src_dir):
        try:
            entries = os.listdir(src_dir)
        except Exception:
            entries = []
        for name in entries:
            p = os.path.join(src_dir, name)
            if not os.path.isdir(p):
                continue

            # 支持 @scope 组织命名空间包 (如 @easytz/dsh-git)
            if name.startswith("@"):
                g_scope = os.path.join(global_nm, name)
                p_scope = os.path.join(prof_nm, name)
                for s_dir in (g_scope, p_scope):
                    if os.path.islink(s_dir):
                        try:
                            os.unlink(s_dir)
                        except OSError:
                            pass
                    os.makedirs(s_dir, exist_ok=True)
                for sub in os.listdir(p):
                    sub_p = os.path.join(p, sub)
                    if not os.path.isdir(sub_p) or not os.path.isfile(os.path.join(sub_p, "package.json")):
                        continue
                    _force_symlink(sub_p, os.path.join(g_scope, sub))
                    _force_symlink(sub_p, os.path.join(p_scope, sub))
                    sub_nm = os.path.join(sub_p, "node_modules", "@deepseek-ai")
                    if os.path.islink(sub_nm):
                        try:
                            os.unlink(sub_nm)
                        except Exception:
                            pass
                continue

            # 普通非 scope 插件
            _force_symlink(p, os.path.join(global_nm, name))
            _force_symlink(p, os.path.join(prof_nm, name))
            p_nm = os.path.join(p, "node_modules", "@deepseek-ai")
            if os.path.islink(p_nm):
                try:
                    os.unlink(p_nm)
                except Exception:
                    pass

    # 2. 修复内置插件
    for name in ["dsh-device-shell-guide", "dsh-status-overlay", "dsh-task-notifier", "dsh-web-mobile"]:
        p = os.path.join(root, "dsha-" + (name[4:] if name.startswith("dsh-") else name))
        if not os.path.isdir(p):
            continue
        _force_symlink(p, os.path.join(global_nm, name))
        _force_symlink(p, os.path.join(prof_nm, name))
        p_nm = os.path.join(p, "node_modules")
        if os.path.islink(p_nm):
            try: os.unlink(p_nm)
            except Exception: pass
        try: os.makedirs(p_nm, exist_ok=True)
        except Exception: pass
        _force_symlink(target_nm, os.path.join(p_nm, "@deepseek-ai"))


def _force_symlink(target, link_path):
    try:
        # 旧 plugin-src / 内置副本不得覆盖已恢复的 pnpm 实体或有效工作区链接。
        if os.path.exists(link_path):
            return
        parent = os.path.dirname(link_path)
        if os.path.islink(parent):
            try:
                os.unlink(parent)
            except OSError:
                pass
        os.makedirs(parent, exist_ok=True)
        if os.path.islink(link_path):
            if os.readlink(link_path) == target:
                return
            os.unlink(link_path)
        os.symlink(target, link_path)
    except Exception:
        pass


def purge_legacy_symlinks(root):
    """清除从旧包 (com.dsh.client) 备份恢复带来的失效软链与坏链，让 Native 原生硬链接与标准包接管。"""
    dsh_dir = os.path.join(root, ".dsh")
    if not os.path.isdir(dsh_dir):
        return
    cleaned = 0
    for base, dirs, files in os.walk(dsh_dir, followlinks=False):
        for name in list(dirs) + list(files):
            entry = os.path.join(base, name)
            if os.path.islink(entry):
                try:
                    target = os.readlink(entry)
                    if "com.dsh.client" in target or "/data/data/com.dsh.client" in target or "/data/user/0/com.dsh.client" in target:
                        os.unlink(entry)
                        cleaned += 1
                        continue
                    if not os.path.exists(entry):
                        os.unlink(entry)
                        cleaned += 1
                        continue
                except Exception:
                    pass
    if cleaned > 0:
        say("· 已清理 %d 处旧版 PRoot (com.dsh.client) 带来的失效软链，由 Native 原生硬链接接管" % cleaned)


def ensure_workspace_dirs(root):
    """恢复后按 workspace.json 里的工作区路径补建目录，防止 dsh 剪会话。

    dsh 对每个会话做 cwd 校验：cwd 对应的目录必须真实存在，否则该会话会被
    从 workspace.json 注册表除名（文件还在，界面里对话消失）。备份只带 .dsh
    （会话数据），不带工作区工作目录 —— 换机/重装恢复后目录缺失就会触发这个
    剪枝。这里把注册表引用的路径补建出来，让校验通过、会话得以保留。
    """
    ws_path = os.path.join(root, ".dsh", "storages", "workspace.json")
    try:
        with open(ws_path, "r", encoding="utf-8") as fh:
            data = json.load(fh)
    except Exception as e:
        say("· 补建工作区目录跳过（无 workspace.json）：%s" % e)
        return False
    created = []
    workspaces = (data.get("tables") or {}).get("workspaces") or {}
    for _wid, rec in workspaces.items():
        path = (rec or {}).get("path")
        if not path or not path.startswith("/"):
            continue
        try:
            os.makedirs(path, exist_ok=True)
            created.append(path)
        except OSError as e:
            say("· 补建工作区目录失败 %s：%s" % (path, e))
    if created:
        say("· 已补建工作区目录（防 dsh 剪会话）：%s" % "、".join(sorted(set(created))))
        return True
    return False


def _safe_copy_or_link(src, dst):
    """安全覆盖拷贝或创建软链，遇到已存在的软链原子替换，绝不抛 File exists 异常"""
    try:
        if os.path.islink(src):
            linkto = os.readlink(src)
            if os.path.lexists(dst):
                try:
                    os.unlink(dst)
                except Exception:
                    pass
            os.symlink(linkto, dst)
        elif os.path.isdir(src):
            if os.path.islink(dst) or os.path.isfile(dst):
                try:
                    os.unlink(dst)
                except Exception:
                    pass
            os.makedirs(dst, exist_ok=True)
            for item in os.listdir(src):
                _safe_copy_or_link(os.path.join(src, item), os.path.join(dst, item))
        else:
            if os.path.islink(dst) or os.path.isdir(dst):
                try:
                    if os.path.islink(dst) or os.path.isfile(dst):
                        os.unlink(dst)
                    else:
                        shutil.rmtree(dst)
                except Exception:
                    pass
            shutil.copy2(src, dst)
    except Exception:
        pass


def sync_agents_skills(root):
    """双向兼容 ~/.agents/skills（第三方 CLI / REA 等生态使用）"""
    skills_dir = os.path.join(root, ".dsh", "skills")
    agents_dir = os.path.join(root, ".agents")
    agents_skills = os.path.join(agents_dir, "skills")
    if os.path.isdir(skills_dir) and os.path.isdir(agents_dir):
        try:
            os.makedirs(agents_skills, exist_ok=True)
            for s in os.listdir(skills_dir):
                asp = os.path.join(agents_skills, s)
                if not os.path.lexists(asp):
                    try:
                        os.symlink(os.path.join(skills_dir, s), asp)
                    except Exception:
                        pass
        except Exception:
            pass


def restore_tools(stage, root):
    """工具、技能与 MCP 独立恢复：
    在新 RootFS 底座中免联网瞬间还原技能、自定义 CLI 脚本、npm 全局扩展包与 Python 依赖库。
    严格保护新底座自身的核心运行时（Node/pnpm/dsh 官方底包不被覆盖）。
    """
    tools_dir = os.path.join(stage, ".dsha-tools")
    if not os.path.isdir(tools_dir):
        tools_dir = stage

    # 1. 恢复技能（Skills）
    skills_src = os.path.join(tools_dir, "skills")
    n_skills = 0
    if os.path.isdir(skills_src):
        skills_dst = os.path.join(root, ".dsh", "skills")
        os.makedirs(skills_dst, exist_ok=True)
        for s in os.listdir(skills_src):
            sp = os.path.join(skills_src, s)
            dp = os.path.join(skills_dst, s)
            if os.path.isdir(sp) or os.path.islink(sp):
                _safe_copy_or_link(sp, dp)
                n_skills += 1
        say("· 已恢复 %d 个技能实体到 %s" % (n_skills, skills_dst))
        sync_agents_skills(root)

    # 2. 恢复自定义脚本与可执行文件到 /usr/local/bin
    bin_src = os.path.join(tools_dir, "bin")
    bin_dst = "/usr/local/bin"
    n_bins = 0
    if os.path.isdir(bin_src) and os.path.isdir(bin_dst):
        for b in os.listdir(bin_src):
            src_f = os.path.join(bin_src, b)
            dst_f = os.path.join(bin_dst, b)
            if os.path.isfile(src_f):
                shutil.copy2(src_f, dst_f)
                try:
                    os.chmod(dst_f, 0o755)
                except Exception:
                    pass
                n_bins += 1

    # 重建自定义软链
    links_file = os.path.join(tools_dir, "bin-links.json")
    if os.path.isfile(links_file):
        try:
            with open(links_file, "r", encoding="utf-8") as f:
                bin_links = json.load(f)
            for name, target in bin_links.items():
                target_bin = os.path.join(bin_dst, name)
                if not os.path.lexists(target_bin) or os.path.islink(target_bin):
                    try:
                        if os.path.lexists(target_bin):
                            os.unlink(target_bin)
                        os.symlink(target, target_bin)
                        n_bins += 1
                    except Exception:
                        pass
        except Exception:
            pass
    if n_bins > 0:
        say("· 已恢复 %d 个工具可执行文件与软链接到 %s" % (n_bins, bin_dst))

    # 3. 恢复后装 npm 扩展模块（保护官方底座）
    nm_src = os.path.join(tools_dir, "node_modules")
    nm_dst = "/usr/local/lib/node_modules"
    n_nm = 0
    BASE_PROTECTED = {"@deepseek-ai", "npm", "corepack"}
    if os.path.isdir(nm_src) and os.path.isdir(nm_dst):
        for item in os.listdir(nm_src):
            if item in BASE_PROTECTED:
                continue
            src_pkg = os.path.join(nm_src, item)
            dst_pkg = os.path.join(nm_dst, item)
            if item.startswith("@") and os.path.isdir(src_pkg):
                os.makedirs(dst_pkg, exist_ok=True)
                for sub in os.listdir(src_pkg):
                    s_sub = os.path.join(src_pkg, sub)
                    d_sub = os.path.join(dst_pkg, sub)
                    if not (item == "@deepseek-ai" and sub == "dsh"):
                        _safe_copy_or_link(s_sub, d_sub)
                        n_nm += 1
            else:
                _safe_copy_or_link(src_pkg, dst_pkg)
                n_nm += 1
        # 补全 bin 软链（例如 ocr, mcp-remote 等）
        for item in ["@alibaba-group/open-code-review", "mcp-remote"]:
            pkg_json = os.path.join(nm_dst, item, "package.json")
            if os.path.isfile(pkg_json):
                try:
                    with open(pkg_json, "r", encoding="utf-8") as f:
                        data = json.load(f)
                    bins = data.get("bin", {})
                    if isinstance(bins, str):
                        bins = {data.get("name", item).split("/")[-1]: bins}
                    if isinstance(bins, dict):
                        for bname, bentry in bins.items():
                            link_dst = os.path.join(bin_dst, bname)
                            target_rel = os.path.normpath(os.path.join("../lib/node_modules", item, bentry))
                            if not os.path.lexists(link_dst) or os.path.islink(link_dst):
                                try:
                                    if os.path.lexists(link_dst):
                                        os.unlink(link_dst)
                                    os.symlink(target_rel, link_dst)
                                    real_entry = os.path.join(nm_dst, item, bentry)
                                    if os.path.isfile(real_entry):
                                        os.chmod(real_entry, 0o755)
                                except Exception:
                                    pass
                except Exception:
                    pass
        if n_nm > 0:
            say("· 已恢复 %d 个 npm 工具扩展包，自动修补全局 CLI 链接" % n_nm)

    # 4. 恢复 Python 依赖库实体
    py_src = os.path.join(tools_dir, "python-packages")
    if os.path.isdir(py_src):
        py_targets = [
            "/usr/local/lib/python3.12/dist-packages",
            "/usr/local/lib/python3/dist-packages"
        ]
        target_found = None
        for pt in py_targets:
            if os.path.isdir(pt):
                target_found = pt
                break
        if target_found:
            _safe_copy_or_link(py_src, target_found)
            say("· 已恢复 Python 依赖库实体到 %s（免网络 pip 安装）" % target_found)

    # 5. 恢复 MCP 凭据与配置
    mcp_src = os.path.join(tools_dir, "mcp")
    if os.path.isdir(mcp_src):
        for f in os.listdir(mcp_src):
            src_f = os.path.join(mcp_src, f)
            if f == ".penpot_token":
                for target_p in ["/sdcard/Download/DSHA/工作区/.penpot_token", os.path.join(root, ".penpot_token")]:
                    try:
                        shutil.copy2(src_f, target_p)
                    except Exception:
                        pass
            elif f == "mcp.json":
                try:
                    shutil.copy2(src_f, os.path.join(root, ".dsh", "mcp.json"))
                except Exception:
                    pass
        say("· 已恢复 MCP 相关凭据与配置文件")

    # 6. 环境健康自检
    health = []
    if shutil.which("ocr"):
        health.append("ocr(代码审查)")
    if shutil.which("trafilatura"):
        health.append("trafilatura(网页解析)")
    if shutil.which("pdf2txt.py"):
        health.append("pdf2txt(PDF解析)")
    try:
        import subprocess
        subprocess.check_call(["python3", "-c", "import pypdf, docx, bs4"], stderr=subprocess.DEVNULL)
        health.append("Python文档解析库")
    except Exception:
        pass
    if health:
        say("· 工具自检成功，可用组件：%s" % "、".join(health))

    return True


def main():
    global partial, retain_stage, restore_committed
    # 脚本通常每次只运行一次，但测试/嵌入调用可能复用解释器；状态不能跨恢复串线。
    report.clear()
    partial = False
    retain_stage = False
    restore_committed = False
    stage = arg("stage", "/root/.dsha-restore-stage")
    root = arg("root", "/root")
    workdir = arg("workdir", "deepseek-harness") or "deepseek-harness"
    alpha = alpha_runtime()
    if not os.path.isdir(stage):
        print("恢复失败：解压目录不存在（%s）" % stage)
        print("RESTORE_EMPTY")
        return 1
    # stage 必须是独立解压目录；把 root 或现有 .dsh 当 stage 会让末尾清理误删用户数据。
    stage_real = os.path.realpath(stage)
    root_real = os.path.realpath(root)
    if stage_real in (root_real, os.path.join(root_real, ".dsh")):
        retain_stage = True
        print("恢复失败：解压暂存目录不能指向 root 或现有 .dsh（%s）" % stage)
        print("RESTORE_EMPTY")
        return 1
    man = read_manifest(stage)
    # 备份范围的判定顺序：清单里的 scope 最权威（备份时写下的事实）→ App 从文件名
    # 推断出来的 --scope 兜底（老包没有清单，或用户重命名过文件）→ 最后缺省 full
    # （老备份的语义就是全量）。反过来让 --scope 覆盖清单是不对的：文件名可以被改，
    # 清单不会。
    manifest_scope = (man.get("scope") if man else "")
    if not manifest_scope and os.path.isdir(os.path.join(stage, ".dsha-tools")):
        manifest_scope = "tools"
    if man is not None and manifest_scope is not None:
        manifest_scope = str(manifest_scope).strip()
        if manifest_scope and manifest_scope not in ("full", "sessions", "settings", "plugins", "tools"):
            # A manifest is an explicit claim about the archive.  Never turn an
            # unknown claim into a full restore, because that could overwrite
            # unrelated user data.  Keep the isolated stage for diagnosis.
            retain_stage = True
            say("· 备份范围无法识别：%s；现有数据未覆盖" % manifest_scope[:64])
            print("\n".join(report))
            print("RESTORE_SCOPE_UNKNOWN")
            print("RESTORE_EMPTY")
            return 1
    scope = ((manifest_scope if man else "") or arg("scope", "") or "full").strip() or "full"
    if man:
        say("· 备份来自 App %s / dsh %s（格式 v%s）"
            % (man.get("appVersion", "?"), man.get("dshVersion", "?"), man.get("formatVersion", "?")))
    else:
        say("· 老备份（无清单文件），按内容自动识别恢复")

    if scope == "tools":
        say("· 这是「工具、技能与 MCP」备份：恢复技能实体、自定义脚本、npm 工具与 Python 依赖库")
        ok_dsh = restore_tools(stage, root)
    elif scope == "sessions":
        say("· 这是「只对话」备份：只覆盖对话记录、会话索引与图片文件附件，配置与插件保持现状")
        ok_dsh = restore_dsh_subtree(stage, root, ["sessions", "storages", "attachments"], alpha=alpha)
        # 快照后跑：它才是真数据（.dsh/sessions 等在设备上多半只是个软链）
        ok_dsh = restore_pub_snapshot(stage, root, only=["sessions", "storages", "attachments"]) or ok_dsh
    elif scope == "settings":
        say("· 这是「只设置」备份：只覆盖 settings.yaml，聊天记录与插件保持现状")
        ok_dsh = restore_dsh_subtree(stage, root, ["settings.yaml"], alpha=alpha)
        ok_dsh = restore_pub_snapshot(stage, root, only=["settings.yaml"]) or ok_dsh
    elif scope == "plugins":
        say("· 这是「只插件」备份：只覆盖插件，对话与配置保持现状")
        subdirs = ['profiles'] if alpha else [
            'plugin-archives', 'plugin-src', 'plugin-sources.json', 'plugins',
            'installed-plugins.json', 'profiles']
        ok_dsh = restore_dsh_subtree(stage, root, subdirs, alpha=alpha)
        if alpha:
            say("· Alpha 不把旧 profile/plugin/bundle 激活，已保留在隔离目录供排查")
    else:
        ok_dsh = restore_dsh(stage, root, alpha=alpha,
                             include_ssh=bool(man and man.get("includeSshKey") is True))
        if ok_dsh:
            restore_env(stage, root, workdir)
            if alpha:
                say("· Alpha 保留会话/设置原字节；旧 web profile/plugin/bundle 已隔离，交由官方 dsh 初始化")
            # 全量也要落快照：.dsh 里的 sessions 等可能只是软链
            restore_pub_snapshot(stage, root)
            # 恢复工作区代码与文件
            restore_workspaces(stage, root)
        else:
            # 候选校验/切换失败时，旧 .dsh 仍是用户唯一可启动的数据；任何后续
            # merge、插件修补或快照落位都可能改写它，所以这里必须全部跳过。
            say("· 因 .dsh 未安全落位，跳过 .env、插件和快照合并")
    # 无论全量/部分恢复，只要 .dsh 落位了就补建工作区目录：dsh 启动时会按
    # cwd 校验每个会话，工作目录缺失会把恢复的会话从注册表剪掉（文件还在但
    # 界面里消失）。备份只带 .dsh、不带工作目录，这一步必须在 dsh 启动前做。
    if ok_dsh and os.path.isdir(os.path.join(root, ".dsh")):
        restore_plugins = scope in ('full', 'plugins') and not alpha
        if restore_plugins:
            landed = restore_inlined_plugins(stage, root)
        purge_legacy_symlinks(root)
        ensure_workspace_dirs(root)
        if restore_plugins:
            fix_profiles(root, landed, man)
            heal_plugin_links(root)
            print('RESTORE_PLUGIN_LINKS')
        sync_agents_skills(root)
    # SSH material is restored only after the selected backup scope committed successfully.
    # Legacy archives and backups without explicit consent leave the live .ssh untouched.
    if man and man.get("includeSshKey") is True:
        if ok_dsh:
            try:
                restore_ssh(stage, root, man, full_restore=(scope == "full"))
            except BaseException as e:
                partial = True
                retain_stage = True
                say("· SSH 恢复失败，原 .ssh 保留：%s" % e)
                if isinstance(e, KeyboardInterrupt):
                    raise
        else:
            partial = True
            say("· 主备份未成功落地，跳过 SSH 恢复；现有 .ssh 未改动")
    if not retain_stage:
        try:
            shutil.rmtree(stage, ignore_errors=True)
        except Exception:
            pass
    else:
        say("· 恢复未完成：保留解压暂存目录 %s 供排查/重试" % stage)
    text = "\n".join(report)
    # 失败时旧 .dsh 必须原样保留，不能为了写报告再改动它；把诊断写进 stage。
    try:
        report_dir = os.path.join(stage, ".dsha-restore-report") if retain_stage else os.path.join(root, ".dsh")
        rp = os.path.join(report_dir, "restore-report.txt")
        if retain_stage:
            os.makedirs(report_dir, exist_ok=True)
        if os.path.isdir(report_dir):
            with open(rp, "a") as f:
                f.write("== 恢复 %s ==\n%s\n" % (TS, text))
    except Exception:
        pass
    print(text)
    # 宿主只有在全量 .dsh 已经完成候选校验并原子落位后，才可以轮换旧设备
    # 的本机凭据或做后续迁移。RESTORE_PARTIAL 既可能表示「已提交但部分内容
    # 缺失」，也可能表示「根本没有提交」；不能只看结果级别判断。
    if restore_committed:
        print("RESTORE_DSH_COMMITTED")
    if not ok_dsh:
        if scope == "full":
            print("RESTORE_DSH_NOT_COMMITTED")
        # Keep the historical result token for callers; the separate
        # RESTORE_DSH_COMMITTED marker above tells the host whether it is safe
        # to rotate local credentials or run post-restore migration.
        print("RESTORE_PARTIAL" if report else "RESTORE_EMPTY")
    else:
        print("RESTORE_PARTIAL" if partial else "RESTORE_OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
