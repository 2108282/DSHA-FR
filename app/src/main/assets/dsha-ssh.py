#!/usr/bin/env python3
"""Small, dependency-free SSH trust/config helper for DSHA.

This helper is shipped in the APK and overwritten before every invocation.  It
never accepts a host key as trusted without the Java/UI confirmation path.
"""
import argparse
import base64
import hashlib
import hmac
import json
import os
import re
import subprocess
import sys
import tempfile
import fcntl
import shlex
import contextlib
import glob
from pathlib import Path

KNOWN_HOSTS = "/root/.ssh/known_hosts"
CONFIG = "/root/.ssh/config"
SYSTEM_CONFIG = "/etc/ssh/ssh_config"
PASSWORDS = "/root/.ssh/passwords.json"
ASKPASS = "/root/.ssh/askpass.sh"
LINUX_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
_HOST_RE = re.compile(r"^[A-Za-z0-9_.:\[\]-]+$")
_USER_RE = re.compile(r"^[A-Za-z0-9_.-]+$")
_ALIAS_BAD = re.compile(r"[\s*?!,\\/\"'`;$|&<>\[\]{}()]")


def linux_env(extra=None):
    # su -> chroot does not run a login shell: Android's PATH/HOME otherwise
    # survive into Python and even ssh -G fails before any connection is made.
    env = dict(os.environ)
    if extra:
        env.update(extra)
    env.update(PATH=LINUX_PATH, HOME="/root", USER="root", LOGNAME="root")
    return env


def run_local(args, **kwargs):
    kwargs["env"] = linux_env(kwargs.get("env"))
    return subprocess.run(args, **kwargs)


def result(state="error", old=None, new=None, message="", snapshot=""):
    return {"state": state, "oldFingerprints": old or [],
            "newFingerprints": new or [], "message": message,
            "snapshot": snapshot}


def fail(message):
    print(json.dumps(result(message=message), ensure_ascii=False))
    return 2


def validate(host, port):
    if not isinstance(host, str) or not host or host.startswith("-"):
        return "目标地址无效"
    if any(c.isspace() or c in "'\"`;$|&<>\n\r\\" for c in host):
        return "目标地址含有非法字符"
    if not _HOST_RE.match(host):
        return "目标地址含有非法字符"
    if not isinstance(port, int) or port < 1 or port > 65535:
        return "端口无效"
    return ""


def target(host, port):
    return "[%s]:%d" % (host, port) if port != 22 else host


def sha256_bytes(data):
    return "SHA256:" + base64.b64encode(hashlib.sha256(data).digest()).decode("ascii").rstrip("=")


def key_info(parts):
    if len(parts) < 3:
        return None
    # known_hosts may have a marker as the first field.
    pos = 1 if parts[0].startswith("@") else 0
    if len(parts) <= pos + 2 or parts[pos + 1] not in (
            "ssh-rsa", "ssh-dss", "ssh-ed25519", "ecdsa-sha2-nistp256",
            "ecdsa-sha2-nistp384", "ecdsa-sha2-nistp521", "sk-ssh-ed25519@openssh.com",
            "sk-ecdsa-sha2-nistp256@openssh.com"):
        # Accept future key types while still requiring a base64 key blob.
        if len(parts) <= pos + 2:
            return None
    try:
        blob = base64.b64decode(parts[pos + 2].encode("ascii"), validate=True)
    except Exception:
        return None
    return parts[pos + 1] + " " + sha256_bytes(blob)


def read_known(path):
    try:
        data = Path(path).read_bytes() if Path(path).exists() else b""
    except Exception as exc:
        raise RuntimeError("读取 known_hosts 失败：" + str(exc))
    return data


def snapshot(data):
    return hashlib.sha256(data).hexdigest()


def exact_host_tokens(host, port):
    # A bare host record is the identity for port 22 only.  Never let a
    # non-default port accidentally reuse or delete the default-port record.
    if port == 22:
        return {host, "[" + host + "]", "[" + host + "]:22"}
    return {"[" + host + "]:%d" % port}


def parse_matching(data, host, port):
    matches = []
    wanted = exact_host_tokens(host, port)
    for line in data.decode("utf-8", "replace").splitlines():
        raw = line.strip()
        if not raw or raw.startswith("#"):
            continue
        parts = raw.split()
        if not parts:
            continue
        names = parts[1] if parts[0].startswith("@") and len(parts) > 1 else parts[0]
        if any(host_token_matches(name, wanted) for name in names.split(",")):
            info = key_info(parts)
            if info:
                matches.append(info)
    return sorted(set(matches))


def host_token_matches(token, wanted):
    if token in wanted:
        return True
    if token.startswith("|1|"):
        try:
            _, version, salt, digest = token.split("|")
            salt_bytes = base64.b64decode(salt, validate=True)
            expected = base64.b64decode(digest, validate=True)
            return any(hmac.compare_digest(hmac.new(salt_bytes, value.encode("utf-8"), hashlib.sha1).digest(), expected) for value in wanted)
        except (ValueError, TypeError):
            return False
    return False


