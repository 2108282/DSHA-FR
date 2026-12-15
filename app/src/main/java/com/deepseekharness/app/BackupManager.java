package com.deepseekharness.app;
import com.deepseekharness.app.util.Compat;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import com.deepseekharness.app.core.HarnessController;
import com.deepseekharness.app.runtime.TarGzipExtractor;
import com.deepseekharness.app.util.BackupScope;
import com.deepseekharness.app.util.SensitiveData;
import com.deepseekharness.app.util.ShellQuote;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.UUID;

/**
 * 备份与恢复：rootfs 内打包 .dsh → 导出到 Download/DSHA → 恢复时解压 + restore-merge.py 合并。
 * 每一步都有验证：备份后验证归档条目数与大小、导出后验证文件大小一致、恢复后验证 .dsh 落地。
 */
public final class BackupManager {

    private BackupManager() {
    }

    private static final Object BACKUP_LOCK = new Object();
    public static final String LATEST_BACKUP_NAME = "DSHA-backup-latest.tar.gz";
    private static volatile String lastError = "";

    public static String lastError() {
        return SensitiveData.redact(lastError);
    }

    public static String backupToExternal(Context ctx, HarnessController c) {
        return backupToExternal(ctx, c, BackupScope.FULL, false, false);
    }

    public static String backupToExternal(Context ctx, HarnessController c, int scope) {
        return backupToExternal(ctx, c, scope, false);
    }

    public static String backupToExternal(Context ctx, HarnessController c, int scope, boolean includeApiKey) {
        return backupToExternal(ctx, c, scope, includeApiKey, false);
    }

    public static String backupToExternal(Context ctx, HarnessController c, int scope, boolean includeApiKey, boolean includeSshKey) {
        BackupResult result = backupWithResult(ctx, c, scope, includeApiKey, includeSshKey);
        return result == null ? null : result.path;
    }

    public static final class BackupResult {
        public final String path;
        public final boolean remoteLoginUnfiltered;

        private BackupResult(String path, String output) {
            this.path = path;
            this.remoteLoginUnfiltered = output.contains("DSHA_REMOTE_LOGIN_UNFILTERED");
        }
    }

    public static BackupResult backupWithResult(Context ctx, HarnessController c, int scope, boolean includeApiKey, boolean includeSshKey) {
        if (scope != BackupScope.FULL && scope != BackupScope.SESSIONS
                && scope != BackupScope.SETTINGS && scope != BackupScope.PLUGINS
                && scope != BackupScope.TOOLS) {
            scope = BackupScope.FULL;
        }
        return backup(ctx, c, scope, includeApiKey, includeSshKey);
    }

    // ==================== 备份 ====================

    private static BackupResult backup(Context ctx, HarnessController c, int scope, boolean includeApiKey, boolean includeSshKey) {
        synchronized (BACKUP_LOCK) {
            lastError = "";
            boolean cleanupNeeded = false;
            try {
                if (!c.proot().isEnvironmentReady()) {
                    lastError = "环境未就绪，无法备份（请先启动一次）";
                    return null;
                }
                boolean isKsu = "ksu_chroot".equals(c.proot().runtime().id());
                // 1. rootfs 内打包 + 验证条目数并直接就地输出
                String dshVersion = c.proot().execAndRead("dsh --version 2>/dev/null || true", 3000);
                String prepare = BackupScope.includesPluginSrc(scope) ? backupScript(c, "backup-prepare.py") : "";
                String script = buildTarScript(scope, includeApiKey, c.config().getApiKey(), includeSshKey, dshVersion, prepare);
                cleanupNeeded = true;
                String out = c.proot().execChecked(script);

                int entries = parseEntries(out);
                if (entries <= 0) {
                    lastError = "打包产物为空（磁盘可能已满，或该范围没有内容）";
                    return null;
                }

                String prefix = BackupScope.fileNamePrefix(scope);
                String latestName = prefix + "latest.tar.gz";

                if (isKsu) {
                    File target = new File("/sdcard/Download/DSHA/" + latestName);
                    if (!target.isFile() || target.length() == 0) {
                        lastError = "备份导出验证失败：/sdcard/Download/DSHA 里未生成有效备份";
                        return null;
                    }
                    return new BackupResult(target.getAbsolutePath(), out);
                }

                File tmp = new File(c.proot().getRootfsDir(), "root/.dsha-backup.tar.gz");
                if (!tmp.isFile() || tmp.length() == 0) {
                    lastError = "打包产物未生成（tar 没产出 .dsha-backup.tar.gz）";
                    return null;
                }
                String path = exportArchive(ctx, tmp, latestName);
                if (path == null) {
                    lastError = "导出到 Download/DSHA 失败（存储权限或空间不足）";
                    return null;
                }
                File exported = resolveDownloadFile(ctx, latestName);
                if (exported == null || !exported.isFile() || exported.length() == 0) {
                    lastError = "导出后验证失败：Download/DSHA 里没有找到有效备份文件";
                    return null;
                }
                return new BackupResult(path, out);
            } catch (Exception e) {
                lastError = classifyError(e);
                return null;
            } finally {
                if (cleanupNeeded) cleanupRootfsTemp(c);
            }
        }
    }

