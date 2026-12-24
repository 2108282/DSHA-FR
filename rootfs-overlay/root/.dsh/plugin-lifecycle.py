#!/usr/bin/env python3
"""插件安装预览、更新发现、单版本回退与安全启动；由 plugin-manager 注入既有安装器。"""
import base64
from contextlib import ExitStack, contextmanager
import hashlib
import json
import os
import re
import select
import shlex
import shutil
import stat
import tarfile
import subprocess
import time
import urllib.parse
import uuid


def version_parts(value):
    match = re.fullmatch(r"v?(\d+)(?:\.(\d+))?(?:\.(\d+))?(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?", str(value))
    if not match:
        return None
    return tuple(int(match[i] or 0) for i in (1, 2, 3)), match[4]


def compare_versions(left, right):
    a, b = version_parts(left), version_parts(right)
    if a is None or b is None:
        return None
    if a[0] != b[0]:
        return (a[0] > b[0]) - (a[0] < b[0])
    if a[1] == b[1]:
        return 0
    if a[1] is None or b[1] is None:
        return 1 if a[1] is None else -1
    aa, bb = a[1].split('.'), b[1].split('.')
    for x, y in zip(aa, bb):
        if x == y:
            continue
        if x.isdigit() and y.isdigit():
            return (int(x) > int(y)) - (int(x) < int(y))
        if x.isdigit() != y.isdigit():
            return -1 if x.isdigit() else 1
        return (x > y) - (x < y)
    return (len(aa) > len(bb)) - (len(aa) < len(bb))


def accepts_version(installed, requirement):
    """识别常用精确/比较/^/~ 范围；不能确定时返回 None，交给用户查看声明。"""
    if requirement.strip() in ('*', 'latest', ''):
        return True
    parsed = version_parts(installed)
    if not parsed:
        return None
    unknown = False
    for group in requirement.split('||'):
        words = group.strip().split()
        outcomes = []
        for word in words:
            match = re.fullmatch(r'(\^|~|>=|<=|>|<|=)?(v?\d+(?:\.\d+){0,2}(?:-[0-9A-Za-z.-]+)?)', word)
            if not match:
                unknown = True; outcomes.append(None); continue
            operator, wanted = match[1] or '=', match[2]
            cmp = compare_versions(installed, wanted)
            if cmp is None:
                outcomes.append(None); continue
            if operator in ('^', '~'):
                target = version_parts(wanted)[0]
                if operator == '~':
                    upper = (target[0], target[1] + 1, 0)
                elif target[0]:
                    upper = (target[0] + 1, 0, 0)
                elif target[1]:
                    upper = (0, target[1] + 1, 0)
                else:
                    upper = (0, 0, target[2] + 1)
                outcomes.append(cmp >= 0 and parsed[0] < upper)
            else:
                outcomes.append({'=': cmp == 0, '>': cmp > 0, '<': cmp < 0, '>=': cmp >= 0, '<=': cmp <= 0}[operator])
        # 对预发布版不猜测 npm 的所有复杂区间规则，没有显式声明时标记待确认。
        if parsed[1] and '-' not in group:
            outcomes.append(None)
        if outcomes and all(value is True for value in outcomes):
            return True
        if None in outcomes and False not in outcomes:
            unknown = True
    return None if unknown else False


class HistoryChange:
    def __init__(self, life, name, old, work, source):
        self.life, self.old = life, old
        self.target = life.history_path(name)
        self.saved = os.path.join(work, 'previous-history')
        self.moved_old = False
        self.moved_history = False
        self.created = False
        try:
            if os.path.lexists(self.target):
                os.replace(self.target, self.saved); self.moved_history = True
            os.makedirs(self.target)
            self.created = True
            os.replace(old, os.path.join(self.target, 'package')); self.moved_old = True
            pkg = life.read(os.path.join(self.target, 'package', 'package.json'), {})
            life.write(os.path.join(self.target, 'state.json'), {'name': name, 'source': source,
                       'version': pkg.get('version', ''), 'savedAt': int(time.time())})
        except Exception:
            self.undo(); raise

    def undo(self):
        if self.moved_old and os.path.isdir(os.path.join(self.target, 'package')):
            os.replace(os.path.join(self.target, 'package'), self.old)
        if self.created and os.path.isdir(self.target):
            shutil.rmtree(self.target)
        if self.moved_history and os.path.exists(self.saved):
            os.replace(self.saved, self.target)