def _ssh_config(host, port, alias=None, user=None):
    """Resolve the same OpenSSH config used by real connections.

    A ProxyJump/ProxyCommand path is deliberately rejected here: a direct
    ssh-keyscan would be the wrong machine behind that path and could make the
    user approve a key for the wrong endpoint.  The Java layer reports this as
    an explicit trust probe error instead of silently falling back.
    """
    destination = alias if alias else ((user or "root") + "@" + host)
    try:
        proc = run_local(["ssh", "-G", "-p", str(port), "-l", user or "root", "-o", "HostName=" + host, destination], text=True,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                              timeout=8, check=False)
    except Exception as exc:
        raise RuntimeError("无法解析 OpenSSH 配置：" + str(exc))
    if proc.returncode != 0:
        raise RuntimeError("OpenSSH 配置拒绝目标主机")
    values = {}
    for line in proc.stdout.splitlines():
        parts = line.split(None, 1)
        if len(parts) == 2:
            values[parts[0].lower()] = parts[1].strip()
    if values.get("proxyjump", "none") not in ("", "none") or values.get("proxycommand", "none") not in ("", "none"):
        raise RuntimeError("检测到 ProxyJump/ProxyCommand；为避免绕过跳板获取错误指纹，当前无法安全探测")
    resolved_host = values.get("hostname", host)
    try:
        resolved_port = int(values.get("port", str(port)))
    except ValueError:
        resolved_port = port
    key_alias = values.get("hostkeyalias", "")
    lookup_host = key_alias or resolved_host
    return resolved_host, resolved_port, lookup_host


def config_snapshot(host, port, alias, user):
    proc = run_local(["ssh", "-G", "-p", str(port), "-l", user or "root",
                           "-o", "HostName=" + host, alias], text=True,
                          stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                          timeout=8, check=False)
    if proc.returncode:
        raise RuntimeError("OpenSSH 配置解析失败")
    return snapshot(proc.stdout.encode("utf-8"))


def scan(host, port, alias=None, user=None):
    err = validate(host, port)
    if err:
        raise RuntimeError(err)
    try:
        resolved_host, resolved_port, lookup_host = _ssh_config(host, port, alias, user)
        # Default keyscan opens five unauthenticated connections per call.
        # Recent OpenSSH servers penalize that traffic per source address.
        # Probe one algorithm at a time, preferring an already saved key type,
        # and stop as soon as one usable key is obtained.
        saved = parse_matching(read_known(KNOWN_HOSTS), lookup_host, resolved_port)
        algorithms = [("ed25519", "ssh-ed25519"), ("ecdsa", "ecdsa-sha2-"),
                      ("rsa", "ssh-rsa")]
        algorithms.sort(key=lambda item: not any(key.startswith(item[1]) for key in saved))
        for algorithm, _ in algorithms:
            proc = run_local(["ssh-keyscan", "-T", "8", "-t", algorithm,
                              "-p", str(resolved_port), resolved_host],
                             text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                             timeout=12, check=False)
            if any(key_info(line.split()) for line in proc.stdout.splitlines()
                   if line.strip() and not line.lstrip().startswith("#")):
                break
            # A transport failure will affect every algorithm. Do not hammer
            # a server that is already rejecting or timing out connections.
            detail = proc.stderr.lower()
            if any(text in detail for text in ("connection closed", "connection reset", "connection refused",
                                                "timed out", "no route", "resolve hostname")):
                break
    except FileNotFoundError:
        raise RuntimeError("系统缺少 ssh-keyscan")
    except Exception as exc:
        raise RuntimeError("扫描远端主机密钥失败：" + str(exc))
    lines = []
    infos = []
    for line in proc.stdout.splitlines():
        raw = line.strip()
        if not raw or raw.startswith("#"):
            continue
        parts = raw.split()
        info = key_info(parts)
        if info and info not in infos:
            infos.append(info)
            # HostKeyAlias changes the identity stored in known_hosts.  Keep
            # the key material from keyscan but write the configured alias.
            fields = raw.split()
            if lookup_host != resolved_host and len(fields) >= 3:
                raw = target(lookup_host, resolved_port) + " " + " ".join(fields[1:])
            lines.append(raw)
    if not infos:
        detail = proc.stderr.lower()
        if "connection closed" in detail or "connection reset" in detail:
            raise RuntimeError("未取得远端主机密钥：远端在认证前关闭连接，可能正在限制探测请求，请稍后重试；这不代表密码错误或指纹已变化")
        if "connection refused" in detail:
            raise RuntimeError("未取得远端主机密钥：连接被拒绝，请检查 SSH 服务与端口")
        raise RuntimeError("未取得远端主机密钥，请检查网络、地址、端口与远端 SSH 服务")
    return sorted(infos), lines


def inspect(host, port, alias=None, user=None):
    data = read_known(KNOWN_HOSTS)
    config_token = config_snapshot(host, port, alias, user) if alias else ""
    resolved_host, resolved_port, lookup_host = _ssh_config(host, port, alias, user) if alias else (host, port, host)
    old = parse_matching(data, lookup_host, resolved_port)
    new, _ = scan(host, port, alias, user) if alias else scan(host, port)
    if alias and config_snapshot(host, port, alias, user) != config_token:
        raise RuntimeError("OpenSSH 配置在探测期间发生变化，请重新检查指纹")
    # A server can advertise more than one host-key algorithm.  A previously
    # saved key is trusted when the current candidate set is contained in the
    # saved set; requiring equality would produce false "changed" prompts.
    state = "known" if old and set(new).issubset(set(old)) else ("unknown" if not old else "changed")
    msg = {"known": "主机指纹已在标准 known_hosts 中",
           "unknown": "首次连接：请核实远端主机指纹",
           "changed": "主机密钥已变化：请明确确认是否更新"}[state]
    out = result(state, old, new, msg, snapshot(data))
    if alias:
        out["configSnapshot"] = config_token
    return out