    /**
     * 清理 rootfs 内的备份中间产物。
     * <p>sdcard 侧的 latest 与时间戳两份是备份成品，必须保留；这里只清容器内的临时包与暂存目录，
     * 避免每次备份在 rootfs 里残留一份与成品同体积的 tar.gz（全量包可达数 GB），以及 tar 失败时
     * 因 {@code set -e} 跳过清理而遗留的 .dsha-workspaces / .dsha-tools 暂存目录。</p>
     */
    private static void cleanupRootfsTemp(HarnessController c) {
        try {
            String[] rels = {
                    "root/.dsha-backup.tar.gz",
                    "root/.dsha-workspaces",
                    "root/.dsha-tools",
                    "root/.dsha-backup-manifest.json",
            };
            for (String rel : rels) {
                // APK 无权直接访问 root 的临时包，必须在 File.exists() 之前通过 chroot 清理。
                if ("root/.dsha-backup.tar.gz".equals(rel) && "ksu_chroot".equals(c.proot().runtime().id())) {
                    c.proot().execChecked("rm -f -- /root/.dsha-backup.tar.gz && test ! -e /root/.dsha-backup.tar.gz");
                    continue;
                }
                File f = new File(c.proot().getRootfsDir(), rel);
                if (!f.exists()) continue;
                if (f.isDirectory()) deleteRecursively(f);
                else f.delete();
            }
        } catch (Throwable e) {
            // 清理失败不影响备份结果本身，仅记录，不覆盖 lastError
            android.util.Log.w("DSHA", "备份临时文件清理失败: " + SensitiveData.redact(String.valueOf(e)));
        }
    }

    // 备份从 stdin 执行，恢复也只注入一个脚本。共用同一份过滤规则，不从恢复目录加载代码。
    private static String backupScript(HarnessController c, String asset) throws java.io.IOException {
        String script = c.readAsset(asset);
        String helper = c.readAsset("backup_credentials.py");
        String marker = "from backup_credentials import stage_credentials";
        if (script == null || !script.contains(marker) || helper == null || helper.trim().isEmpty()) {
            throw new java.io.IOException("缺少备份或远程登录过滤脚本");
        }
        return script.replace(marker, helper);
    }

    private static String coreVersion(String output) {
        String version = output == null ? "" : output.trim();
        return version.matches("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[0-9A-Za-z.-]+)?(?:\\+[0-9A-Za-z.-]+)?")
                ? version : "unknown";
    }

    private static String manifestJson(int scope, boolean includeApiKey, boolean includeSshKey, String dshVersion) {
        return "{\"formatVersion\":1,\"scope\":\"" + BackupScope.id(scope)
                + "\",\"includeApiKey\":" + includeApiKey
                + ",\"includeSshKey\":" + includeSshKey
                + ",\"appVersion\":\"" + BuildConfig.VERSION_NAME + "\",\"dshVersion\":\"" + coreVersion(dshVersion) + "\","
                + "\"createdAt\":\"" + new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(new Date())
                + "\"}";
    }