class Lifecycle:
    def __init__(self, manager):
        self.g = manager
        self.builtin = manager['builtin']
        self.local = manager['local']
        self.home = self.local(manager['DSH_HOME'])
        self.read, self.write = manager['read_json'], manager['write_json']

    def path(self, relative):
        path = os.path.join(self.home, relative)
        if os.path.commonpath([os.path.realpath(self.home), os.path.realpath(path)]) != os.path.realpath(self.home):
            raise ValueError('插件管理目录指向外部，已停止操作')
        return path

    def history_path(self, name, create=True):
        if not self.builtin.valid_name(name):
            raise ValueError('无效插件名')
        parent = self.path('plugin-history')
        if create:
            os.makedirs(parent, exist_ok=True)
        return self.path('plugin-history/' + hashlib.sha256(name.encode()).hexdigest()[:32])

    def retain(self, name, old, work, source):
        return HistoryChange(self, name, old, work, source)

    def history_info(self, name):
        path = self.history_path(name, create=False)
        if os.path.islink(path):
            raise ValueError('插件历史目录是软链接，已停止读取')
        state = self.read(os.path.join(path, 'state.json'), {})
        if not isinstance(state, dict) or state.get('name') != name:
            return {}
        if state.get('schema') == 2:
            self._snapshot_archive(state, verify_digest=False)
            return state
        package = os.path.join(path, 'package', 'package.json')
        return state if os.path.isfile(package) else {}

    def _snapshot_archive(self, state, verify_digest=True, deadline=None):
        """历史只引用稳定归档区，不能把事务目录或任意外部文件当作恢复包。"""
        archive = state.get('archive', '')
        root = os.path.realpath(self.path('plugin-archives'))
        if not isinstance(archive, str) or not os.path.isabs(archive) or not archive.endswith('.tgz') \
                or os.path.islink(archive) or not os.path.isfile(archive) \
                or os.path.commonpath([root, os.path.realpath(archive)]) != root:
            raise ValueError('插件恢复归档不存在或路径异常，请保留历史并检查：' + str(archive))
        if not 0 < os.path.getsize(archive) <= self.g.get('MAX_DOWNLOAD', 256 * 1024 * 1024):
            raise ValueError('插件恢复归档为空或超过容量限制：' + archive)
        digest = state.get('sha256', '')
        if not isinstance(digest, str) or not re.fullmatch('[a-fA-F0-9]{64}', digest) \
                or (verify_digest and self.digest(archive, deadline).lower() != digest.lower()):
            raise ValueError('插件恢复归档校验失败，已停止操作：' + archive)
        return archive

    def _sources(self):
        sources = self.read(self.local(self.g['SOURCES']), {})
        if not isinstance(sources, dict):
            raise ValueError('插件来源记录格式错误，已停止操作')
        return sources

    def _capture_state(self, name, directory, doc):
        sources = self._sources()
        bundles = doc.get('dsh', {}).get('profile', {}).get('bundles', [])
        dependencies = self.g['profile_dependencies'](doc)
        dependency_groups = {section: doc[section][name] for section in
                             ('dependencies', 'devDependencies', 'optionalDependencies')
                             if name in (doc.get(section) or {})}
        marker = self.builtin.marker_path(name)
        marked = os.path.lexists(marker)
        marker_content = ''
        if marked:
            if os.path.islink(marker) or not os.path.isfile(marker):
                raise ValueError('插件禁用标记类型异常：' + marker)
            with open(marker, 'rb') as stream:
                marker_content = base64.b64encode(stream.read()).decode('ascii')
        known = name in dependencies or name in bundles
        state = {'schema': 2, 'name': name, 'version': '', 'archive': '', 'sha256': '',
                 'source': sources.get(name, ''), 'sourcePresent': name in sources,
                 'dependency': dependencies.get(name), 'dependencyPresent': name in dependencies,
                 'dependencyGroups': dependency_groups,
                 'enabled': name in bundles if known else not marked, 'disabledMarker': marked,
                 'disabledMarkerContent': marker_content, 'originalDirectory': directory or '',
                 'savedAt': int(time.time()), 'existed': bool(directory)}
        if directory:
            pkg = self.g['plugin_package'](directory)
            if pkg.get('name') != name or not str(pkg.get('version', '')):
                raise ValueError('当前插件名称或版本无法确认，已停止覆盖：' + name)
            archive = self.g['store_plugin_archive'](directory)
            state.update(version=str(pkg['version']), archive=archive, sha256=self.digest(archive))
            self._snapshot_archive(state, verify_digest=False)
        return state

    def _apply_state(self, name, state):
        """只恢复该包的来源、bundle 选择与标记；依赖规格由官方安装器和锁文件管理。"""
        sources = self._sources()
        if state.get('sourcePresent', True):
            sources[name] = state.get('source', '')
        else:
            sources.pop(name, None)
        self.write(self.local(self.g['SOURCES']), sources)
        doc = self.builtin.read_manifest()
        enabled = bool(state.get('enabled', True))
        if not isinstance(doc, dict):
            if enabled:
                raise ValueError('官方安装后 profile 清单不存在，无法恢复启用状态')
        else:
            bundles = doc.setdefault('dsh', {}).setdefault('profile', {}).setdefault('bundles', [])
            if enabled and name not in bundles:
                bundles.append(name)
                self.builtin.write_manifest(doc)
            elif not enabled and name in bundles:
                doc['dsh']['profile']['bundles'] = [item for item in bundles if item != name]
                self.builtin.write_manifest(doc)
        marker = self.builtin.marker_path(name)
        if os.path.lexists(marker) and (os.path.islink(marker) or not os.path.isfile(marker)):
            raise ValueError('插件禁用标记类型异常：' + marker)
        if state.get('disabledMarker', False):
            content = base64.b64decode(state.get('disabledMarkerContent', ''), validate=True)
            os.makedirs(os.path.dirname(marker), exist_ok=True)
            temporary = marker + '.transaction-' + uuid.uuid4().hex
            try:
                with open(temporary, 'xb') as stream:
                    stream.write(content)
                    stream.flush()
                    os.fsync(stream.fileno())
                os.replace(temporary, marker)
            finally:
                if os.path.isfile(temporary) and not os.path.islink(temporary):
                    os.unlink(temporary)
        elif os.path.isfile(marker):
            os.unlink(marker)

    def _verify_profile(self, name, version):
        directory = self.g['resolve_profile_plugin_dir'](name)
        if not directory or not os.path.isdir(directory):
            raise ValueError('官方安装后 profile 实际插件目录缺失：' + name)
        pkg = self.g['plugin_package'](directory)
        if pkg.get('name') != name:
            raise ValueError('官方安装后 profile 实际包名不匹配：' + name)
        if version and str(pkg.get('version', '')) != str(version):
            raise ValueError('官方安装后 profile 实际版本不匹配：' + name)
        doc = self.builtin.read_manifest() or {}
        if name not in self.g['profile_dependencies'](doc):
            raise ValueError('官方安装后 profile 未登记插件依赖：' + name)
        return directory, pkg

    def _uncertain(self, error):
        kind = self.g.get('OfficialInstallUncertain')
        return isinstance(kind, type) and isinstance(error, kind)

    @staticmethod
    def _profile_bundles(doc):
        if not isinstance(doc, dict):
            raise ValueError('profile 清单格式异常，不能确认插件状态')
        dsh = doc.get('dsh', {})
        if not isinstance(dsh, dict):
            raise ValueError('profile 清单 dsh 字段格式异常，不能确认插件状态')
        profile = dsh.get('profile', {})
        if not isinstance(profile, dict):
            raise ValueError('profile 清单 profile 字段格式异常，不能确认插件状态')
        bundles = profile.get('bundles', [])
        if not isinstance(bundles, list):
            raise ValueError('profile 清单 bundles 字段格式异常，不能确认插件状态')
        return bundles

    def _is_plugin_absent(self, name, deadline=None):
        self._check_recovery_deadline(deadline)
        doc = self.builtin.read_manifest()
        if doc is None:
            doc = {}
        elif not isinstance(doc, dict):
            raise ValueError('profile 清单格式异常，不能确认插件不存在')
        for section in ('dependencies', 'devDependencies', 'optionalDependencies'):
            value = doc.get(section)
            if value is not None and not isinstance(value, dict):
                raise ValueError('profile ' + section + ' 格式异常，不能确认插件不存在')
        if name in self.g['profile_dependencies'](doc):
            return False
        if name in self._profile_bundles(doc):
            return False
        node_modules = self.local(self.builtin.NODE_MODULES)
        parents = [node_modules]
        if '/' in name:
            parents.append(os.path.join(node_modules, name.split('/', 1)[0]))
        for parent in parents:
            if os.path.islink(parent) or (os.path.lexists(parent) and not os.path.isdir(parent)):
                return False
        if self.g['resolve_profile_plugin_dir'](name):
            return False
        entry = os.path.join(node_modules, *name.split('/'))
        if os.path.lexists(entry):
            return False
        lock = os.path.join(self.local(self.builtin.PROFILE), 'pnpm-lock.yaml')
        if os.path.lexists(lock):
            try:
                self._check_recovery_deadline(deadline)
                info = os.lstat(lock)
                if not stat.S_ISREG(info.st_mode) or os.path.realpath(lock) != os.path.abspath(lock) \
                        or info.st_size > 16 * 1024 * 1024:
                    return False
                with open(lock, encoding='utf-8') as stream:
                    locked = self._cleanup_yaml(stream.read(), deadline=deadline)
                if not isinstance(locked, dict):
                    return False
                importers = locked.get('importers')
                if not isinstance(importers, dict):
                    return False
                importer = importers.get('.')
                if not isinstance(importer, dict):
                    return False
                for section in ('dependencies', 'devDependencies', 'optionalDependencies'):
                    group = importer.get(section)
                    if group is None:
                        continue
                    if not isinstance(group, dict) or name in group:
                        return False
            except Exception:
                self._check_recovery_deadline(deadline)
                return False
        self._check_recovery_deadline(deadline)
        return True

    def _remove_failed_install(self, name):
        """新安装失败时仅在插件实际写入 profile 后调用官方 remove；未写入则无需清理。"""
        if self._is_plugin_absent(name):
            return
        try:
            process = self.g['run_official_command'](
                ['dsh', 'plugin', '--profile', 'web', 'remove', name],
                cwd=self.local(self.builtin.PROFILE),
                env=dict(os.environ, DSH_HOME=self.home), stdout=subprocess.PIPE,
                stderr=subprocess.PIPE, text=True, timeout=120)
        except subprocess.TimeoutExpired as error:
            kind = self.g.get('OfficialInstallUncertain', ValueError)
            raise kind('官方清理超时，需先回查 profile 状态，禁止自动重做') from error
        if process.returncode:
            detail = ((process.stderr or '') + '\n' + (process.stdout or '')).strip()[-1200:]
            if 'ERR_PNPM_CANNOT_REMOVE_MISSING_DEPS' in detail and self._is_plugin_absent(name):
                return
            raise ValueError('新安装失败后的官方清理失败：' + (detail or str(process.returncode)))
        if not self._is_plugin_absent(name):
            raise ValueError('新安装失败后的官方清理回查未通过：' + name)

    def _commit_history(self, name, backup, work):
        target = self.history_path(name)
        previous = os.path.join(work, 'previous-history')
        if os.path.islink(target) or (os.path.lexists(target) and not os.path.isdir(target)):
            raise ValueError('插件历史目录类型异常，已停止提交')
        moved = False
        if os.path.isdir(target):
            os.replace(target, previous)
            moved = True
        try:
            os.replace(backup, target)
        except Exception as error:
            if moved:
                try:
                    os.replace(previous, target)
                except Exception as restore_error:
                    raise RuntimeError('历史提交失败：' + str(error) + '；原历史恢复失败：' +
                                       str(restore_error) + '；原历史保留于：' + previous) from error
            raise

    def _check_pending_transactions(self):
        """安装、回退与注册/开关共用同一未完成事务检查。"""
        try:
            self.builtin.assert_no_pending_plugin_transactions()
        except RuntimeError as error:
            raise ValueError(str(error)) from error

    def _reconcile_processes(self, owned_lock=None):
        """只读 /proc；不能排除活 writer 时失败关闭，不向任何进程发信号。"""
        try:
            pids = [entry for entry in os.listdir('/proc') if entry.isdigit()]
            for pid in pids:
                try:
                    with open('/proc/' + pid + '/cmdline', 'rb') as stream:
                        args = [part.decode('utf-8', 'replace') for part in stream.read().split(b'\0') if part]
                    if not args:
                        continue
                    executables = [os.path.basename(arg) for arg in args[:3]]
                    package_writer = any(re.fullmatch(r'(?:pnpm(?:\.c?js)?|git|git-remote-.+)', arg)
                                         for arg in executables)
                    official_writer = 'plugin' in args and any(arg in ('add', 'remove') for arg in args) \
                        and any(arg == 'dsh' or arg.endswith('/dsh/lib/bin.js') or arg.endswith('/dsh/bin.js')
                                or arg.endswith('/dsh') for arg in args[:3])
                    if package_writer or official_writer:
                        raise ValueError('仍有官方 writer 或 pnpm/git 活进程，不能确认恢复：PID ' + pid)
                except (FileNotFoundError, ProcessLookupError):
                    continue
        except OSError as error:
            raise ValueError('无法完整检查 /proc，不能确认 writer 已退出：' + str(error)) from error
        lock = self.local(os.path.join(self.builtin.PROFILE, 'package.json.lock'))
        if owned_lock is not None and not os.path.lexists(lock):
            raise ValueError('官方锁已丢失，不能确认恢复')
        if os.path.lexists(lock):
            if os.path.realpath(lock) != os.path.abspath(lock) or not os.path.isfile(lock):
                raise ValueError('官方锁路径类型异常，不能确认恢复')
            with open(lock, encoding='ascii') as stream:
                content = stream.read(64)
            if not re.fullmatch(r'[1-9][0-9]*\n?', content):
                raise ValueError('官方锁 PID 格式异常，不能确认恢复')
            pid = int(content.strip())
            if owned_lock is not None:
                held = os.stat(lock, follow_symlinks=False)
                if owned_lock != (held.st_dev, held.st_ino, pid):
                    raise ValueError('官方锁 PID 或文件身份发生变化，不能确认恢复')
            try:
                os.kill(pid, 0)
            except ProcessLookupError:
                if owned_lock is not None:
                    raise ValueError('官方锁所有者已退出，不能确认恢复')
                # 只证明锁主人已退出；不删除锁，留给官方 dead-lock takeover。
            except OSError as error:
                raise ValueError('无法证明官方锁 PID 已退出') from error
            else:
                if owned_lock is None:
                    raise ValueError('官方锁 PID 仍存活，不能确认恢复：' + str(pid))
                with open('/proc/' + str(pid) + '/stat', encoding='ascii') as stream:
                    if stream.read().rsplit(') ', 1)[1].split()[0] in ('Z', 'X'):
                        raise ValueError('官方锁所有者已退出，不能确认恢复')

    @staticmethod
    def _check_recovery_deadline(deadline):
        if deadline is not None and time.monotonic() >= deadline:
            raise ValueError('自动回查超过 5 秒预算，保留事务和备份；请手动回查')

    def _compare_archive(self, directory, state, deadline=None):
        archive = self._snapshot_archive(state, deadline=deadline)
        if os.path.realpath(archive) != os.path.abspath(archive):
            raise ValueError('备份归档路径经过软链接')
        excluded = {'node_modules', '.git', '.cache', '__pycache__', '.pnpm-store'}
        actual = {}
        for base, dirs, files in os.walk(directory, topdown=True, followlinks=False):
            self._check_recovery_deadline(deadline)
            dirs[:] = sorted(item for item in dirs if item not in excluded)
            for item in list(dirs) + sorted(files):
                self._check_recovery_deadline(deadline)
                if item in excluded:
                    continue
                path = os.path.join(base, item)
                relative = os.path.relpath(path, directory)
                info = os.lstat(path)
                if stat.S_ISLNK(info.st_mode):
                    actual[relative] = ('link', stat.S_IMODE(info.st_mode), os.readlink(path))
                    if item in dirs:
                        dirs.remove(item)
                elif stat.S_ISDIR(info.st_mode):
                    actual[relative] = ('dir', stat.S_IMODE(info.st_mode), '')
                elif stat.S_ISREG(info.st_mode):
                    actual[relative] = ('file', stat.S_IMODE(info.st_mode), self.digest(path, deadline))
                else:
                    raise ValueError('实际插件包含无法比较的文件类型：' + relative)
        expected = {}
        with tarfile.open(archive, 'r:gz') as package:
            for member in package:
                self._check_recovery_deadline(deadline)
                if member.name.rstrip('/') == 'package':
                    if not member.isdir() or stat.S_IMODE(os.stat(directory).st_mode) != member.mode & 0o7777:
                        raise ValueError('插件根目录类型或权限与备份不一致')
                    continue
                if not member.name.startswith('package/'):
                    raise ValueError('备份归档路径异常')
                relative = member.name[len('package/'):].rstrip('/')
                if not relative or relative in expected or any(part in ('', '.', '..') for part in relative.split('/')):
                    raise ValueError('备份归档路径重复或异常')
                if member.isfile():
                    with package.extractfile(member) as stream:
                        digest = hashlib.sha256()
                        for chunk in iter(lambda: stream.read(65536), b''):
                            self._check_recovery_deadline(deadline)
                            digest.update(chunk)
                    value = ('file', member.mode & 0o7777, digest.hexdigest())
                elif member.isdir():
                    value = ('dir', member.mode & 0o7777, '')
                elif member.issym():
                    value = ('link', member.mode & 0o7777, member.linkname)
                else:
                    raise ValueError('备份归档文件类型异常')
                expected[relative] = value
        if not expected or actual != expected:
            raise ValueError('实际插件文件、内容、类型或权限与备份不一致，保持事务阻断')
        return len(expected)

    def _reconcile_check(self, key, owned_lock=None, deadline=None):
        if not isinstance(key, str) or not re.fullmatch('[a-f0-9]{32}', key):
            raise ValueError('回查需要精确的 32 位事务 ID')
        work = self.path('plugin-transactions/' + key)
        for relative in ('', 'backup', 'operation.json', 'backup/state.json'):
            path = os.path.join(work, relative) if relative else work
            if os.path.realpath(path) != os.path.abspath(path) or not os.path.exists(path):
                raise ValueError('事务或备份路径缺失/经过软链接，不能确认恢复')
        operation = self.read(os.path.join(work, 'operation.json'), {})
        state = self.read(os.path.join(work, 'backup/state.json'), {})
        if not isinstance(operation, dict) or operation.get('phase') not in (
                'installing', 'uncertain', 'recovery-required', 'restoring', 'verified', 'restored'):
            raise ValueError('该事务阶段不能通过旧态回查恢复')
        name = operation.get('name')
        required = {'dependencyGroups', 'enabled', 'sourcePresent', 'disabledMarker',
                    'disabledMarkerContent', 'originalDirectory', 'existed', 'version'}
        if not self.builtin.valid_name(name) or not isinstance(state, dict) \
                or state.get('schema') != 2 or state.get('name') != name or not required.issubset(state) \
                or not isinstance(state.get('existed'), bool):
            raise ValueError('备份状态不完整或不是已有插件的旧态，需人工处理')
        self._reconcile_processes(owned_lock)
        if os.path.lexists(os.path.join(work, 'previous-history')):
            raise ValueError('事务中存在待归位的历史，需人工处理')
        doc = self.builtin.read_manifest()
        if doc is None:
            doc = {}
        elif not isinstance(doc, dict):
            raise ValueError('profile 清单格式异常，需人工处理')
        groups = {}
        for section in ('dependencies', 'devDependencies', 'optionalDependencies'):
            value = doc.get(section)
            if value is None:
                continue
            if not isinstance(value, dict):
                raise ValueError('profile ' + section + ' 格式异常，需人工处理')
            if name in value:
                groups[section] = value[name]
        bundles = self._profile_bundles(doc)
        sources = self._sources()
        if (name in sources) != state['sourcePresent'] or \
                (state['sourcePresent'] and sources[name] != state.get('source')):
            raise ValueError('插件来源与备份不一致')
        marker = self.builtin.marker_path(name)
        if os.path.realpath(os.path.dirname(marker)) != os.path.abspath(os.path.dirname(marker)) \
                or os.path.islink(marker) or os.path.lexists(marker) != state['disabledMarker']:
            raise ValueError('插件禁用标记与备份不一致或路径异常')
        if state['disabledMarker']:
            if not os.path.isfile(marker):
                raise ValueError('插件禁用标记类型异常')
            with open(marker, 'rb') as stream:
                if base64.b64encode(stream.read()).decode('ascii') != state['disabledMarkerContent']:
                    raise ValueError('插件禁用标记内容与备份不一致')
        if not state['existed']:
            if state.get('archive') != '' or state.get('sha256') != '' \
                    or state.get('originalDirectory') != '' or state.get('version') != '' \
                    or state.get('dependencyPresent', False) is not False \
                    or state.get('dependency', None) is not None \
                    or not isinstance(state.get('dependencyGroups'), dict) \
                    or state['dependencyGroups'] or groups != state['dependencyGroups'] \
                    or name in bundles or not self._is_plugin_absent(name, deadline=deadline):
                raise ValueError('新装失败事务的目标插件仍存在残留或空快照不完整，需人工处理')
            self._reconcile_processes(owned_lock)
            self._check_recovery_deadline(deadline)
            return work, operation, {'name': name, 'version': '', 'filesCompared': 0,
                    'legacySnapshot': False, 'absentConfirmed': True,
                    'scope': '确认新装目标未写入 profile、node_modules、来源或禁用标记；不证明无关 profile 字段'}
        directory = self.g['resolve_profile_plugin_dir'](name)
        original = state.get('originalDirectory')
        if not isinstance(original, str) or not os.path.isabs(original) or not directory \
                or os.path.realpath(directory) != os.path.realpath(original):
            raise ValueError('profile 实际包路径与备份旧路径不一致')
        pkg = self.g['plugin_package'](directory)
        if pkg.get('name') != name or str(pkg.get('version', '')) != state.get('version'):
            raise ValueError('实际插件包名/版本与备份不一致')
        if groups != state['dependencyGroups'] or (name in bundles) != state['enabled'] \
                or bundles.count(name) > 1:
            raise ValueError('profile 依赖或启用状态与备份不一致')
        count = self._compare_archive(directory, state, deadline)
        self._reconcile_processes(owned_lock)
        self._check_recovery_deadline(deadline)
        return work, operation, {'name': name, 'version': state['version'], 'filesCompared': count,
                'legacySnapshot': True, 'scope': '目标插件归档、依赖、启用、来源和禁用标记；不证明无关 profile 字段'}

    def reconcile(self, key, commit=False):
        """默认纯回查；显式确认只解除该事务阻断，不安装、清锁或改写 profile。"""
        if commit:
            with self.builtin.operation_lock():
                # 与官方 writer 使用同一 O_EXCL PID 锁。已有锁即拒绝，不接管或清除死锁。
                profile = self.local(self.builtin.PROFILE)
                if os.path.realpath(profile) != os.path.abspath(profile):
                    raise ValueError('profile 路径经过软链接，不能确认恢复')
                lock = os.path.join(profile, 'package.json.lock')
                try:
                    descriptor = os.open(lock, os.O_WRONLY | os.O_CREAT | os.O_EXCL |
                                         getattr(os, 'O_NOFOLLOW', 0), 0o600)
                except FileExistsError as error:
                    raise ValueError('官方锁仍存在；仅可只读回查，请交由官方安全接管死锁后再显式确认') from error
                owned = os.fstat(descriptor)
                identity = (owned.st_dev, owned.st_ino, os.getpid())
                try:
                    os.write(descriptor, (str(os.getpid()) + '\n').encode('ascii'))
                    os.fsync(descriptor)
                    work, operation, evidence = self._reconcile_check(key, owned_lock=identity)
                    self._record_operation(work, operation, 'restored', reconciled=evidence)
                finally:
                    os.close(descriptor)
                    try:
                        current = os.stat(lock, follow_symlinks=False)
                        if (current.st_dev, current.st_ino) == identity[:2] and not os.path.islink(lock):
                            with open(lock, encoding='ascii') as stream:
                                own_content = stream.read(64)
                            if own_content == str(os.getpid()) + '\n':
                                os.unlink(lock)
                    except FileNotFoundError:
                        pass
        else:
            work, operation, evidence = self._reconcile_check(key)
        self.g['result']('ok', '已确认备份旧态并解除该事务阻断；快照保留' if commit else
                         '备份旧态一致；只读回查通过，显式 --restore-confirmed 才解除阻断',
                         transaction=key, restored=commit, evidence=evidence)
        return 0

    @contextmanager
    def _official_recovery_lock(self, profile=None):
        """由当前 dsh 安装中的 withFileLock 持锁；Python 不自行删除或接管官方锁。"""
        profile = self.local(self.builtin.PROFILE) if profile is None else profile
        lock = os.path.join(profile, 'package.json.lock')
        if os.path.realpath(profile) != os.path.abspath(profile) or os.path.islink(lock):
            raise ValueError('profile 或官方锁路径经过软链接，不能自动恢复')
        node, dsh = shutil.which('node'), shutil.which('dsh')
        if not node or not dsh:
            raise ValueError('找不到官方 dsh/node，保留事务等待手动回查')
        script = """
import { realpathSync } from 'node:fs';
import { createRequire } from 'node:module';
import { pathToFileURL } from 'node:url';
const require = createRequire(realpathSync(process.argv[1]));
const { withFileLock } = await import(pathToFileURL(require.resolve('@deepseek-ai/dsh-atomic-write')));
await withFileLock(process.argv[2], async () => {
    process.stdout.write('LOCKED\\n');
    for await (const chunk of process.stdin) { /* EOF 释放官方锁，父进程退出也会关闭管道。 */ }
}, { waitMs: 1000 });
"""
        process = subprocess.Popen([node, '--input-type=module', '-e', script, dsh,
                                    os.path.join(profile, 'package.json')],
                                   stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                   text=True, close_fds=True)
        body_failed = True
        try:
            if not select.select([process.stdout], [], [], 4)[0]:
                raise ValueError('官方锁接管未及时完成，保留事务')
            if process.stdout.readline() != 'LOCKED\n':
                raise ValueError('官方锁接管失败，保留事务等待重新检查')
            held = os.stat(lock, follow_symlinks=False)
            with open(lock, encoding='ascii') as stream:
                if not stat.S_ISREG(held.st_mode) or stream.read(64) != str(process.pid) + '\n':
                    raise ValueError('官方锁所有者发生变化，停止自动恢复')
            yield (held.st_dev, held.st_ino, process.pid)
            body_failed = False
        finally:
            # 仅关闭本次 helper 的管道；不向安装进程或 DSH 服务发送信号。
            try:
                process.communicate(timeout=3)
            except subprocess.TimeoutExpired:
                process.terminate()
                process.communicate(timeout=2)
            if process.returncode and not body_failed:
                raise ValueError('官方锁助手未正常退出，保留诊断记录并请重新检查')

    @staticmethod
    def _cleanup_identity(path):
        """不跟随链接；删除前用文件身份和时间戳回查规划时的完整输入。"""
        if os.path.realpath(path) != os.path.abspath(path):
            raise ValueError('清理路径经过软链接，保留全部文件：' + path)
        info = os.lstat(path)
        if not (stat.S_ISREG(info.st_mode) or stat.S_ISDIR(info.st_mode)):
            raise ValueError('清理路径类型无法确认：' + path)
        return (info.st_dev, info.st_ino, info.st_mode, info.st_size,
                info.st_mtime_ns, info.st_ctime_ns)

    def _cleanup_profiles(self):
        root = self.path('profiles')
        if not os.path.lexists(root):
            return []
        if not stat.S_ISDIR(self._cleanup_identity(root)[2]):
            raise ValueError('profiles 根路径不是目录，未清理：' + root)
        profiles = []
        for name in sorted(os.listdir(root)):
            # pnpm 的共享存储不是 profile，绝不能递归扫描其 package.json。
            if name == 'node_modules':
                continue
            path = os.path.join(root, name)
            if not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._-]*', name) \
                    or not stat.S_ISDIR(self._cleanup_identity(path)[2]):
                raise ValueError('无法确认 profile 目录，未清理：' + path)
            manifest = os.path.join(path, 'package.json')
            if not os.path.lexists(manifest) or not stat.S_ISREG(self._cleanup_identity(manifest)[2]):
                raise ValueError('profile 清单缺失或类型异常，无法确认引用，未清理：' + path)
            profiles.append(path)
        return profiles

    @staticmethod
    def _cleanup_json(text):
        def pairs(items):
            result = {}
            for key, value in items:
                if key in result:
                    raise ValueError('JSON 记录包含重复字段')
                result[key] = value
            return result
        return json.loads(text, object_pairs_hook=pairs)

    def _cleanup_yaml(self, text, deadline=None):
        """安全解析锁文件；没有 Python YAML 时复用官方安装随附的 yaml。"""
        self._check_recovery_deadline(deadline)
        try:
            import yaml
        except ImportError:
            node, dsh = shutil.which('node'), shutil.which('dsh')
            if not node or not dsh:
                raise ValueError('缺少 pnpm 锁文件解析器，保留全部归档')
            timeout = 10
            if deadline is not None:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    self._check_recovery_deadline(deadline)
                timeout = min(timeout, remaining)
            script = """
import { realpathSync } from 'node:fs';
import { createRequire } from 'node:module';
const require = createRequire(realpathSync(process.argv[1]));
const { parseDocument } = require('yaml');
let text = '';
for await (const chunk of process.stdin) text += chunk;
const doc = parseDocument(text, { uniqueKeys: true });
if (doc.errors.length) throw doc.errors[0];
process.stdout.write(JSON.stringify(doc.toJS({ maxAliasCount: 100 })));
"""
            try:
                process = subprocess.run([node, '--input-type=module', '-e', script, dsh], input=text,
                                         stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
                                         timeout=timeout)
            except subprocess.TimeoutExpired as error:
                raise ValueError('pnpm 锁文件无法安全解析，保留全部归档') from error
            self._check_recovery_deadline(deadline)
            if process.returncode:
                raise ValueError('pnpm 锁文件无法安全解析，保留全部归档')
            return self._cleanup_json(process.stdout)
        class Loader(yaml.SafeLoader):
            pass
        def mapping(loader, node, deep=False):
            result = {}
            for key_node, value_node in node.value:
                key = loader.construct_object(key_node, deep=deep)
                if not isinstance(key, (str, int, float, bool)) or key in result:
                    raise ValueError('pnpm 锁文件含重复或复杂键')
                result[key] = loader.construct_object(value_node, deep=deep)
            return result
        Loader.add_constructor(yaml.resolver.BaseResolver.DEFAULT_MAPPING_TAG, mapping)
        result = yaml.load(text, Loader=Loader)
        self._check_recovery_deadline(deadline)
        return result

    def _cleanup_writers(self, locks):
        web = self.local(self.builtin.PROFILE)
        self._reconcile_processes(locks.get(web))
        for profile, identity in locks.items():
            lock = os.path.join(profile, 'package.json.lock')
            held = os.lstat(lock)
            if not stat.S_ISREG(held.st_mode) or os.path.realpath(lock) != os.path.abspath(lock):
                raise ValueError('官方锁类型发生变化，未清理')
            with open(lock, encoding='ascii') as stream:
                record = stream.read(64)
            if (held.st_dev, held.st_ino, int(record.strip())) != identity or record != str(identity[2]) + '\n':
                raise ValueError('官方锁身份发生变化，未清理')
            os.kill(identity[2], 0)
            with open('/proc/' + str(identity[2]) + '/stat', encoding='ascii') as stream:
                if stream.read().rsplit(') ', 1)[1].split()[0] in ('Z', 'X'):
                    raise ValueError('官方锁助手已退出，未清理')
        # 下载/预览不一定持 DSHA 锁；不能与另一条管理器命令并行清理临时包。
        for pid in os.listdir('/proc'):
            if not pid.isdigit() or int(pid) == os.getpid():
                continue
            try:
                with open('/proc/' + pid + '/cmdline', 'rb') as stream:
                    args = [part.decode('utf-8', 'replace') for part in stream.read().split(b'\0') if part]
                if any(os.path.basename(arg) == 'plugin-manager.py' for arg in args[:3]):
                    raise ValueError('其他插件管理命令仍在运行，未清理：PID ' + pid)
                if any(re.fullmatch(r'(?:npm(?:\.c?js)?|yarn(?:\.c?js)?|corepack)', os.path.basename(arg))
                       for arg in args[:3]):
                    raise ValueError('其他包管理器仍在运行，未清理：PID ' + pid)
            except (FileNotFoundError, ProcessLookupError):
                continue

    def _cleanup_plan(self, profiles):
        watched, references, candidates = {}, set(), []
        kept = {'archives': 0, 'histories': 0, 'previews': 0, 'retired': 0}
        maximum = self.g.get('MAX_FILES', 20000)

        def watch(path):
            identity = self._cleanup_identity(path)
            previous = watched.setdefault(path, identity)
            if previous != identity:
                raise ValueError('规划期间文件发生变化：' + path)
            return identity

        def text_file(path):
            identity = watch(path)
            if not stat.S_ISREG(identity[2]) or identity[3] > 16 * 1024 * 1024:
                raise ValueError('清理记录不是普通文件或过大：' + path)
            with open(path, encoding='utf-8') as stream:
                return stream.read()

        def document(path):
            value = self._cleanup_json(text_file(path))
            if not isinstance(value, dict):
                raise ValueError('清理记录不是对象：' + path)
            return value

        def directory(path):
            if not os.path.lexists(path):
                return []
            if not stat.S_ISDIR(watch(path)[2]):
                raise ValueError('插件管理目录类型异常：' + path)
            return sorted(os.listdir(path))

        def strings(value, active=None, seen=None):
            active = set() if active is None else active
            seen = set() if seen is None else seen
            if isinstance(value, str):
                yield value
            elif isinstance(value, (dict, list)):
                if id(value) in active:
                    raise ValueError('锁文件包含循环引用')
                if id(value) in seen:
                    return
                if len(active) > 100 or len(seen) > 100000:
                    raise ValueError('锁文件结构过大或嵌套过深')
                active.add(id(value))
                seen.add(id(value))
                for item in (list(value) + list(value.values()) if isinstance(value, dict) else value):
                    yield from strings(item, active, seen)
                active.remove(id(value))
            elif value is not None and not isinstance(value, (int, float, bool)):
                raise ValueError('锁文件包含未知数据类型')

        def collect(value, base, target=references):
            for item in strings(value):
                # pnpm 的 key/version 会附加 peer 后缀，文件名出现即保留，宁可多留。
                target.update(os.path.join(self.path('plugin-archives'), filename.lower()) for filename in
                              re.findall(r'[a-fA-F0-9]{64}\.tgz', urllib.parse.unquote(item)))
                sources = [match[1] for match in re.finditer(r'(?:file|link):([^\r\n]+)', item)]
                if item.startswith(('/', './', '../', '~/')):
                    sources.append(item)
                for source in sources:
                    source = urllib.parse.unquote(source.split('(', 1)[0])
                    if not source or '\x00' in source or '\\' in source:
                        raise ValueError('本地依赖路径无法确认')
                    if source.startswith('//'):
                        source = source[2:]
                        if not source.startswith('/'):
                            raise ValueError('本地依赖包含远端主机，无法确认')
                    # npm 本地规格和 URI 对 ?/# 的解释可能不同；两种解释一并保留。
                    for interpretation in {source, re.split(r'[?#]', source, maxsplit=1)[0]}:
                        if not interpretation:
                            raise ValueError('本地依赖 URI 路径无法确认')
                        interpretation = os.path.expanduser(interpretation)
                        path = self.local(interpretation) if os.path.isabs(interpretation) else os.path.join(base, interpretation)
                        # 同时保护词法路径和解析目标，任何一端命中都不能删除。
                        target.update((os.path.abspath(path), os.path.realpath(path)))

        def manifest(path, target=references):
            doc = document(path)
            for section in ('dependencies', 'devDependencies', 'optionalDependencies', 'peerDependencies'):
                group = doc.get(section, {})
                if not isinstance(group, dict) or any(not isinstance(spec, str) for spec in group.values()):
                    raise ValueError('profile 依赖格式异常：' + path)
                collect(group, os.path.dirname(path), target)
            return doc

        def state(path, expected=None, target=references):
            doc = document(path)
            name = doc.get('name')
            if not self.builtin.valid_name(name) or (expected is not None and name != expected):
                raise ValueError('历史或事务备份的插件名异常：' + path)
            if doc.get('schema') == 2:
                if not doc.get('archive') and doc.get('existed') is False:
                    if doc.get('archive') != '' or doc.get('sha256') != '':
                        raise ValueError('空快照记录不完整：' + path)
                    return doc
                archive = self.local(doc.get('archive', '')) if isinstance(doc.get('archive'), str) else ''
                digest = doc.get('sha256', '')
                root = self.path('plugin-archives')
                if not archive or not os.path.isabs(archive) or os.path.dirname(archive) != root \
                        or not re.fullmatch(r'[a-f0-9]{64}\.tgz', os.path.basename(archive)) \
                        or not isinstance(digest, str) or digest.lower() != os.path.basename(archive)[:-4]:
                    raise ValueError('恢复归档记录无法确认：' + path)
                identity = watch(archive)
                if not stat.S_ISREG(identity[2]) or identity[3] <= 0:
                    raise ValueError('恢复归档不是非空普通文件：' + path)
                target.add(archive)
            elif doc.get('schema') not in (None, 1):
                raise ValueError('未知历史版本，保留全部文件：' + path)
            else:
                package = os.path.join(os.path.dirname(path), 'package', 'package.json')
                pkg = manifest(package, target)
                if pkg.get('name') != name or str(pkg.get('version', '')) != str(doc.get('version', '')):
                    raise ValueError('旧版历史包与记录不一致：' + path)
            collect(doc, os.path.dirname(path), target)
            return doc

        def tree(path):
            total, entries = 0, 0
            pending = [path]
            while pending:
                current = pending.pop()
                identity = watch(current)
                entries += 1
                if entries > maximum:
                    raise ValueError('候选目录超过清理扫描上限，保留：' + path)
                if stat.S_ISDIR(identity[2]):
                    pending.extend(os.path.join(current, name) for name in directory(current))
                else:
                    total += identity[3]
            return total

        for profile in profiles:
            watch(profile)
            package = os.path.join(profile, 'package.json')
            lock = os.path.join(profile, 'pnpm-lock.yaml')
            if os.path.lexists(package):
                manifest(package)
            if os.path.lexists(lock):
                text = text_file(lock)
                doc = self._cleanup_yaml(text)
                if not isinstance(doc, dict) or not isinstance(doc.get('lockfileVersion'), (str, int, float)):
                    raise ValueError('pnpm 锁文件版本或结构无法确认：' + lock)
                collect(doc, profile)

        histories = self.path('plugin-history')
        for key in directory(histories):
            path = os.path.join(histories, key)
            if not re.fullmatch(r'[a-f0-9]{32}', key):
                raise ValueError('未知历史记录，保留全部文件：' + path)
            directory(path)
            doc = state(os.path.join(path, 'state.json'))
            if hashlib.sha256(doc['name'].encode()).hexdigest()[:32] != key:
                raise ValueError('插件历史目录与插件名不匹配：' + path)
            kept['histories'] += 1

        transactions = self.path('plugin-transactions')
        for key in directory(transactions):
            path = os.path.join(transactions, key)
            children = directory(path)
            if not re.fullmatch(r'[a-f0-9]{32}', key):
                raise ValueError('未知插件事务，保留全部文件：' + path)
            operation = document(os.path.join(path, 'operation.json'))
            if operation.get('phase') not in ('restored', 'committed') \
                    or not self.builtin.valid_name(operation.get('name')):
                raise ValueError('存在未结束或未知插件事务，未清理：' + path)
            if set(children) - {'operation.json', 'writer.json', 'backup', 'previous-history'}:
                raise ValueError('事务包含未知记录，未清理：' + path)
            held_refs = set()
            for child in ('backup', 'previous-history'):
                if child in children:
                    if child == 'previous-history' and operation['phase'] == 'restored':
                        raise ValueError('恢复事务仍保存待归位历史，未清理：' + path)
                    state(os.path.join(path, child, 'state.json'), operation['name'], held_refs)
            if 'writer.json' in children:
                writer = document(os.path.join(path, 'writer.json'))
                pid = writer.get('pid')
                if not isinstance(pid, int) or isinstance(pid, bool) or pid <= 0:
                    raise ValueError('事务 writer 身份无法确认：' + path)
                try:
                    os.kill(pid, 0)
                except ProcessLookupError:
                    pass
                else:
                    raise ValueError('事务 writer PID 仍存在，未清理：' + str(pid))
            candidates.append({'path': path, 'kind': 'transaction', 'bytes': tree(path), '_references': held_refs})

        previews = self.path('plugin-previews')
        for key in directory(previews):
            path = os.path.join(previews, key)
            children = directory(path)
            if not re.fullmatch(r'[a-f0-9]{32}', key) or set(children) != {'preview.json', 'archive'}:
                raise ValueError('预览未完成或包含未知记录，未清理：' + path)
            preview = document(os.path.join(path, 'preview.json'))
            created = preview.get('createdAt')
            digest = preview.get('sha256', '')
            if preview.get('previewId') != key or not isinstance(created, (int, float)) \
                    or isinstance(created, bool) or not 0 < created <= time.time() \
                    or not isinstance(digest, str) or not re.fullmatch(r'[a-f0-9]{64}', digest) \
                    or not isinstance(preview.get('items'), list) or not preview['items'] \
                    or any(not isinstance(item, dict) or not self.builtin.valid_name(item.get('name'))
                           for item in preview['items']):
                raise ValueError('预览记录无法确认，未清理：' + path)
            size = tree(path)
            if self.digest(os.path.join(path, 'archive')) != digest:
                raise ValueError('预览归档校验失败，未清理：' + path)
            if time.time() - created > 7200 and time.time() - os.path.getmtime(path) > 7200:
                candidates.append({'path': path, 'kind': 'preview', 'bytes': size, '_references': set()})
            else:
                references.add(path)
                collect(preview, path)
                kept['previews'] += 1

        # retired 可能含本地依赖或全局链接；本轮只保留，不递归读取或删除。
        retired = self.path('plugin-retired')
        kept['retired'] = len(directory(retired))
        archives = self.path('plugin-archives')
        for filename in directory(archives):
            path = os.path.join(archives, filename)
            identity = watch(path)
            if not re.fullmatch(r'[a-f0-9]{64}\.tgz', filename) or not stat.S_ISREG(identity[2]) \
                    or identity[3] <= 0 or self.digest(path) != filename[:-4]:
                raise ValueError('归档名称、类型或内容无法确认，未清理：' + path)
            candidates.append({'path': path, 'kind': 'archive', 'bytes': identity[3], '_references': set()})

        def referenced(item):
            path = item['path']
            return any(os.path.commonpath([path, ref]) in (path, ref) for ref in references)

        # 若一个已结束事务仍被本地依赖引用，连同其中恢复归档一并保留。
        changed = True
        while changed:
            changed = False
            for item in list(candidates):
                if referenced(item):
                    references.update(item['_references'])
                    candidates.remove(item)
                    kept[item['kind'] + 's'] = kept.get(item['kind'] + 's', 0) + 1
                    changed = True
        for item in candidates:
            item.pop('_references')
        return candidates, kept, watched

    def cleanup_archives(self, commit=False):
        """无定时的按引用 GC；默认仅规划，任一未知输入均在删除前失败关闭。"""
        result = {'status': 'skipped', 'message': '', 'bytesFreed': 0, 'bytesReclaimable': 0,
                  'candidates': [], 'deleted': [], 'candidateCount': 0, 'deletedCount': 0,
                  'kept': {}, 'retiredPolicy': '保留全部退役目录，尚未证明全局链接和本地依赖均已解除'}
        deleting = None
        try:
            with self.builtin.operation_lock(blocking=False), ExitStack() as stack:
                self._cleanup_identity(self.home)
                profiles = self._cleanup_profiles()
                locks = {profile: stack.enter_context(self._official_recovery_lock(profile)) for profile in profiles}
                self._cleanup_writers(locks)
                candidates, kept, watched = self._cleanup_plan(profiles)
                if profiles != self._cleanup_profiles():
                    raise ValueError('规划期间 profile 列表发生变化，未清理')
                self._cleanup_writers(locks)
                for path, identity in watched.items():
                    if self._cleanup_identity(path) != identity:
                        raise ValueError('规划后文件发生变化，未清理：' + path)
                result.update(candidates=candidates, candidateCount=len(candidates), kept=kept,
                              bytesReclaimable=sum(item['bytes'] for item in candidates))
                if commit:
                    # 先删除终结事务，再删无引用归档；出错即停，不继续扩大部分清理。
                    for item in sorted(candidates, key=lambda item: item['kind'] == 'archive'):
                        if self._cleanup_identity(item['path']) != watched[item['path']]:
                            raise ValueError('删除前候选发生变化，停止清理：' + item['path'])
                        deleting = item['path']
                        if item['kind'] == 'archive':
                            os.unlink(item['path'])
                        else:
                            shutil.rmtree(item['path'])
                        result['deleted'].append(item)
                        result['bytesFreed'] += item['bytes']
                        result['deletedCount'] += 1
                        deleting = None
                result.update(status='ok', message=('已清理 %d 项无引用插件文件' % result['deletedCount'])
                              if commit else ('仅规划：%d 项无引用插件文件可清理' % len(candidates)))
        except Exception as error:
            result.update(status='partial' if result['deleted'] or deleting is not None else 'skipped',
                          message='插件空间清理已保守停止：' + str(error))
            if deleting is not None:
                result.update(failedPath=deleting, bytesFreedIsLowerBound=True)
        return result

    def recover_pending(self):
        """刷新时仅确认完整旧态；不联网、不重装、不恢复不一致的文件。"""
        recovered = []
        try:
            pending = self.builtin.pending_plugin_transactions()
            if pending:
                # 刷新不得排队等待正在安装的 DSHA writer。
                with self.builtin.operation_lock(blocking=False):
                    pending = self.builtin.pending_plugin_transactions()
                    if len(pending) > 1:
                        raise ValueError('存在多条未完成事务，需手动回查，未自动修改')
                    if pending:
                        self._reconcile_processes()
                        with self._official_recovery_lock() as identity:
                            work, operation, evidence = self._reconcile_check(
                                pending[0], owned_lock=identity, deadline=time.monotonic() + 5)
                            self._record_operation(work, operation, 'restored', reconciled=evidence)
                            recovered.append(evidence)
        except Exception as error:
            detail = '其他插件操作仍在进行，请稍后刷新' if isinstance(error, BlockingIOError) else str(error)
            message = ('原版本完整、事务已确认；官方锁释放仍需重新检查：' if recovered else
                       '自动回查未完成；插件变更仍受保护：') + detail
            self.g['result']('partial' if recovered else 'blocked', message,
                             recovered=recovered)
            return 0
        message = '上次插件操作未完成，已确认原版本完整并解除阻塞，可以重试；备份保留' if recovered else ''
        self.g['result']('ok', message, recovered=recovered)
        return 0

    def _record_operation(self, work, operation, phase, strict=True, **details):
        operation.update(details)
        operation.update(phase=phase, updatedAt=int(time.time()))
        try:
            self.write(os.path.join(work, 'operation.json'), operation)
            self._sync_directory(work)
        except Exception as error:
            message = '事务诊断记录写入失败：' + str(error) + '；事务：' + work
            if strict:
                raise RuntimeError(message) from error
            # 诊断写入失败不能阻断旧包恢复，也不能把已提交的安装误判成失败。
            print('DSHA: ' + message, flush=True)

    @staticmethod
    def _sync_directory(path):
        descriptor = os.open(path, os.O_RDONLY | getattr(os, 'O_DIRECTORY', 0))
        try:
            os.fsync(descriptor)
        finally:
            os.close(descriptor)

    @staticmethod
    def installation_message(message, installed):
        details = list(installed.get('warnings') or [])
        if installed.get('retiredPath'):
            details.append('已将未引用的旧目录移入备份区：' + installed['retiredPath'])
        return message + ('\n' + '\n'.join(details) if details else '')

    def install_package(self, spec, name, version, source='', restore_state=None, registry=''):
        """官方安装的唯一事务入口；调用方不可在已持有 operation_lock 时再次进入。"""
        registry = self.g['validate_registry'](registry)
        with self.builtin.operation_lock():
            return self._install_package_locked(spec, name, version, source, restore_state, registry)

    def _install_package_locked(self, spec, name, version, source='', restore_state=None, registry=''):
        registry = self.g['validate_registry'](registry)
        registry_options = {'registry': registry} if registry else {}
        self._check_pending_transactions()
        if not self.builtin.valid_name(name) or self.builtin.is_official_bundle(name):
            raise ValueError('官方核心或无效插件名不能由此安装')
        if restore_state is not None and (not isinstance(restore_state, dict) or restore_state.get('name') != name):
            raise ValueError('恢复状态的插件名称不匹配')
        doc = self.builtin.read_manifest() or {}
        registered = name in self.g['profile_dependencies'](doc) \
            or name in doc.get('dsh', {}).get('profile', {}).get('bundles', [])
        directory = self.g['resolve_plugin_dir'](name)
        if registered and not self.g['resolve_profile_plugin_dir'](name):
            raise ValueError('插件已登记但 profile 实际包缺失，无法备份，已停止覆盖：' + name)
        if directory and not os.path.isdir(directory):
            raise ValueError('当前插件目录缺失，无法备份：' + name)
        transaction_root = self.path('plugin-transactions')
        os.makedirs(transaction_root, mode=0o700, exist_ok=True)
        work = self.path('plugin-transactions/' + uuid.uuid4().hex)
        os.mkdir(work, mode=0o700)
        backup = os.path.join(work, 'backup')
        os.mkdir(backup, mode=0o700)
        # 快照必须先落盘，再允许官方 add 修改 profile 或 pnpm 链接。
        operation = {'name': name, 'spec': spec, 'version': str(version), 'source': source, 'registry': registry,
                     'createdAt': int(time.time())}
        self._record_operation(work, operation, 'preparing')
        try:
            previous = self._capture_state(name, directory, doc)
            self.write(os.path.join(backup, 'state.json'), previous)
            self._sync_directory(backup)
            if previous.get('archive'):
                self._sync_directory(self.path('plugin-archives'))
            self._record_operation(work, operation, 'prepared')
            self._sync_directory(work)
            self._sync_directory(transaction_root)
            self._sync_directory(self.home)
        except Exception as error:
            self._record_operation(work, operation, 'snapshot-failed', strict=False, error=str(error))
            raise ValueError('安装前快照未完成，未执行官方安装：' + str(error) + '；事务：' + work) from error
        self._record_operation(work, operation, 'installing')
        try:
            self.g['_official_transaction'] = work
            raw = self.g['cmd_official_add'](spec, name, str(version), **registry_options)
            active, pkg = self._verify_profile(name, version)
            self._record_operation(work, operation, 'verified')
            if restore_state is None:
                desired = dict(previous)
                desired.update(source=source or self.g['repository_url'](pkg) or previous.get('source', ''),
                               sourcePresent=True)
            else:
                desired = dict(restore_state)
                if desired.get('name') != name:
                    raise ValueError('恢复状态的插件名称不匹配')
            self._apply_state(name, desired)
            # 再核对实际包，防止状态保存期间路径已被外部变动。
            self._verify_profile(name, version)
            self._record_operation(work, operation, 'committing-history')
            if previous.get('existed'):
                self._commit_history(name, backup, work)
        except Exception as error:
            self.g.pop('_official_transaction', None)
            if self._uncertain(error):
                self._record_operation(work, operation, 'uncertain', strict=False, error=str(error))
                raise type(error)(str(error) + '；快照已保留，需先回查，禁止自动恢复或重做；事务：' + work) from error
            recovery_errors = []
            self._record_operation(work, operation, 'restoring', strict=False, error=str(error))
            try:
                if previous.get('existed'):
                    archive = self._snapshot_archive(previous)
                    self.g['cmd_official_add']('file:' + archive, name, previous['version'], **registry_options)
                    self._verify_profile(name, previous['version'])
                else:
                    self._remove_failed_install(name)
                restored = dict(previous)
                if not previous.get('existed'):
                    restored['enabled'] = False
                self._apply_state(name, restored)
                held_history = os.path.join(work, 'previous-history')
                if os.path.lexists(held_history):
                    raise RuntimeError('插件代码和状态已恢复，但原历史尚未归位，备份保留于：' + held_history)
            except Exception as recovery_error:
                recovery_errors.append(str(recovery_error))
                phase = 'uncertain' if self._uncertain(recovery_error) else 'recovery-required'
                self._record_operation(work, operation, phase, strict=False, recoveryError=str(recovery_error))
                if self._uncertain(recovery_error):
                    raise type(recovery_error)(str(error) + '；恢复结果不确定，需先回查：' + str(recovery_error)
                                               + '；快照和原历史已保留；事务：' + work) from recovery_error
            if recovery_errors:
                raise RuntimeError(str(error) + '；恢复未完成：' + '；'.join(recovery_errors)
                                   + '；快照和原历史已保留；事务：' + work) from error
            self._record_operation(work, operation, 'restored', strict=False)
            raise ValueError(str(error) + '；已恢复安装前的插件和状态；事务快照保留于：' + work) from error
        self.g.pop('_official_transaction', None)
        self._record_operation(work, operation, 'committed', strict=False)
        result = dict(raw) if isinstance(raw, dict) else {'result': raw}
        result.update(name=name, version=str(pkg.get('version', '')))
        warnings = list(result.get('warnings') or [])
        original = previous.get('originalDirectory', '')
        managed = self.local(os.path.join(self.g.get('PLUGIN_SRC', os.path.join(self.g['DSH_HOME'], 'plugin-src')), name))
        if original and os.path.realpath(original) != os.path.realpath(active) \
                and os.path.abspath(original) != os.path.abspath(managed):
            display_path = self.g.get('container_path', lambda path: path)(original)
            warnings.append('旧版目录不属于可退役的 DSHA plugin-src 精确路径，未搬动该目录：' + display_path)
        # 旧目录只有在新包核验和历史提交均完成后，才允许退役。
        try:
            retired = self.g['retire_legacy_directory'](name, active) or {}
            warnings.extend(retired.get('warnings') or [])
            if retired.get('retiredPath'):
                result['retiredPath'] = retired['retiredPath']
        except Exception as error:
            warnings.append('插件已安装，但旧目录退役失败：' + str(error))
        try:
            # 归档区不随事务清理；当前 file: 依赖可能仍引用其中任一 tgz。
            shutil.rmtree(work)
        except OSError as error:
            warnings.append('插件已安装，但事务目录清理失败：' + work + '：' + str(error))
        if warnings:
            result['warnings'] = warnings
        return result

    def clear_history(self, name):
        path = self.history_path(name)
        if os.path.islink(path):
            raise ValueError('插件历史目录是软链接，已停止清理')
        if os.path.isdir(path):
            shutil.rmtree(path)

    def dsh_version(self):
        for path in ('/usr/local/lib/node_modules/@deepseek-ai/dsh/package.json', '/root/dsh-src/package.json'):
            value = self.read(self.local(path), {})
            if value.get('name') == '@deepseek-ai/dsh':
                return value.get('version', '')
        return ''

    def metadata(self, root):
        pkg = self.g['plugin_package'](root)
        author = pkg.get('author', '')
        if isinstance(author, dict):
            author = author.get('name', '')
        requirement = (pkg.get('peerDependencies') or {}).get('@deepseek-ai/dsh') or (pkg.get('engines') or {}).get('dsh') or ''
        if not isinstance(requirement, str):
            requirement = ''
        installed = self.dsh_version()
        accepted = accepts_version(installed, requirement) if installed and requirement else None
        state = 'compatible' if accepted is True else 'incompatible' if accepted is False else 'unknown'
        text = ('适用 dsh：' + requirement if requirement else '作者未声明 dsh 兼容范围')
        text += '；当前：' + (installed or '版本未知')
        if accepted is False:
            text += '。版本不匹配，安装前请确认作者说明'
        elif accepted is None:
            text += '。兼容性需要确认'
        return {'name': pkg['name'], 'version': str(pkg.get('version', '')), 'author': str(author)[:200] or '未注明',
                'description': str(pkg.get('description', ''))[:1500], 'requiredDsh': requirement,
                'installedDsh': installed, 'compatibility': state, 'compatibilityMessage': text,
                'repository': self.g['repository_url'](pkg)}

    @staticmethod
    def digest(path, deadline=None):
        digest = hashlib.sha256()
        with open(path, 'rb') as stream:
            for chunk in iter(lambda: stream.read(65536), b''):
                Lifecycle._check_recovery_deadline(deadline)
                digest.update(chunk)
        return digest.hexdigest()

    def preview_path(self, key):
        if not re.fullmatch('[a-f0-9]{32}', key):
            raise ValueError('无效安装预览，请重新解析链接')
        return self.path('plugin-previews/' + key)

    def prune_previews(self):
        root = self.path('plugin-previews')
        os.makedirs(root, exist_ok=True)
        for key in os.listdir(root):
            if not re.fullmatch('[a-f0-9]{32}', key):
                continue
            path = self.preview_path(key)
            if os.path.isdir(path) and not os.path.islink(path) and time.time() - os.path.getmtime(path) > 7200:
                shutil.rmtree(path)

    def inspect_npm(self, spec, path, key, request, receive):
        """锁定 npm 的实际版本，再把 tarball 交给统一归档预览流程。"""
        spec = self.g['validated_npm_spec'](spec)
        if not shutil.which('npm'):
            raise ValueError('npm 尚未就绪，请关闭终端后重新打开')
        registry = self.g['validate_registry'](request.get('registry', ''))
        res = subprocess.run(['npm', 'view', spec, '--json'] + self.g['registry_args'](registry),
                             stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=30)
        if res.returncode != 0:
            err = (res.stderr or res.stdout).strip()
            raise ValueError('npm 插件查询失败：' + (err[-600:] if err else '包不存在或网络错误'))
        try:
            pkg = json.loads(res.stdout)
            if isinstance(pkg, list) and pkg:
                pkg = pkg[-1]
        except Exception:
            raise ValueError('npm 返回数据无法解析')
        if not isinstance(pkg, dict) or not pkg.get('name') or not pkg.get('version'):
            raise ValueError('npm 插件信息无效：未返回明确版本')
        name = str(pkg['name'])
        version = str(pkg['version'])
        item = self.metadata_from_dict(pkg)
        if request.get('name') and item['name'] != request['name']:
            raise ValueError('下载包的名称与选中的插件不一致')
        if request.get('version') and item['version'] != request['version']:
            raise ValueError('下载包版本与网页说明不一致')
        # 预览和确认必须针对同一个不可变版本，不能让 latest 在两次操作间漂移。
        exact_spec = name + '@' + version
        self.g['cmd_npm'](exact_spec,
                           consume=lambda archive, source='': receive(archive, source=source, official_spec=exact_spec),
                           **({'registry': registry} if registry else {}))
        prepared = self.read(os.path.join(path, 'preview.json'), {})
        actual_items = prepared.get('items') or []
        if len(actual_items) != 1 or actual_items[0].get('name') != name \
                or str(actual_items[0].get('version', '')) != version:
            raise ValueError('npm 下载包的名称或版本与查询结果不一致')
        return prepared

    def annotate_existing_install(self, prepared):
        """若安装包中的插件已存在，智能对比版本并标记为更新/重新覆盖，绝不生硬终止。"""
        items = prepared.get('items') or []
        for item in items:
            name = item.get('name')
            if not name:
                continue
            cur_dir = self.g['resolve_plugin_dir'](name)
            if not cur_dir or not os.path.isdir(cur_dir):
                continue
            cur_pkg = self.read(os.path.join(cur_dir, 'package.json'), {})
            cur_ver = str(cur_pkg.get('version', '')).strip()
            if not cur_ver:
                continue
            new_ver = str(item.get('version', '')).strip()
            cmp = compare_versions(new_ver, cur_ver)
            if cmp is not None and cmp > 0:
                item['updateStatus'] = 'upgrade'
                item['installedVersion'] = cur_ver
                item['compatibilityMessage'] = (item.get('compatibilityMessage', '') +
                    f"\n【版本升级】当前已安装 v{cur_ver}，确认后将交由 DSH 官方 profile 安装器更新至 v{new_ver}。")
            elif cmp == 0:
                item['updateStatus'] = 'reinstall'
                item['installedVersion'] = cur_ver
                item['compatibilityMessage'] = (item.get('compatibilityMessage', '') +
                    f"\n【重新安装】当前已安装相同版本 v{cur_ver}，确认后将交由 DSH 官方 profile 安装器重新安装。")
            else:
                item['updateStatus'] = 'downgrade'
                item['installedVersion'] = cur_ver
                item['compatibilityMessage'] = (item.get('compatibilityMessage', '') +
                    f"\n【版本降级】⚠ 警告：当前已安装较新版本 v{cur_ver}，确认后交由 DSH 官方 profile 安装器处理降级至 v{new_ver}。")
            if not prepared.get('updateFor'):
                prepared['updateFor'] = name
                prepared['fromVersion'] = cur_ver

    def metadata_from_dict(self, pkg):
        author = pkg.get('author', '')
        if isinstance(author, dict):
            author = author.get('name', '')
        requirement = (pkg.get('peerDependencies') or {}).get('@deepseek-ai/dsh') or (pkg.get('engines') or {}).get('dsh') or ''
        if not isinstance(requirement, str):
            requirement = ''
        installed = self.dsh_version()
        accepted = accepts_version(installed, requirement) if installed and requirement else None
        state = 'compatible' if accepted is True else 'incompatible' if accepted is False else 'unknown'
        text = ('适用 dsh：' + requirement if requirement else '作者未声明 dsh 兼容范围')
        text += '；当前：' + (installed or '版本未知')
        if accepted is False:
            text += '。版本不匹配，安装前请确认作者说明'
        elif accepted is None:
            text += '。兼容性需要确认'
        return {'name': pkg['name'], 'version': str(pkg.get('version', '')), 'author': str(author)[:200] or '未注明',
                'description': str(pkg.get('description', ''))[:1500], 'requiredDsh': requirement,
                'installedDsh': installed, 'compatibility': state, 'compatibilityMessage': text,
                'repository': self.g['repository_url'](pkg)}

    def inspect(self, request, emit=True):
        if isinstance(request, str):
            request = json.loads(request)
        if not isinstance(request, dict):
            raise ValueError('安装请求格式错误')
        registry = self.g['validate_registry'](request.get('registry', ''))
        command = request.get('command', '')
        if not isinstance(command, str) or len(command) > 8192:
            raise ValueError('安装链接过长或格式错误')
        parts = shlex.split(command)
        if not parts or parts[0] not in ('download', 'github', 'release', 'npm', 'file'):
            raise ValueError('链接只支持下载和插件包解析')
        expected_hash = request.get('sha256', '')
        if expected_hash and not re.fullmatch('[a-fA-F0-9]{64}', expected_hash):
            raise ValueError('插件校验码格式错误')
        self.prune_previews()
        key = uuid.uuid4().hex
        path = self.preview_path(key); os.makedirs(path)
        prepared = None

        def receive(archive, subdir='', source='', official_spec=''):
            nonlocal prepared
            if not os.path.isfile(archive) or os.path.getsize(archive) > self.g['MAX_DOWNLOAD']:
                raise ValueError('插件包不存在或超过 256 MiB')
            digest = self.digest(archive)
            if expected_hash and digest.lower() != expected_hash.lower():
                raise ValueError('插件 SHA-256 与网站提供的校验码不一致')
            destination = os.path.join(path, 'archive')
            shutil.copyfile(archive, destination)
            staging = os.path.join(path, 'contents')
            self.g['extract_archive'](destination, staging)
            roots = self.g['find_plugin_roots'](staging, subdir)
            items = [self.metadata(root) for root in roots]
            names = [item['name'] for item in items]
            if len(set(names)) != len(names):
                raise ValueError('归档中包含同名插件')
            if request.get('name') and (len(items) != 1 or items[0]['name'] != request['name']):
                raise ValueError('下载包的名称与选中的插件不一致')
            if request.get('version') and (len(items) != 1 or items[0]['version'] != request['version']):
                raise ValueError('下载包版本与网页说明不一致')
            prepared = {'previewId': key, 'source': source, 'command': command, 'registry': registry,
                        'sha256': digest, 'officialSpec': str(official_spec or request.get('officialSpec', '') or ''),
                        'items': items, 'createdAt': int(time.time()), 'subdir': subdir,
                        'updateFor': request.get('updateFor', ''), 'fromVersion': request.get('fromVersion', '')}
            self.annotate_existing_install(prepared)
            self.write(os.path.join(path, 'preview.json'), prepared)
            shutil.rmtree(staging)
            return 0
        try:
            if parts[0] == 'download' and len(parts) == 2:
                self.g['cmd_download'](parts[1], consume=receive)
            elif parts[0] == 'github' and len(parts) in (3, 4):
                self.g['cmd_github'](*parts[1:], consume=receive)
            elif parts[0] == 'release' and len(parts) == 4:
                self.g['cmd_release'](*parts[1:], consume=receive)
            elif parts[0] == 'npm' and len(parts) == 2:
                spec = parts[1].removeprefix("npm:")
                prepared = self.inspect_npm(spec, path, key, request, receive)
            elif parts[0] == 'file' and len(parts) == 2:
                receive(self.local(parts[1]))
            else:
                raise ValueError('不支持的安装参数')
            if prepared is None:
                raise ValueError('未获得可安装的插件包')
        except Exception:
            shutil.rmtree(path); raise
        if emit:
            self.g['result']('ok', '插件包已解析，请核对作者、版本和兼容信息后确认安装', preview=prepared)
            return 0
        return prepared

    def show_preview(self, key):
        path = self.preview_path(key)
        preview = self.read(os.path.join(path, 'preview.json'), {})
        if not preview or time.time() - preview.get('createdAt', 0) > 3600:
            raise ValueError('安装预览已过期，请重新检查更新')
        self.g['validate_registry'](preview.get('registry', ''))
        self.g['result']('ok', '请确认插件版本与兼容范围', preview=preview)
        return 0

    def discard_preview(self, key):
        path = self.preview_path(key)
        if os.path.isdir(path):
            shutil.rmtree(path)
        self.g['result']('ok', '已取消安装并清理临时包')
        return 0

    def install_preview(self, key):
        path = self.preview_path(key)
        preview = self.read(os.path.join(path, 'preview.json'), {})
        if not preview or time.time() - preview.get('createdAt', 0) > 3600:
            raise ValueError('安装预览已过期，请重新解析链接')

        if preview.get('type') == 'npm':
            shutil.rmtree(path, ignore_errors=True)
            raise ValueError('旧版 npm 预览已失效，请重新解析链接')

        try:
            registry = self.g['validate_registry'](preview.get('registry', ''))
            archive = os.path.join(path, 'archive')
            if not os.path.isfile(archive) or self.digest(archive) != preview.get('sha256'):
                raise ValueError('暂存包已变化，请重新解析链接')
            if preview.get('updateFor'):
                directory = self.g['resolve_plugin_dir'](preview['updateFor'])
                current = self.read(os.path.join(directory, 'package.json'), {}) if directory else {}
                if current.get('version') != preview.get('fromVersion'):
                    raise ValueError('插件已被其他操作更新，请重新检查版本')
            items = preview.get('items') or []
            official_spec = str(preview.get('officialSpec', '') or '').strip()
            # 回退前尚未过期的 GitHub 预览也复用已校验归档，避免确认后重新获取 Git 源。
            if official_spec and not official_spec.startswith('git+'):
                if len(items) != 1 or not items[0].get('name'):
                    raise ValueError('官方安装器一次只支持一个插件包')
                name = str(items[0]['name'])
                installed = self.install_package(official_spec, name, str(items[0].get('version', '')),
                                                 source=preview.get('source', ''), registry=registry)
                extra = {key: installed[key] for key in ('warnings', 'retiredPath') if key in installed}
                message = self.installation_message('已通过 DSH 官方 profile 安装器安装 ' + name + '；重启 Web 后生效。', installed)
                self.g['result']('ok', message,
                                 installed=[name], official=True, application='restart-required',
                                 restartReason='no-hmr', packageResult=installed, **extra)
                return 0
            outcome = self.g['cmd_official_archive'](
                archive, preview.get('subdir', ''), items, preview.get('sha256', ''),
                source=preview.get('source', ''), registry=registry)
            extra = {key: outcome[key] for key in ('warnings', 'retiredPath') if key in outcome}
            self.g['result'](outcome['status'], outcome['message'],
                             installed=outcome['installed'], official=True,
                             application=outcome['application'], restartReason=outcome['restartReason'],
                             packageResults=outcome['packageResults'], **extra)
            return 0 if outcome['status'] == 'ok' else 1
        finally:
            shutil.rmtree(path, ignore_errors=True)

    def source_command(self, name):
        sources = self.read(self.local(self.g['SOURCES']), {})
        directory = self.g['resolve_plugin_dir'](name)
        pkg = self.read(os.path.join(directory, 'package.json'), {}) if directory else {}
        repo_url = self.g['repository_url'](pkg)
        source = sources.get(name, '')
        if not source or (name in self.builtin.builtin_names() and (source.startswith('npm:') or not source) and repo_url):
            source = repo_url or source
        if source.startswith('npm:'):
            match = re.fullmatch(r'((?:@[a-z0-9][a-z0-9._-]*/)?[a-z0-9][a-z0-9._-]*)(?:@[^/]+)?', source[4:])
            if not match:
                raise ValueError('npm 来源无法识别，请重新导入')
            return 'npm ' + shlex.quote(match[1] + '@latest')
        uri = urllib.parse.urlsplit(source)
        if uri.hostname in ('registry.npmjs.org', 'registry.npmmirror.com') and '/-/' in uri.path:
            package = urllib.parse.unquote(uri.path.split('/-/')[0]).strip('/')
            if self.builtin.valid_name(package):
                return 'npm ' + shlex.quote(package + '@latest')
        pieces = uri.path.strip('/').split('/')
        if uri.hostname in ('github.com', 'www.github.com') and len(pieces) >= 2:
            owner, repository = pieces[:2]
            if len(pieces) > 2 and pieces[2] == 'releases':
                return 'release ' + shlex.join([owner, repository, 'latest'])
            if len(pieces) > 3 and pieces[2] == 'tree':
                return 'github ' + shlex.join([owner, repository, '/'.join(pieces[3:])])
            if len(pieces) > 2 and pieces[2] == 'archive':
                return 'download ' + shlex.quote(source)
            return 'github ' + shlex.join([owner, repository])
        if uri.scheme == 'https' and uri.hostname:
            return 'download ' + shlex.quote(source)
        raise ValueError('此插件没有可检查的来源，请从作者页面取得新包后导入')

    def check_updates(self, name='', options=None):
        # 兼容 check-updates [name]；新客户端可追加 {"registry":"..."} JSON。
        if isinstance(options, str):
            options = json.loads(options)
        if options is not None and not isinstance(options, dict):
            raise ValueError('检查更新参数必须是 JSON 对象')
        registry = self.g['validate_registry']((options or {}).get('registry', ''))
        doc = self.builtin.read_manifest() or {}
        candidates = [name] if name else list(doc.get('dependencies', {}))
        states = self.read(self.path('plugin-updates.json'), {})
        checked = []
        for item in candidates:
            if self.builtin.is_official_bundle(item):
                continue
            if not self.builtin.valid_name(item):
                continue
            directory = self.g['resolve_plugin_dir'](item)
            pkg = self.read(os.path.join(directory, 'package.json'), {}) if directory else {}
            if not (pkg.get('dsh') or {}).get('bundle'):
                continue
            status = {'name': item, 'installedVersion': str(pkg.get('version', '')), 'registry': registry,
                      'checkedAt': int(time.time()), 'available': False}
            try:
                preview = self.inspect({'command': self.source_command(item), 'name': item, 'registry': registry,
                                       'updateFor': item, 'fromVersion': pkg.get('version', '')}, False)
                latest = preview['items'][0]
                comparison = compare_versions(latest['version'], status['installedVersion'])
                status.update(latestVersion=latest['version'], previewId=preview['previewId'],
                              available=comparison is not None and comparison > 0,
                              compatibility=latest['compatibilityMessage'], source=preview['source'])
                status['message'] = '有新版本' if status['available'] else '来源未提供更高版本' if comparison is not None else '版本格式不同，请手动核对'
            except Exception as error:
                status['message'] = str(error)
            states[item] = status; checked.append(status)
        with self.builtin.operation_lock():
            latest_states = self.read(self.path('plugin-updates.json'), {})
            latest_states.update({item['name']: item for item in checked})
            self.write(self.path('plugin-updates.json'), latest_states)
        updates = sum(1 for item in checked if item['available'])
        self.g['result']('ok', '已检查 %d 个插件，%d 个可更新；详情见插件卡片' % (len(checked), updates), updates=checked)
        return 0

    def update(self, name):
        """命令行或一键更新：自动解析插件来源最新版本并执行就地无缝升级。"""
        if not self.builtin.valid_name(name):
            raise ValueError("无效的插件名称")
        directory = self.g['resolve_plugin_dir'](name)
        if not directory or not os.path.isdir(directory):
            raise ValueError(f"插件 {name} 尚未安装，请先使用 install 命令安装")
        pkg = self.read(os.path.join(directory, 'package.json'), {})
        cur_ver = str(pkg.get('version', '')).strip()
        cmd = self.source_command(name)
        preview = self.inspect({'command': cmd, 'name': name,
                               'updateFor': name, 'fromVersion': cur_ver}, emit=False)
        latest = (preview.get('items') or [{}])[0]
        latest_ver = str(latest.get('version', '')).strip()
        cmp = compare_versions(latest_ver, cur_ver)
        if cmp is not None and cmp <= 0:
            self.g['result']('ok', f"{name} 已是最新版本 (v{cur_ver})，无需更新。")
            return 0
        return self.install_preview(preview['previewId'])

    def rollback(self, name, expected=''):
        if not self.builtin.valid_name(name) or self.builtin.is_official_bundle(name):
            raise ValueError('官方核心或无效插件名不能回退')
        with self.builtin.operation_lock():
            self._check_pending_transactions()
            previous = self.history_info(name)
            if not previous:
                raise ValueError('没有可回退的上一版')
            if expected and str(previous.get('version', '')) != str(expected):
                raise ValueError('上一版已发生变化，请刷新后重新确认')
            previous = dict(previous)
            if previous.get('schema') != 2:
                # 兼容旧版 history/package，但恢复仍交给官方安装器，不能重入旧注册器。
                directory = os.path.join(self.history_path(name), 'package')
                pkg = self.g['plugin_package'](directory)
                if pkg.get('name') != name or str(pkg.get('version', '')) != str(previous.get('version', '')):
                    raise ValueError('旧版历史的包名或版本不匹配，已停止回退')
                archive = self.g['store_plugin_archive'](directory)
                doc = self.builtin.read_manifest() or {}
                marker = self.builtin.marker_path(name)
                marked = os.path.lexists(marker)
                content = ''
                if marked:
                    if os.path.islink(marker) or not os.path.isfile(marker):
                        raise ValueError('插件禁用标记类型异常：' + marker)
                    with open(marker, 'rb') as stream:
                        content = base64.b64encode(stream.read()).decode('ascii')
                previous.update(schema=2, archive=archive, sha256=self.digest(archive),
                                sourcePresent='source' in previous,
                                enabled=name in doc.get('dsh', {}).get('profile', {}).get('bundles', []),
                                disabledMarker=marked, disabledMarkerContent=content)
            archive = self._snapshot_archive(previous)
            installed = self._install_package_locked('file:' + archive, name, str(previous.get('version', '')),
                                                     source=previous.get('source', ''), restore_state=previous)
        extra = {key: installed[key] for key in ('warnings', 'retiredPath') if key in installed}
        message = self.installation_message('已回退 ' + name + ' 至 ' + str(previous.get('version', ''))
                                            + '；来源和备份启用状态已恢复，重启 Web 生效', installed)
        self.g['result']('ok', message,
                         installed=[name], official=True, application='restart-required',
                         restartReason='no-hmr', packageResult=installed, **extra)
        return 0

    def safe_mode(self, action):
        path = self.path('plugin-safe-mode.json')
        with self.builtin.operation_lock():
            if action != 'status':
                self._check_pending_transactions()
            state = self.read(path, {'active': False, 'names': []})
            doc = self.builtin.read_manifest() or {}
            if action == 'on':
                names = [n for n in doc.get('dsh', {}).get('profile', {}).get('bundles', [])
                         if self.builtin.valid_name(n) and not self.builtin.is_official_bundle(n) and n not in self.builtin.builtin_names()]
                remembered = list(dict.fromkeys(state.get('names', []) + names))
                self.write(path, {'active': True, 'names': remembered})
                for name in names:
                    if self.builtin.disable_plugin(name):
                        raise ValueError('无法停用第三方插件：' + name + '；其他插件保持已停用，可重试安全启动')
                    marker = self.builtin.marker_path(name)
                    os.makedirs(os.path.dirname(marker), exist_ok=True)
                    with open(marker, 'w', encoding='utf-8') as out:
                        out.write('DSHA_SAFE_MODE\n')
                self.g['result']('ok', '安全模式已启用，第三方插件暂时停用，数据保留；可重启 Web', safeMode=True, count=len(remembered))
                return 0
            if action == 'off':
                restored = []
                remaining = []
                for name in state.get('names', []):
                    if not self.builtin.valid_name(name):
                        continue
                    marker = self.builtin.marker_path(name)
                    if not os.path.isfile(marker):
                        continue
                    with open(marker, encoding='utf-8') as stream:
                        held = stream.read(128) == 'DSHA_SAFE_MODE\n'
                    # 用户在安全模式期间手动禁用的插件不被批量恢复覆盖。
                    if held and self.g['resolve_plugin_dir'](name):
                        if self.builtin.enable_plugin(name): remaining.append(name)
                        else: restored.append(name)
                self.write(path, {'active': bool(remaining), 'names': remaining})
                self.g['result']('partial' if remaining else 'ok', '已恢复 %d 个插件的启用状态；重启 Web 生效%s' %
                                 (len(restored), ('；仍需修复：' + '、'.join(remaining)) if remaining else ''), safeMode=bool(remaining))
                return 1 if remaining else 0
            if action == 'status':
                self.g['result']('ok', '安全模式已启用' if state.get('active') else '正常启动模式', safeMode=bool(state.get('active')))
                return 0
            raise ValueError('安全模式只支持 on / off / status')