def atomic_write(path, data):
    parent = os.path.dirname(path) or "."
    os.makedirs(parent, mode=0o700, exist_ok=True)
    fd, tmp = tempfile.mkstemp(prefix=".dsha-ssh-", dir=parent)
    try:
        os.fchmod(fd, 0o600)
        with os.fdopen(fd, "wb") as out:
            out.write(data)
            out.flush()
            os.fsync(out.fileno())
        os.replace(tmp, path)
        try:
            os.chmod(path, 0o600)
        except OSError:
            pass
    finally:
        try:
            os.unlink(tmp)
        except FileNotFoundError:
            pass


def remove_target_lines(data, host, port):
    wanted = exact_host_tokens(host, port)
    kept = []
    for line in data.decode("utf-8", "replace").splitlines(True):
        raw = line.strip()
        if not raw or raw.startswith("#"):
            kept.append(line)
            continue
        parts = raw.split()
        names = parts[1] if parts and parts[0].startswith("@") and len(parts) > 1 else (parts[0] if parts else "")
        remaining = [name for name in names.split(",") if not host_token_matches(name, wanted)]
        if not remaining:
            continue
        if len(remaining) != len(names.split(",")):
            # Preserve a shared host-list line and its key/options while
            # removing only the confirmed target identity.
            pos = 1 if parts[0].startswith("@") else 0
            parts[pos] = ",".join(remaining)
            newline = " ".join(parts)
            if line.endswith("\n"):
                newline += "\n"
            kept.append(newline)
        else:
            kept.append(line)
    return "".join(kept).encode("utf-8")


def confirm(payload):
    host = payload.get("host", "")
    port = payload.get("port", 22)
    expected_snapshot = payload.get("snapshot", "")
    expected_new = sorted(set(payload.get("newFingerprints", [])))
    if not expected_snapshot or not expected_new:
        raise RuntimeError("缺少待确认的原始候选或快照")
    alias = payload.get("alias") or None
    user = payload.get("user") or None
    resolved_host, resolved_port, lookup_host = _ssh_config(host, port, alias, user) if alias else (host, port, host)
    expected_config = payload.get("configSnapshot", "")
    if alias and (not expected_config or config_snapshot(host, port, alias, user) != expected_config):
        raise RuntimeError("OpenSSH 配置已变化，请重新检查指纹")
    lock_path = KNOWN_HOSTS + ".lock"
    os.makedirs(os.path.dirname(lock_path) or ".", mode=0o700, exist_ok=True)
    with open(lock_path, "a+b") as lock:
        fcntl.flock(lock.fileno(), fcntl.LOCK_EX)
        current = read_known(KNOWN_HOSTS)
        if snapshot(current) != expected_snapshot:
            raise RuntimeError("known_hosts 已发生变化，请重新检查主机指纹")
        candidate, lines = scan(host, port, alias, user) if alias else scan(host, port)
        if sorted(set(candidate)) != expected_new:
            raise RuntimeError("远端主机密钥已变化，请重新检查主机指纹")
        # The scan may take seconds.  Re-read under the lock so a writer that
        # does not share this process cannot be overwritten by stale content.
        after_scan = read_known(KNOWN_HOSTS)
        if snapshot(after_scan) != expected_snapshot:
            raise RuntimeError("known_hosts 在探测期间发生变化，请重新检查主机指纹")
        if alias and config_snapshot(host, port, alias, user) != expected_config:
            raise RuntimeError("OpenSSH 配置在探测期间发生变化，请重新检查指纹")
        current = after_scan
        updated = remove_target_lines(current, lookup_host, resolved_port)
        # Hashed OpenSSH entries are matched by their HMAC, so the same
        # filtering preserves unrelated names even in mixed/shared files.
        text = updated.decode("utf-8", "replace")
        if text and not text.endswith("\n"):
            text += "\n"
        for line in lines:
            text += line + "\n"
        atomic_write(KNOWN_HOSTS, text.encode("utf-8"))
        fcntl.flock(lock.fileno(), fcntl.LOCK_UN)
    return {"ok": True, "message": "主机指纹已原子写入标准 known_hosts"}


def valid_alias(name):
    return (isinstance(name, str) and bool(name) and not name.startswith("-")
            and not _ALIAS_BAD.search(name) and not any(ord(c) < 32 or ord(c) == 127 for c in name))


def config_fields(line):
    try:
        # OpenSSH accepts either whitespace or '=' between key and value.
        normalized = re.sub(r"^(\s*[A-Za-z]+)\s*=\s*", r"\1 ", line, count=1)
        return shlex.split(normalized, comments=True)
    except ValueError:
        return []