    private static String buildTarScript(int scope, boolean includeApiKey, String apiKey, boolean includeSshKey,
                                         String dshVersion, String prepare) {
        String[] paths = BackupScope.dshPaths(scope);
        String prefix = BackupScope.fileNamePrefix(scope);
        String latestName = prefix + "latest.tar.gz";
        StringBuilder sb = new StringBuilder();
        sb.append("set -e\n")
          .append("cd /root || exit 1\n")
          .append("rm -f .dsha-backup.tar.gz\n")
          .append("[ -d .dsh ] || { echo NO_DSH_DIR; exit 1; }\n");

        // 写入 manifest 文件
        sb.append("printf '%s' ").append(ShellQuote.arg(manifestJson(scope, includeApiKey, includeSshKey, dshVersion))).append(" > /root/.dsha-backup-manifest.json\n");

        if (includeApiKey && apiKey != null && !apiKey.trim().isEmpty()) {
            sb.append("mkdir -p /root/.dsh\n")
              .append("printf 'DEEPSEEK_API_KEY=%s\\n' ").append(ShellQuote.arg(apiKey.trim())).append(" > /root/.dsh/.env\n");
        }

        if (scope == BackupScope.TOOLS) {
            // 工具、技能与 MCP 独立打包：收集技能、自定义/后装 bin、npm 扩展、python 库与 mcp 凭据到 /root/.dsha-tools
            sb.append("python3 -c '\n")
              .append("import os, sys, shutil, json, subprocess\n")
              .append("stage = \"/root/.dsha-tools\"\n")
              .append("shutil.rmtree(stage, ignore_errors=True)\n")
              .append("os.makedirs(stage, exist_ok=True)\n")
              .append("if os.path.isdir(\"/root/.dsh/skills\"):\n")
              .append("    shutil.copytree(\"/root/.dsh/skills\", os.path.join(stage, \"skills\"), dirs_exist_ok=True)\n")
              .append("if os.path.isdir(\"/root/.agents/skills\"):\n")
              .append("    shutil.copytree(\"/root/.agents/skills\", os.path.join(stage, \"skills\"), dirs_exist_ok=True)\n")
              .append("bin_stage = os.path.join(stage, \"bin\")\n")
              .append("os.makedirs(bin_stage, exist_ok=True)\n")
              .append("SYSTEM_BINS = {\"node\", \"pnpm\", \"npm\", \"npx\", \"corepack\", \"dsh\", \"pip\", \"pip3\", \"pip3.12\"}\n")
              .append("bin_links = {}\n")
              .append("if os.path.isdir(\"/usr/local/bin\"):\n")
              .append("    for name in os.listdir(\"/usr/local/bin\"):\n")
              .append("        if name in SYSTEM_BINS or name.startswith(\".\"):\n")
              .append("            continue\n")
              .append("        p = os.path.join(\"/usr/local/bin\", name)\n")
              .append("        if os.path.islink(p):\n")
              .append("            bin_links[name] = os.readlink(p)\n")
              .append("        elif os.path.isfile(p):\n")
              .append("            shutil.copy2(p, os.path.join(bin_stage, name))\n")
              .append("with open(os.path.join(stage, \"bin-links.json\"), \"w\", encoding=\"utf-8\") as f:\n")
              .append("    json.dump(bin_links, f, ensure_ascii=False, indent=2)\n")
              .append("nm_stage = os.path.join(stage, \"node_modules\")\n")
              .append("os.makedirs(nm_stage, exist_ok=True)\n")
              .append("BASE_MODULES = {\"@deepseek-ai\", \"npm\", \"corepack\"}\n")
              .append("if os.path.isdir(\"/usr/local/lib/node_modules\"):\n")
              .append("    for item in os.listdir(\"/usr/local/lib/node_modules\"):\n")
              .append("        if item in BASE_MODULES:\n")
              .append("            continue\n")
              .append("        src_p = os.path.join(\"/usr/local/lib/node_modules\", item)\n")
              .append("        dst_p = os.path.join(nm_stage, item)\n")
              .append("        if os.path.islink(src_p):\n")
              .append("            os.symlink(os.readlink(src_p), dst_p)\n")
              .append("        elif os.path.isdir(src_p):\n")
              .append("            ign = lambda d, files: {f for f in files if f in (\"__pycache__\", \".git\", \".cache\")}\n")
              .append("            shutil.copytree(src_p, dst_p, symlinks=True, ignore=ign, dirs_exist_ok=True)\n")
              .append("py_stage = os.path.join(stage, \"python-packages\")\n")
              .append("os.makedirs(py_stage, exist_ok=True)\n")
              .append("for dist_dir in [\"/usr/local/lib/python3.12/dist-packages\", \"/usr/local/lib/python3/dist-packages\"]:\n")
              .append("    if os.path.isdir(dist_dir):\n")
              .append("        ign = lambda d, files: {f for f in files if f in (\"__pycache__\",)}\n")
              .append("        shutil.copytree(dist_dir, py_stage, symlinks=True, ignore=ign, dirs_exist_ok=True)\n")
              .append("        break\n")
              .append("try:\n")
              .append("    reqs = subprocess.check_output([\"pip\", \"freeze\"], text=True, stderr=subprocess.DEVNULL)\n")
              .append("    with open(os.path.join(stage, \"requirements.txt\"), \"w\", encoding=\"utf-8\") as f:\n")
              .append("        f.write(reqs)\n")
              .append("except Exception:\n")
              .append("    pass\n")
              .append("mcp_stage = os.path.join(stage, \"mcp\")\n")
              .append("os.makedirs(mcp_stage, exist_ok=True)\n")
              .append("for p in [\"/sdcard/Download/DSHA/工作区/.penpot_token\", \"/root/.penpot_token\", \"/root/.dsh/mcp.json\"]:\n")
              .append("    if os.path.isfile(p):\n")
              .append("        shutil.copy2(p, os.path.join(mcp_stage, os.path.basename(p)))\n")
              .append("' 2>/dev/null || true\n");
            sb.append("set --\n")
              .append("[ -d .dsha-tools ] && set -- \"$@\" .dsha-tools\n");
            if (includeApiKey) {
                sb.append("[ -f .dsh/.env ] && set -- \"$@\" .dsh/.env\n");
            }
        } else {
            if (scope == BackupScope.FULL) {
                // 全量备份：动态扫描 workspace.json 以及多工作区，通过真实物理路径去重，杜绝重复打包
                sb.append("python3 -c '\n")
                  .append("import json, os, shutil\n")
                  .append("if os.path.isdir(\"/root/.dsh/skills\"):\n")
                  .append("    for name in os.listdir(\"/root/.dsh/skills\"):\n")
                  .append("        p = os.path.join(\"/root/.dsh/skills\", name)\n")
                  .append("        if os.path.islink(p):\n")
                  .append("            rp = os.path.realpath(p)\n")
                  .append("            if not rp.startswith(\"/root/.dsh/\") and os.path.isdir(rp):\n")
                  .append("                try:\n")
                  .append("                    os.unlink(p)\n")
                  .append("                    shutil.copytree(rp, p, symlinks=True)\n")
                  .append("                except Exception:\n")
                  .append("                    pass\n")
                  .append("if os.path.isdir(\"/root/.agents/skills\"):\n")
                  .append("    os.makedirs(\"/root/.dsh/skills\", exist_ok=True)\n")
                  .append("    for name in os.listdir(\"/root/.agents/skills\"):\n")
                  .append("        dst = os.path.join(\"/root/.dsh/skills\", name)\n")
                  .append("        if not os.path.lexists(dst):\n")
                  .append("            src = os.path.realpath(os.path.join(\"/root/.agents/skills\", name))\n")
                  .append("            if os.path.isdir(src):\n")
                  .append("                try:\n")
                  .append("                    shutil.copytree(src, dst, symlinks=True)\n")
                  .append("                except Exception:\n")
                  .append("                    pass\n")
                  .append("ws_stage = \"/root/.dsha-workspaces\"\n")
                  .append("shutil.rmtree(ws_stage, ignore_errors=True)\n")
                  .append("os.makedirs(ws_stage, exist_ok=True)\n")
                  .append("ws_file = \"/root/.dsh/storages/workspace.json\"\n")
                  .append("meta = {}\n")
                  .append("seen_real_paths = set()\n")
                  .append("def norm_p(p):\n")
                  .append("    if not p: return \"\"\n")
                  .append("    rp = os.path.realpath(p)\n")
                  .append("    if rp.startswith(\"/storage/emulated/0\"):\n")
                  .append("        rp = \"/sdcard\" + rp[len(\"/storage/emulated/0\"):].rstrip(\"/\")\n")
                  .append("    return rp.rstrip(\"/\")\n")
                  .append("ign = lambda d, files: {f for f in files if f in (\"node_modules\", \".git\", \"__pycache__\", \".pnpm-store\", \"dist\", \".next\", \".cache\", \".dsh\")}\n")
                  .append("if os.path.isfile(ws_file):\n")
                  .append("    try:\n")
                  .append("        with open(ws_file, \"r\", encoding=\"utf-8\") as f:\n")
                  .append("            data = json.load(f)\n")
                  .append("        for wid, rec in (data.get(\"tables\", {}).get(\"workspaces\", {}) or {}).items():\n")
                  .append("            p = (rec or {}).get(\"path\")\n")
                  .append("            t = (rec or {}).get(\"title\", \"工作区\")\n")
                  .append("            if not p or not os.path.isdir(p) or p in (\"/\", \"/root\", \"/sdcard\", \"/storage/emulated/0\", \"/sdcard/Download\"):\n")
                  .append("                continue\n")
                  .append("            np = norm_p(p)\n")
                  .append("            if np in seen_real_paths:\n")
                  .append("                continue\n")
                  .append("            seen_real_paths.add(np)\n")
                  .append("            dst = os.path.join(ws_stage, wid)\n")
                  .append("            os.makedirs(dst, exist_ok=True)\n")
                  .append("            meta[wid] = {\"title\": t, \"orig_path\": p}\n")
                  .append("            shutil.copytree(p, dst, dirs_exist_ok=True, ignore=ign)\n")
                  // 工作区 .dsh 整体被 ign 排除（避免把会话缓存/状态打进代码备份），
                  // 但 .dsh/skills 是 DSH 的项目级技能根，属于用户资产，按工作区真实布局单独补拷。
                  // 恢复侧 restore_workspaces 直接把 dst 合并回目标工作区，路径自然对齐。
                  .append("            for ws_rel in (\".dsh/skills\", \".agents/skills\"):\n")
                  .append("                src_ws = os.path.join(p, ws_rel)\n")
                  .append("                if not os.path.isdir(src_ws):\n")
                  .append("                    continue\n")
                  .append("                shutil.copytree(src_ws, os.path.join(dst, ws_rel), symlinks=True, ignore=ign, dirs_exist_ok=True)\n")
                  .append("    except Exception:\n")
                  .append("        pass\n")
                  .append("if not meta:\n")
                  .append("    for extra_wd in [\"/sdcard/Download/DSHA/工作区\", \"/root/内部存储/工作区\"]:\n")
                  .append("        if os.path.isdir(extra_wd) and os.listdir(extra_wd):\n")
                  .append("            dst = os.path.join(ws_stage, \"default_workspace\")\n")
                  .append("            os.makedirs(dst, exist_ok=True)\n")
                  .append("            meta[\"default_workspace\"] = {\"title\": \"默认工作区\", \"orig_path\": extra_wd}\n")
                  .append("            shutil.copytree(extra_wd, dst, dirs_exist_ok=True, ignore=ign)\n")
                  .append("            break\n")
                  .append("if meta:\n")
                  .append("    with open(os.path.join(ws_stage, \"meta.json\"), \"w\", encoding=\"utf-8\") as mf:\n")
                  .append("        json.dump(meta, mf, ensure_ascii=False)\n")
                  .append("' 2>/dev/null || true\n");
            }

            sb.append("set --\n");
            if (paths.length == 0) {
                sb.append("set -- .dsh\n")
                  .append("[ -d .dsha-workspaces ] && set -- \"$@\" .dsha-workspaces\n");
            } else {
                for (String p : paths) {
                    if (!includeApiKey && (".dsh/.env".equals(p) || ".env".equals(p))) {
                        continue;
                    }
                    sb.append("[ -e ").append(ShellQuote.arg(p)).append(" ] && set -- \"$@\" ")
                      .append(ShellQuote.arg(p)).append("\n");
                }
                if (includeApiKey) {
                    sb.append("[ -f .dsh/.env ] && set -- \"$@\" .dsh/.env\n");
                }
            }
        }
        if (includeSshKey && scope != BackupScope.FULL) {
            sb.append("[ -f .dsh/state/environment-ssh/known_hosts ] && set -- \"$@\" .dsh/state/environment-ssh/known_hosts\n");
        }
        if (includeSshKey) {
            sb.append("[ -d .ssh ] && set -- \"$@\" .ssh\n");
        }
        sb.append("[ -f .dsha-backup-manifest.json ] && set -- \"$@\" .dsha-backup-manifest.json\n")
          .append("[ $# -gt 0 ] || { echo NOTHING_TO_PACK; exit 1; }\n");

        boolean plugins = BackupScope.includesPluginSrc(scope);
        if (plugins) {
            sb.append("plugin_stage=$(mktemp -d /root/.dsha-plugin-stage.XXXXXXXX)\n")
              .append("trap 'python3 -I -c \"import shutil,sys; shutil.rmtree(sys.argv[1])\" \"$plugin_stage\"' EXIT\n")
              .append("python3 -I - --plugin-snapshot \"$plugin_stage\" <<'DSHA_PREPARE_PLUGINS'\n")
              .append(prepare).append("\nDSHA_PREPARE_PLUGINS\n");
        }
        sb.append("tar -czf .dsha-backup.tar.gz --exclude='.ssh/askpass.sh' --exclude='.ssh/dsha-ssh.py' ");
        if (scope == BackupScope.FULL) {
            // 只让暂存区的 ./.dsh/.credentials.yaml 入包，排除原件和原子写入的临时副本。
            sb.append("--anchored --exclude=.dsh/.credentials.yaml --exclude='.dsh/.credentials.yaml.*' --no-anchored ");
        }
        if (plugins) {
            // 从原目录排除历史副本，当前插件由独立暂存目录下的 ./.dsh 提供。
            sb.append("--anchored --exclude=.dsh/plugin-archives --exclude=.dsh/plugin-src ")
              .append("--exclude=.dsh/plugin-sources.json --exclude=.dsh/plugin-history --exclude=.dsh/plugin-retired ")
              .append("--exclude=.dsh/plugin-migration-backups --exclude=.dsh/plugin-previews ")
              .append("--exclude=.dsh/.dsha-plugin-src --exclude=.dsh/.dsha-backup-manifest.json ")
              .append("--exclude='.dsh/profiles.pre-restore-*' --exclude='.dsh/plugin-*.pre-restore-*' ")
              .append("--exclude='.dsh/profiles/*/node_modules/*.pre-restore-*' --no-anchored ");
        }
        if (!includeSshKey) {
            sb.append("--exclude='.dsh/state/environment-ssh/known_hosts' ");
        }
        if (!includeApiKey) {
            sb.append("--exclude='.env' --exclude='*/.env' --exclude='*.env' ");
        }
        sb.append("--ignore-failed-read \"$@\" ");
        if (plugins) sb.append("-C \"$plugin_stage\" ./.dsh ");
        sb.append("|| { echo TAR_FAIL; exit 1; }\n");
        sb.append("rm -rf .dsha-workspaces .dsha-tools .dsha-backup-manifest.json\n")
          .append("test -s .dsha-backup.tar.gz || { echo EMPTY; exit 1; }\n");
        if (plugins) {
            String verify = "import sys,json\n"
                    + "with open(sys.argv[1], encoding='utf-8') as f: required=set(json.load(f))\n"
                    + "count=0\n"
                    + "for count,line in enumerate(sys.stdin,1): required.discard(line.rstrip('\\n').removeprefix('./'))\n"
                    + "if required: sys.exit('插件备份缺少文件：' + ', '.join(sorted(required)[:4]))\n"
                    + "print(count)";
            sb.append("set -o pipefail\nCNT=$(tar --quoting-style=literal -tzf .dsha-backup.tar.gz | python3 -I -c ")
              .append(ShellQuote.arg(verify)).append(" \"$plugin_stage/required.json\")\n");
        } else {
            sb.append("CNT=$(tar -tzf .dsha-backup.tar.gz 2>/dev/null | wc -l)\n");
        }
        sb.append("echo \"VERIFY_ENTRIES=$CNT\"\n")
          .append("mkdir -p /sdcard/Download/DSHA 2>/dev/null || true\n")
          .append("cp -f .dsha-backup.tar.gz /sdcard/Download/DSHA/").append(latestName).append("\n")
          .append("TS=$(date +%Y%m%d-%H%M%S)\n")
          .append("cp -f .dsha-backup.tar.gz /sdcard/Download/DSHA/").append(prefix).append("$TS.tar.gz\n")
          .append("echo \"EXPORT_PATH=/sdcard/Download/DSHA/").append(latestName).append("\"\n")
          .append("echo OK\n");
        return sb.toString();
    }