def config_update(payload):
    name = payload.get("name", "")
    host = payload.get("host", "")
    user = payload.get("user", "root") or "root"
    port = payload.get("port", 22)
    identity = payload.get("identityFile", "") or ""
    if not valid_alias(name):
        raise RuntimeError("主机别名无效")
    err = validate(host, port)
    if err:
        raise RuntimeError(err)
    if not _USER_RE.match(user) or user.startswith("-"):
        raise RuntimeError("用户名无效")
    if identity and any(c in identity for c in "\n\r'\"`;$|&<>\\"):
        raise RuntimeError("私钥路径含有非法字符")
    try:
        old = Path(CONFIG).read_text(encoding="utf-8") if Path(CONFIG).exists() else ""
    except Exception as exc:
        raise RuntimeError("读取 SSH 配置失败：" + str(exc))
    lines = old.splitlines(True)
    start = None
    end = len(lines)
    for i, line in enumerate(lines):
        fields = config_fields(line)
        if fields and fields[0].lower() == "host" and fields[1:] == [name]:
            start = i
            for j in range(i + 1, len(lines)):
                next_fields = config_fields(lines[j])
                if next_fields and next_fields[0].lower() in ("host", "match"):
                    end = j
                    break
            break
    body = ["    HostName " + host + "\n", "    User " + user + "\n", "    Port " + str(port) + "\n"]
    if identity:
        body.append('    IdentityFile "' + identity + '"\n')
    managed = {"hostname", "user", "port", "identityfile"}
    if start is None:
        if old and not old.endswith("\n"):
            old += "\n"
        new_text = old + "\nHost " + name + "\n" + "".join(body) + "\n"
    else:
        original = lines[start + 1:end]
        retained = []
        for line in original:
            fields = config_fields(line)
            key = fields[0].lower() if fields else ""
            if key in managed:
                continue
            retained.append(line)
        new_text = "".join(lines[:start + 1] + body + retained + lines[end:])
    atomic_write(CONFIG, new_text.encode("utf-8"))
    return {"ok": True, "message": "SSH 主机配置已保留式更新"}


def config_delete(payload):
    name = payload.get("name", "")
    if not valid_alias(name):
        raise RuntimeError("主机别名无效")
    old = Path(CONFIG).read_text(encoding="utf-8") if Path(CONFIG).exists() else ""
    lines = old.splitlines(True)
    out = []
    deleting = False
    for line in lines:
        fields = config_fields(line)
        if fields and fields[0].lower() in ("host", "match"):
            deleting = fields[0].lower() == "host" and fields[1:] == [name]
        if not deleting:
            out.append(line)
    atomic_write(CONFIG, "".join(out).encode("utf-8"))
    return {"ok": True, "message": "SSH 主机配置已删除"}


def passwords_get():
    if not Path(PASSWORDS).exists():
        return {}
    # Do not silently overwrite a damaged password store with an empty map.
    data = json.loads(Path(PASSWORDS).read_text(encoding="utf-8"))
    if not isinstance(data, dict):
        raise RuntimeError("密码存储格式无效")
    return data


@contextlib.contextmanager
def config_lock():
    os.makedirs(os.path.dirname(CONFIG), mode=0o700, exist_ok=True)
    with open(CONFIG + ".lock", "a+b") as lock:
        os.fchmod(lock.fileno(), 0o600)
        fcntl.flock(lock.fileno(), fcntl.LOCK_EX)
        yield


def config_read():
    try:
        data = Path(CONFIG).read_bytes()
        token = snapshot(b"present\0" + data)
    except FileNotFoundError:
        data = b""
        token = snapshot(b"absent\0")
    # Strict decoding and byte-preserving writes prevent silently replacing
    # invalid UTF-8 or normalising CRLF/trailing whitespace in an existing file.
    return {"ok": True, "content": data.decode("utf-8"), "snapshot": token, "error": ""}


def config_validate(text):
    """Check a safe projection, never execute user commands or follow Include.

    OpenSSH -G *does* execute Match exec.  Reject it in this editor rather than
    weakening saved configuration or pretending -G alone is a sandbox. Include
    is not expanded: it may point to secrets, or introduce another Match exec.
    The original text (including Include) is saved verbatim after validation.
    """
    if not isinstance(text, str) or "\0" in text or len(text.encode("utf-8")) > 1024 * 1024:
        raise RuntimeError("配置内容无效或超过 1 MiB")
    projection = []
    includes = False
    for line in text.splitlines(True):
        # Only LF terminates OpenSSH config lines; reject other Unicode line
        # separators rather than let this projection parse a different file.
        if any(c in line for c in "\v\f\x1c\x1d\x1e\x85\u2028\u2029"):
            raise RuntimeError("配置包含不支持的换行字符")
        fields = config_fields(line)
        if not fields and line.strip() and not line.lstrip().startswith("#"):
            # Fail closed if our preflight lexer cannot understand a line;
            # passing it through could hide a Match exec from the guard.
            raise RuntimeError("配置包含无法安全校验的语法；原配置未修改")
        if fields and fields[0].lower() == "match":
            # Be deliberately conservative about '=' and punctuation. OpenSSH
            # and shlex differ in accepted token separators; no spelling of
            # exec may reach ssh -G, even if this OpenSSH version rejects it.
            if any(re.match(r"^!*exec\b", value, re.IGNORECASE) for value in fields[1:]):
                raise RuntimeError("为避免校验时执行本地命令，编辑器不接受 Match exec；原配置未修改")
        if fields and fields[0].lower() == "include":
            if len(fields) < 2:
                raise RuntimeError("Include 缺少路径；原配置未修改")
            includes = True
            projection.append("# Include is intentionally not expanded during editor validation\n")
        else:
            projection.append(line)
    fd, temporary = tempfile.mkstemp(prefix=".dsha-ssh-check-", dir=os.path.dirname(CONFIG))
    try:
        os.fchmod(fd, 0o600)
        with os.fdopen(fd, "wb") as out:
            out.write("".join(projection).encode("utf-8"))
        # -F excludes the live user/system config. Canonicalization is disabled
        # so this local syntax check does not resolve or connect to any host.
        proc = run_local(["ssh", "-G", "-F", temporary,
                          "-o", "CanonicalizeHostname=no", "--", "dsha-config-check.invalid"],
                         stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                         stderr=subprocess.PIPE, timeout=8, check=False)
        if proc.returncode:
            # stderr may contain configuration text, including user commands.
            raise RuntimeError("OpenSSH 配置语法检查失败；原配置未修改")
    finally:
        os.unlink(temporary)
    return includes


def config_write(payload):
    expected = payload.get("snapshot", "")
    if not isinstance(expected, str) or not expected or config_read()["snapshot"] != expected:
        return {"ok": False, "message": "SSH 配置已变化，请重新读取后再保存"}
    text = payload.get("content")
    includes = config_validate(text)
    # Also catch an external editor that does not take our advisory lock while
    # ssh -G runs; cooperative writers are serialized by config_dispatch.
    if config_read()["snapshot"] != expected:
        return {"ok": False, "message": "SSH 配置在校验期间已变化，请重新读取后再保存"}
    atomic_write(CONFIG, text.encode("utf-8"))
    return {"ok": True, "message": "SSH 配置已保存" + ("（Include 已保留，未展开验证）" if includes else "")}


def get_hosts():
    hosts = []
    current = None
    passwords = passwords_get()
    text = Path(CONFIG).read_text(encoding="utf-8") if Path(CONFIG).exists() else ""
    for line in text.splitlines():
        fields = config_fields(line)
        if not fields:
            continue
        keyword = fields[0].lower()
        if keyword in ("host", "match"):
            current = None
            if keyword == "host" and len(fields) == 2 and valid_alias(fields[1]):
                current = {"name": fields[1], "host": fields[1], "user": "root", "port": 22,
                           "identityFile": "", "password": passwords.get(fields[1], "")}
                hosts.append(current)
        elif current is not None and len(fields) >= 2:
            value = fields[1]
            if keyword == "hostname":
                current["host"] = value
            elif keyword == "user":
                current["user"] = value
            elif keyword == "identityfile":
                current["identityFile"] = value
            elif keyword == "port":
                try:
                    current["port"] = int(value)
                except ValueError:
                    pass
    return hosts


def config_dispatch(mode, payload):
    with config_lock():
        # Raw config editing must not read or rewrite passwords/private keys.
        if mode == "config-read":
            return config_read()
        if mode == "config-write":
            return config_write(payload)
        if mode == "config-get":
            return {"hosts": get_hosts()}
        if mode == "passwords-get":
            return {"passwords": passwords_get()}
        name = payload.get("name", "")
        passwords = passwords_get()
        if mode == "password-update":
            fields = ("name", "host", "port", "user", "identityFile", "password")
            saved = next((h for h in get_hosts() if h["name"] == name), None)
            if saved is None or any(saved.get(key, "") != payload.get(key, "") for key in fields):
                return {"ok": False, "message": "主机已删除或修改，未保存密码"}
            password = payload.get("newPassword", "")
            if password:
                passwords[name] = password
            else:
                passwords.pop(name, None)
            atomic_write(PASSWORDS, json.dumps(passwords, ensure_ascii=False).encode("utf-8"))
            return {"ok": True, "message": "密码已保存"}
        if mode == "config-delete":
            out = config_delete(payload)
            passwords.pop(name, None)
        else:
            out = config_update(payload)
            if "password" in payload:
                if payload["password"]:
                    passwords[name] = payload["password"]
                else:
                    passwords.pop(name, None)
        atomic_write(PASSWORDS, json.dumps(passwords, ensure_ascii=False).encode("utf-8"))
        return out


def key_import(payload):
    name = payload.get("name", "")
    filename = payload.get("fileName", "")
    if not valid_alias(name) or not re.fullmatch(r"id_[a-zA-Z0-9_-]+", filename):
        raise RuntimeError("托管私钥名称无效")
    data = base64.b64decode(payload.get("key", ""), validate=True)
    if not data or len(data) > 1024 * 1024:
        raise RuntimeError("私钥内容为空或过大")
    path = "/root/.ssh/keys/" + filename
    os.makedirs(os.path.dirname(path), mode=0o700, exist_ok=True)
    atomic_write(path, data)
    # Encrypted private keys remain usable by manual SSH.  An unencrypted key
    # gets its matching public key for the push action; no passphrase prompt.
    generated = run_local(["ssh-keygen", "-y", "-P", "", "-f", path],
                               stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                               stderr=subprocess.DEVNULL, timeout=8, check=False)
    if generated.returncode == 0:
        atomic_write(path + ".pub", generated.stdout)
    else:
        try:
            os.unlink(path + ".pub")
        except FileNotFoundError:
            pass
    return {"ok": True, "path": path}


def ssh_args(payload, password=False):
    host = payload.get("host", "")
    port = payload.get("port", 22)
    name = payload.get("name", "") or payload.get("alias", "")
    user = payload.get("user", "root") or "root"
    error = validate(host, port)
    if error or not valid_alias(name) or not _USER_RE.fullmatch(user) or user.startswith("-"):
        raise RuntimeError(error or "主机别名或用户名无效")
    args = ["ssh", "-T", "-o", "StrictHostKeyChecking=yes", "-o", "UserKnownHostsFile=" + KNOWN_HOSTS,
            "-o", "GlobalKnownHostsFile=/dev/null", "-o", "UpdateHostKeys=no",
            "-o", "KnownHostsCommand=none", "-o", "VerifyHostKeyDNS=no",
            "-o", "ControlMaster=no", "-o", "ControlPath=none", "-o", "ConnectTimeout=8",
            "-o", "ConnectionAttempts=1", "-o", "NumberOfPasswordPrompts=1",
            "-o", "BatchMode=" + ("no" if password else "yes"), "-p", str(port),
            "-l", user, "-o", "HostName=" + host]
    identity = payload.get("identityFile", "") or ""
    if identity:
        if not identity.startswith("/") or any(c in identity for c in "\r\n\x00"):
            raise RuntimeError("私钥路径无效")
        args.extend(["-i", identity])
    if not password:
        args.extend(["-o", "PreferredAuthentications=publickey", "-o", "PasswordAuthentication=no",
                     "-o", "KbdInteractiveAuthentication=no"])
    args.extend(["--", name])
    return args