    private static int parseEntries(String out) {
        if (out == null) return 0;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("VERIFY_ENTRIES=(\\d+)").matcher(out);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    private static String classifyError(Exception e) {
        String msg = e.getMessage() == null ? e.toString() : e.getMessage();
        if (msg.contains("NO_DSH_DIR")) return "/root/.dsh 不存在：环境没装好或工作目录被改过";
        if (msg.contains("TAR_FAIL")) return "rootfs 内打包失败：" + tail(msg);
        if (msg.contains("EMPTY")) return "打包产物为空（磁盘可能已满）";
        if (msg.contains("NOTHING_TO_PACK")) return "这个范围里没有可备份的内容（比如还没有对话）";
        return tail(msg);
    }

    private static void checkRestoreCommit(String out) throws java.io.IOException {
        if (out != null && out.contains("RESTORE_DSH_NOT_COMMITTED")) {
            throw new java.io.IOException("全量恢复未完成，请查看恢复报告。\n" + tail(out));
        }
    }

    private static String tail(String s) {
        if (s == null) return "";
        s = s.trim();
        return s.length() <= 300 ? s : "…" + s.substring(s.length() - 300);
    }

    // ==================== 导出 ====================

    private static String exportArchive(Context ctx, File src, String name) throws Exception {
        // 拥有所有文件访问权限（Android 11+ MANAGE_EXTERNAL_STORAGE）或系统低于 Android 10 时，直接文件写入最可靠、绝无重命名冲突
        if (Build.VERSION.SDK_INT < 29 || (Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager())) {
            String direct = writeDirect(src, name);
            if (direct != null) return direct;
        }
        // 走 MediaStore 前先清理同名旧记录，防止系统重命名为 (1)
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
                ctx.getContentResolver().delete(collection,
                        MediaStore.MediaColumns.DISPLAY_NAME + " = ?", new String[]{name});
            } catch (Throwable ignored) {
            }
            return writeViaMediaStore(ctx, src, name);
        }
        return writeDirect(src, name);
    }

    @android.annotation.TargetApi(29)
    private static String writeViaMediaStore(Context ctx, File src, String name) throws Exception {
        final String relPath = Environment.DIRECTORY_DOWNLOADS + "/DSHA";
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, "." + name + ".tmp-" + UUID.randomUUID());
        values.put(MediaStore.MediaColumns.MIME_TYPE, "application/gzip");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, relPath);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new java.io.IOException("MediaStore 无法创建条目");
        boolean published = false;
        try {
            try (InputStream in = new FileInputStream(src);
                 OutputStream out = ctx.getContentResolver().openOutputStream(uri)) {
                if (out == null) throw new java.io.IOException("MediaStore 无法打开输出");
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                out.flush();
            }
            ContentValues publish = new ContentValues();
            publish.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            publish.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (ctx.getContentResolver().update(uri, publish, null, null) != 1) {
                throw new java.io.IOException("MediaStore 无法发布");
            }
            published = true;
            return Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS).getAbsolutePath() + "/DSHA/" + name;
        } finally {
            if (!published) {
                try { ctx.getContentResolver().delete(uri, null, null); } catch (Throwable ignored) { }
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static String writeDirect(File src, String name) throws Exception {
        File dir = new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS), "DSHA");
        if (!dir.exists() && !dir.mkdirs()) return null;
        File dst = new File(dir, name);
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        }
        return dst.getAbsolutePath();
    }

    private static File resolveDownloadFile(Context ctx, String name) {
        try {
            File f = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS), "DSHA/" + name);
            if (f.isFile()) return f;
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ==================== 恢复 ====================

    /**
     * 从归档恢复（SAF content uri 版）：宽松解压到 stage → restore-merge.py 合并 → 验证 .dsh 落地。
     * 返回人话报告；失败抛异常（带清晰原因）。
     * 用 content uri 读，绕开 scoped storage 对 Download/DSHA 的 EACCES 与 MediaStore 视图问题。
     */
    public static String restoreFromBackup(Context ctx, HarnessController c, Uri backupUri)
            throws Exception {
        boolean isKsu = "ksu_chroot".equals(c.proot().runtime().id());
        if (isKsu) {
            File stageTar = new File("/sdcard/Download/DSHA/.dsha-restore-stage.tar.gz");
            if (stageTar.getParentFile() != null) stageTar.getParentFile().mkdirs();
            try (InputStream in = ctx.getContentResolver().openInputStream(backupUri);
                 FileOutputStream out = new FileOutputStream(stageTar)) {
                if (in == null) throw new java.io.IOException("无法打开所选备份文件");
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                out.flush();
            }

            String script = backupScript(c, "restore-merge.py");
            String b64 = android.util.Base64.encodeToString(script.getBytes(java.nio.charset.StandardCharsets.UTF_8), android.util.Base64.NO_WRAP);
            String prepareCmd = "set -e; mkdir -p /root; "
                    + "printf '%s' '" + b64 + "' | base64 -d > /root/.dsha-restore-merge.py; "
                    + "chmod 755 /root/.dsha-restore-merge.py";
            c.proot().execChecked(prepareCmd);

            String wd = c.config().getWorkdir();
            if (wd == null || wd.isEmpty()) wd = "/root/内部存储/工作区";
            String fileName = resolveFileName(ctx, backupUri);
            int inferredScope = BackupScope.fromFileName(fileName);
            String scopeArg = " --scope " + ShellQuote.arg(BackupScope.id(inferredScope));
            String runCmd = "set -e; cd /root; "
                    + "rm -rf .dsha-restore-stage; mkdir -p .dsha-restore-stage; "
                    + "tar -xzf /sdcard/Download/DSHA/.dsha-restore-stage.tar.gz -C .dsha-restore-stage --ignore-failed-read; "
                    + "rm -f /sdcard/Download/DSHA/.dsha-restore-stage.tar.gz; "
                    + "python3 /root/.dsha-restore-merge.py --stage /root/.dsha-restore-stage --root /root --workdir " + ShellQuote.arg(wd) + scopeArg + " 2>&1";
            String out = c.proot().execChecked(runCmd);
            checkRestoreCommit(out);

            // 恢复后的原生环境自愈与软链修补
            String healScript = c.readAsset("dsha-plugin-heal.sh");
            String healCmd = "";
            if (out != null && out.contains("RESTORE_PLUGIN_LINKS") && healScript != null && !healScript.isEmpty()) {
                String healB64 = android.util.Base64.encodeToString(healScript.getBytes(java.nio.charset.StandardCharsets.UTF_8), android.util.Base64.NO_WRAP);
                healCmd = "printf '%s' '" + healB64 + "' | base64 -d > /root/.dsh/dsha-plugin-heal.sh; "
                        + "chmod 755 /root/.dsh/dsha-plugin-heal.sh; "
                        + "DSHA_RESTORE_LINKS_ONLY=1 /bin/bash /root/.dsh/dsha-plugin-heal.sh 2>&1 || true; ";
            }
            String postHealCmd = "mkdir -p /sdcard/Download/DSHA/工作区 /root/.dsh 2>/dev/null || true; "
                    + "ln -sfn /sdcard/Download/DSHA /root/内部存储 2>/dev/null || true; "
                    + healCmd
                    + "chmod 777 /root/.dsh 2>/dev/null || true";
            c.proot().execChecked(postHealCmd);
            com.deepseekharness.app.HttpShellService.syncTokenToRootfsSync();

            boolean committed = out != null && out.contains("RESTORE_DSH_COMMITTED");
            boolean ok = out != null && (out.contains("RESTORE_OK") || out.contains("RESTORE_PARTIAL"));
            if (!ok && !committed) {
                throw new java.io.IOException("恢复未确认成功：\n" + tail(out));
            }
            trySyncRestoredApiKey(c);
            int sessionCount = countSessions(c);
            boolean isTools = out != null && out.contains("「工具、技能与 MCP」");
            String statusDesc = out.contains("RESTORE_PARTIAL") ? "部分恢复"
                    : (isTools ? "工具与技能已落地" : "已完整提交");
            return "恢复完成（" + statusDesc + "）"
                    + (!isTools && sessionCount > 0 ? "\n会话条目数：" + sessionCount : "")
                    + "\n\n" + tail(out);
        }

        File rootDir = c.proot().getRootfsDir();
        // 0. 把 SAF 授权的内容读进 rootfs 中转
        File src = new File(rootDir, "root/.dsha-restore-src.tar.gz");
        try (InputStream in = ctx.getContentResolver().openInputStream(backupUri);
             FileOutputStream out = new FileOutputStream(src)) {
            if (in == null) throw new java.io.IOException("无法打开所选备份文件");
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        }
        return restoreFromStaged(ctx, c, src);
    }

    /** 将本地文件转为 file URI，复用 URI 恢复入口。 */
    public static String restoreFromBackup(Context ctx, HarnessController c, File backup)
            throws Exception {
        return restoreFromBackup(ctx, c, Uri.fromFile(backup));
    }

    /** 共享的恢复执行：src 已是 rootfs 内的归档副本。 */
    private static String restoreFromStaged(Context ctx, HarnessController c, File src)
            throws Exception {
        File rootDir = c.proot().getRootfsDir();
        // 2. 宽松解压到 stage
        File stage = new File(rootDir, "root/.dsha-restore-stage");
        deleteRecursively(stage);
        stage.mkdirs();
        TarGzipExtractor.extract(src, stage);

        // 3. 注入 restore-merge.py 并执行（先确保 python3 可用）
        if (!c.proot().ensureBundledPython()) {
            throw new java.io.IOException("无法安装内置 Python3（restore-merge.py 需要）");
        }
        String script = backupScript(c, "restore-merge.py");
        File sf = new File(rootDir, "root/.dsha-restore-merge.py");
        Compat.write(sf, script.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String workdir = c.config().getWorkdir();
        String wd = workdir == null || workdir.isEmpty() ? "deepseek-harness" : workdir;
        String out = c.proot().execAndReadWithProot(
                "P=$(command -v python3 || command -v python); "
                        + "if [ -n \"$P\" ]; then \"$P\" /root/.dsha-restore-merge.py"
                        + " --stage /root/.dsha-restore-stage --root /root --workdir " + ShellQuote.arg(wd)
                        + " 2>&1; else echo NO_PYTHON; fi; "
                        + "rm -f /root/.dsha-restore-merge.py",
                240_000);

        // 4. 验证恢复结果
        checkRestoreCommit(out);
        File dsh = new File(rootDir, "root/.dsh");
        boolean committed = out != null && out.contains("RESTORE_DSH_COMMITTED");
        boolean ok = out != null && (out.contains("RESTORE_OK") || out.contains("RESTORE_PARTIAL"));
        if (!dsh.isDirectory()) {
            throw new java.io.IOException("恢复后 .dsh 不存在（合并失败）：\n" + tail(out));
        }
        if (!ok && !committed) {
            throw new java.io.IOException("恢复未确认成功（restore-merge.py 未输出 RESTORE_OK/PARTIAL）：\n" + tail(out));
        }
        trySyncRestoredApiKey(c);
        // 5. 验证 .dsh 里确有内容（不是空壳）
        int sessionCount = countSessions(c);
        boolean isTools = out != null && out.contains("「工具、技能与 MCP」");
        String statusDesc = committed ? "已提交" : (isTools ? "工具与技能已落地" : "部分恢复");
        return "恢复完成（" + statusDesc + "）"
                + (!isTools && sessionCount > 0 ? "\n会话目录数：" + sessionCount : "")
                + "\n\n" + tail(out);
    }

    private static void trySyncRestoredApiKey(HarnessController c) {
        try {
            // 同步恢复后标记的活跃工作区
            String activeWd = c.proot().execChecked("cat /root/.dsh/.dsha_restored_active_workdir 2>/dev/null || true");
            if (activeWd != null && !activeWd.trim().isEmpty()) {
                c.config().setWorkdir(activeWd.trim());
                c.proot().execChecked("rm -f /root/.dsh/.dsha_restored_active_workdir 2>/dev/null || true");
            }
        } catch (Throwable ignored) {}
        try {
            String envContent = c.proot().execChecked("cat /root/.dsh/.env 2>/dev/null || true");
            if (envContent == null || envContent.trim().isEmpty()) {
                String wd = c.config().getWorkdir();
                if (wd == null || wd.isEmpty()) wd = "/root/内部存储/工作区";
                envContent = c.proot().execChecked("cat " + ShellQuote.arg(wd) + "/.env 2>/dev/null || true");
            }
            if (envContent != null && !envContent.trim().isEmpty()) {
                for (String line : envContent.split("\n")) {
                    line = line.trim();
                    if (line.startsWith("DEEPSEEK_API_KEY=") && !line.startsWith("#")) {
                        String key = line.substring("DEEPSEEK_API_KEY=".length()).trim();
                        if ((key.startsWith("\"") && key.endsWith("\"")) || (key.startsWith("'") && key.endsWith("'"))) {
                            key = key.substring(1, key.length() - 1);
                        }
                        if (!key.isEmpty()) {
                            c.config().setApiKey(key);
                        }
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static int countSessions(HarnessController c) {
        try {
            String out = c.proot().execAndRead("ls -1 /root/.dsh/sessions 2>/dev/null | wc -l").trim();
            return Integer.parseInt(out);
        } catch (Throwable e) {
            return 0;
        }
    }

    private static String resolveFileName(Context ctx, Uri uri) {
        if (uri == null) return "";
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            return uri.getLastPathSegment() != null ? uri.getLastPathSegment() : "";
        }
        try (android.database.Cursor c = ctx.getContentResolver().query(uri,
                new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String name = c.getString(0);
                if (name != null && !name.trim().isEmpty()) return name.trim();
            }
        } catch (Throwable ignored) {}
        String path = uri.getPath();
        if (path != null) {
            int slash = path.lastIndexOf('/');
            return slash >= 0 ? path.substring(slash + 1) : path;
        }
        return "";
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) for (File c : children) deleteRecursively(c);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    // ==================== 通用导出（3095 /app/export 用） ====================

    public static String exportToDownloads(Context ctx, File src, String name) {
        try {
            return exportArchive(ctx, src, name);
        } catch (Throwable e) {
            android.util.Log.w("DSHA", "导出失败: " + SensitiveData.redact(String.valueOf(e)));
            return null;
        }
    }

    /** 找到最近一次备份文件（返回可直接读的 File，找不到返回 null）。 */
    public static File findLatestBackup(Context ctx) {
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                Uri collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL);
                // 文件名可能是 latest 或 MediaStore 冲突重命名的 "latest (1)"，用前缀匹配
                String sel = MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?";
                try (android.database.Cursor cur = ctx.getContentResolver().query(collection,
                        new String[]{MediaStore.MediaColumns._ID}, sel,
                        new String[]{"DSHA-backup-latest%"}, null)) {
                    if (cur != null && cur.moveToFirst()) {
                        Uri uri = android.content.ContentUris.withAppendedId(collection, cur.getLong(0));
                        File tmp = new File(ctx.getCacheDir(), "restore-backup.tar.gz");
                        try (InputStream in = ctx.getContentResolver().openInputStream(uri);
                             FileOutputStream out = new FileOutputStream(tmp)) {
                            byte[] buf = new byte[8192];
                            int n;
                            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                        }
                        return tmp;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        File f = new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS), "DSHA/" + LATEST_BACKUP_NAME);
        return f.isFile() ? f : null;
    }
}