def ssh_run(payload, command, password=None):
    args = ssh_args(payload, bool(password)) + [command]
    env = linux_env()
    # Ignore restored scripts: askpass is always a constant trusted template.
    atomic_write(ASKPASS, b'#!/bin/sh\nprintf "%s\\n" "$SSHPASS"\n')
    os.chmod(ASKPASS, 0o700)
    if password:
        env.update(SSH_ASKPASS=ASKPASS, SSH_ASKPASS_REQUIRE="force", DISPLAY=":0", SSHPASS=password)
    else:
        env.pop("SSHPASS", None)
        env.update(SSH_ASKPASS_REQUIRE="never")
    # Windows PowerShell/native tools can emit CP936/OEM bytes, including on
    # stderr after a successful write. Only ASCII protocol markers are parsed;
    # tolerate display encoding differences without masking the exit status.
    # Keep config/private-key decoding strict elsewhere.
    return run_local(args, text=True, encoding="utf-8", errors="replace",
                          stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                          stdin=subprocess.DEVNULL, env=env, timeout=30, check=False)


def saved_trust(payload):
    """Gate credentials locally; SSH verifies the live key before authentication.

    UI inspect/confirm owns fingerprint discovery. Repeating keyscan here adds
    unauthenticated connections and can penalize every alias on the endpoint.
    This gate never writes trust; strict SSH still rejects a changed/revoked key.
    """
    host, port = payload.get("host", ""), payload.get("port", 22)
    alias = payload.get("name") or payload.get("alias")
    error = validate(host, port)
    if error:
        raise RuntimeError(error)
    _, resolved_port, lookup_host = _ssh_config(host, port, alias, payload.get("user"))
    # Revocations and CA markers are not ordinary saved public-key trust.
    ordinary = b"\n".join(line for line in read_known(KNOWN_HOSTS).splitlines()
                            if not line.lstrip().startswith(b"@"))
    return bool(parse_matching(ordinary, lookup_host, resolved_port))


def file_revision(path):
    # No credential contents or password-derived hashes leave the helper.
    try:
        info = os.stat(os.path.expanduser(path))
        return [info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns, info.st_ctime_ns]
    except FileNotFoundError:
        return None


def snapshot_config_safe():
    """Do not execute Match exec while refreshing historical card results.

    ssh -G evaluates Match exec, including directives reached via Include.
    Inspect only the bounded configuration graph before invoking that parser;
    unsupported dynamic Include paths leave history unavailable, not trusted.
    """
    pending = [(CONFIG, "/root/.ssh"), (SYSTEM_CONFIG, "/etc/ssh")]
    visited = set()
    while pending:
        path, relative_root = pending.pop()
        real = os.path.realpath(path)
        if real in visited:
            continue
        visited.add(real)
        if len(visited) > 64:
            return False
        try:
            with open(path, "rb") as source:
                raw = source.read(1024 * 1024 + 1)
        except FileNotFoundError:
            continue
        if len(raw) > 1024 * 1024:
            return False
        for line in raw.decode("utf-8").splitlines():
            fields = config_fields(line)
            if not fields:
                if line.strip() and not line.lstrip().startswith("#"):
                    return False
                continue
            if fields[0].lower() == "match" and any(
                    re.match(r"^!*exec\b", value, re.IGNORECASE) for value in fields[1:]):
                return False
            if fields[0].lower() == "include":
                for pattern in fields[1:]:
                    if "%" in pattern or "$" in pattern:
                        return False
                    pattern = os.path.expanduser(pattern)
                    if not os.path.isabs(pattern):
                        pattern = os.path.join(relative_root, pattern)
                    # No recursive glob; stop expansion as soon as the graph
                    # exceeds its small bound, including unmatched file names.
                    for included in glob.iglob(pattern):
                        pending.append((included, relative_root))
                        if len(pending) + len(visited) > 64:
                            return False
    return True


def check_snapshot(payload):
    """Opaque, local-only invalidation token; never an authorization proof."""
    fields = ("name", "host", "port", "user", "identityFile", "password")
    saved = next((host for host in get_hosts() if host["name"] == payload.get("name")), None)
    if not saved or any(saved.get(field, "") != payload.get(field, "") for field in fields):
        return {"snapshot": ""}
    if not snapshot_config_safe():
        return {"snapshot": ""}
    proc = run_local(["ssh", "-G", "-p", str(saved["port"]), "-l", saved["user"],
                      "-o", "HostName=" + saved["host"], saved["name"]], text=True,
                     stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=8, check=False)
    if proc.returncode:
        return {"snapshot": ""}
    identities = []
    for line in proc.stdout.splitlines():
        parts = line.split(None, 1)
        if len(parts) == 2 and parts[0].lower() in ("identityfile", "certificatefile"):
            path = parts[1].replace("%d", "/root").replace("%u", "root").replace("%h", saved["host"]).replace("%r", saved["user"])
            path = path.replace("%n", saved["name"]).replace("%p", str(saved["port"]))
            if "%" in path or "$" in path:
                return {"snapshot": ""}
            identities.append([path, file_revision(path)])
    if saved.get("identityFile"):
        identities.append([saved["identityFile"], file_revision(saved["identityFile"])])
    revision = [config_read()["snapshot"], snapshot(proc.stdout.encode("utf-8")),
                snapshot(read_known(KNOWN_HOSTS)), file_revision(PASSWORDS), identities]
    return {"snapshot": snapshot(json.dumps(revision, ensure_ascii=False).encode("utf-8"))}


def connection_failure(proc, password=False, environment=False):
    # Do not surface remote stdout/stderr, which can echo credentials or input.
    text = proc.stderr.lower()
    if "host key verification failed" in text or "remote host identification has changed" in text:
        return {"code": 5, "message": "主机指纹未受信任或已变化，请重新核实"}
    if "connection refused" in text:
        return {"code": 3, "message": "连接被拒绝，请检查 SSH 服务与端口"}
    if "timed out" in text:
        return {"code": 4, "message": "连接超时，请检查网络、地址与端口"}
    if "permission denied" in text:
        if environment:
            return {"code": 1, "message": "公钥免密未通过。DSH Environment 不支持密码认证，请先配置免密登录"}
        return {"code": 2 if password else 1, "message": "密码认证失败" if password else "公钥免密未通过，目标主机可能需要密码认证"}
    if "connection closed" in text or "connection reset" in text or "kex_exchange_identification" in text:
        return {"code": 5, "message": "远端在 SSH 握手阶段关闭连接，可能正在限制连接请求，请稍后重试；尚未确认认证结果"}
    return {"code": 5, "message": "SSH 操作失败，请检查主机配置与远端服务"}


def node_supported(version):
    match = re.fullmatch(r"v?(\d+)\.(\d+)\.(\d+)", version)
    if not match:
        return False
    major, minor, patch = map(int, match.groups())
    return ((major == 24 and (minor, patch) >= (22, 3))
            or (major == 26 and (minor, patch) >= (13, 1)) or major > 26)


def connection(mode, payload):
    # The core enforces trust even when called without a UI wrapper.  No
    # password is passed to subprocess until this known-state check succeeds.
    if not saved_trust(payload):
        return {"code": 5, "message": "主机指纹尚未保存；请先明确核实并保存指纹"}
    password = payload.get("password", "") if mode in ("test", "push") else ""
    if mode in ("test", "key-test"):
        proc = ssh_run(payload, "echo __DSHA_SSH_TEST_OK__", password)
        if proc.returncode == 0 and "__DSHA_SSH_TEST_OK__" in proc.stdout.splitlines():
            return {"code": 0, "message": "连接测试成功：" + ("SSH 登录通过（允许密码认证，实际认证方式未区分）" if password else "公钥免密认证通过")}
        return connection_failure(proc, bool(password))
    if mode == "environment":
        posix = ssh_run(payload, "sh -c 'printf \"%s\\n\" __DSHA_POSIX_OK__'", "")
        if posix.returncode != 0 or "__DSHA_POSIX_OK__" not in posix.stdout.splitlines():
            # SSH transport/authentication errors must not be misreported as
            # missing POSIX support merely because the shell marker is absent.
            if posix.returncode == 255 or "permission denied" in posix.stderr.lower():
                return connection_failure(posix, False, True)
            return {"code": 5, "message": "Environment 需要 POSIX shell（sh）；当前主机可能是 Windows/非 POSIX 环境，未尝试安装任何内容"}
        command = "sh -c 'printf \"%s\\n\" __DSHA_ENV_OK__; node --version 2>/dev/null || printf \"%s\\n\" __DSHA_NODE_MISSING__; if command -v bwrap >/dev/null 2>&1; then bwrap --version; else printf \"%s\\n\" __DSHA_BWRAP_MISSING__; fi'"
        proc = ssh_run(payload, command, "")
        lines = proc.stdout.splitlines()
        version = next((line for line in lines if re.fullmatch(r"v\d+\.\d+\.\d+(?:[-+].*)?", line)), "")
        if proc.returncode != 0 or "__DSHA_ENV_OK__" not in lines:
            return connection_failure(proc, False, True)
        if not version:
            return {"code": 5, "message": "公钥免密：通过\nPOSIX shell：通过\nNode.js：未找到；Environment 需要 ^24.22.3 或 >=26.13.1 的稳定版\n未安装任何内容"}
        bwrap = "未找到（警告：受限命令可能返回 SANDBOX_UNAVAILABLE）" if "__DSHA_BWRAP_MISSING__" in lines else "已安装，未验证沙箱能否创建"
        detail = "公钥免密：通过\nPOSIX shell：通过\nNode.js：" + version + "\nbwrap：" + bwrap
        if not node_supported(version):
            return {"code": 5, "message": detail + "\nEnvironment 需要 ^24.22.3 或 >=26.13.1 的稳定版；未安装任何内容"}
        return {"code": 0, "message": detail + "\nEnvironment 前置检查通过（未安装任何内容）"}
    if not password:
        return {"code": 1, "message": "推送公钥需要密码，请输入后重试"}
    identity = payload.get("identityFile", "") or "/root/.ssh/id_ed25519"
    pub_path = identity + ".pub"
    if not Path(pub_path).exists() and identity == "/root/.ssh/id_ed25519":
        if Path(identity).exists():
            key = run_local(["ssh-keygen", "-y", "-P", "", "-f", identity], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=8)
            if key.returncode == 0:
                atomic_write(pub_path, key.stdout)
        else:
            run_local(["ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", identity, "-C", "dsha-phone"],
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=8, check=False)
    public = Path(pub_path).read_text(encoding="utf-8").strip() if Path(pub_path).exists() else ""
    parts = public.split()
    if len(parts) < 2 or not key_info(["x"] + parts[:2]):
        return {"code": 5, "message": "未找到对应私钥的有效公钥，无法推送"}
    public = " ".join(parts[:2])
    # All injected content is generated/validated public key material, never a
    # user password or unquoted shell text.  Preserve Windows and POSIX flows.
    ps = "$ErrorActionPreference='Stop'; $ProgressPreference='SilentlyContinue'; $k='" + public + "'; $d=Join-Path $HOME '.ssh'; New-Item -ItemType Directory -Force -Path $d | Out-Null; $u=Join-Path $d 'authorized_keys'; if (!(Test-Path $u) -or !(Select-String -LiteralPath $u -SimpleMatch -Quiet $k)) { Add-Content -Encoding ascii -LiteralPath $u -Value $k }; $a='C:\\ProgramData\\ssh\\administrators_authorized_keys'; if (Test-Path (Split-Path $a)) { if (!(Test-Path $a) -or !(Select-String -LiteralPath $a -SimpleMatch -Quiet $k)) { Add-Content -Encoding ascii -LiteralPath $a -Value $k }; & icacls.exe $a /inheritance:r /grant '*S-1-5-32-544:F' /grant '*S-1-5-18:F' | Out-Null; if ($LASTEXITCODE -ne 0) { throw 'ACL failed' } }; Write-Output '__DSHA_KEY_DEPLOY_OK__'"
    encoded = base64.b64encode(ps.encode("utf-16le")).decode("ascii")
    win = ssh_run(payload, "powershell -NoProfile -NonInteractive -EncodedCommand " + encoded, password)
    if win.returncode == 0 and "__DSHA_KEY_DEPLOY_OK__" in win.stdout.splitlines():
        return {"code": 0, "message": "公钥推送成功（Windows）；请继续验证公钥免密"}
    if "permission denied" in win.stderr.lower():
        return connection_failure(win, True)
    command = "sh -c " + shlex.quote("umask 077; mkdir -p ~/.ssh && chmod 700 ~/.ssh && touch ~/.ssh/authorized_keys && (grep -qxF " + shlex.quote(public) + " ~/.ssh/authorized_keys || printf '%s\\n' " + shlex.quote(public) + " >> ~/.ssh/authorized_keys) && chmod 600 ~/.ssh/authorized_keys && printf '%s\\n' __DSHA_KEY_DEPLOY_OK__")
    unix = ssh_run(payload, command, password)
    if unix.returncode == 0 and "__DSHA_KEY_DEPLOY_OK__" in unix.stdout.splitlines():
        return {"code": 0, "message": "公钥推送成功（POSIX）；请继续验证公钥免密"}
    return connection_failure(unix, True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=("inspect", "confirm", "check-snapshot", "config-read", "config-write", "config-update", "config-delete", "config-get", "passwords-get", "password-update", "key-import", "test", "key-test", "push", "environment"))
    parser.add_argument("payload", nargs="?", default=None)
    args = parser.parse_args()
    try:
        payload = json.loads(base64.b64decode(args.payload).decode("utf-8")) if args.payload else json.load(sys.stdin)
        if args.mode == "inspect":
            out = inspect(payload.get("host", ""), payload.get("port", 22), payload.get("alias"), payload.get("user"))
        elif args.mode == "confirm":
            out = confirm(payload)
        elif args.mode == "key-import":
            out = key_import(payload)
        elif args.mode == "check-snapshot":
            out = check_snapshot(payload)
        elif args.mode in ("test", "key-test", "push", "environment"):
            out = connection(args.mode, payload)
        else:
            out = config_dispatch(args.mode, payload)
        print(json.dumps(out, ensure_ascii=False))
        return 0
    except Exception as exc:
        if args.mode in ("inspect",):
            print(json.dumps(result(message=str(exc)), ensure_ascii=False))
        elif args.mode in ("test", "key-test", "push", "environment"):
            # Exceptions can contain subprocess args; do not echo them when
            # a password or imported key has entered this invocation.
            timeout = isinstance(exc, subprocess.TimeoutExpired)
            print(json.dumps({"code": 4 if timeout else 5,
                              "message": "SSH 操作超时，请检查网络与远端响应" if timeout else "SSH 操作失败，请检查主机配置与 OpenSSH/Python 环境"}, ensure_ascii=False))
        elif args.mode == "confirm":
            print(json.dumps({"ok": False, "message": str(exc)}, ensure_ascii=False))
        elif args.mode in ("config-read", "config-write"):
            message = str(exc) if isinstance(exc, RuntimeError) else "SSH 配置读写失败，请检查文件权限、UTF-8 编码与 OpenSSH 环境"
            print(json.dumps({"ok": False, "error": message, "message": message}, ensure_ascii=False))
        else:
            print(json.dumps({"ok": False, "message": "SSH 本地配置操作失败"}, ensure_ascii=False))
        return 1


if __name__ == "__main__":
    sys.exit(main())
