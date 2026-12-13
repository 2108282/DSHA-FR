#!/usr/bin/env python3
"""Verify a cloud-built Full ZIP against its fresh, published base tar.

Usage: verify-full-package.py BASE_TAR FULL_ZIP REPORT_JSON
Only Python's standard library is needed. Archives are never extracted: file
contents are hashed in 1 MiB chunks, and only metadata, digests and a few small
manifests remain in memory. Exit 0 means every check passed; exit 1 means the
JSON report contains exact failures. New paths are allowed; base paths cannot
disappear. Smooth Stream is inherited from the base. Both tar archives must
match the adjacent release manifest and the outer overlay must omit it.
"""
from __future__ import annotations

import argparse
from collections import Counter
import gzip
import hashlib
import json
from pathlib import Path
import posixpath
import stat
import sys
import tarfile
import zipfile


CHUNK = 1024 * 1024
SMALL_LIMIT = 1024 * 1024
SCRIPTS = ("block-guard.sh", "idle-freezer.sh", "lan-proxy.sh", "start.sh",
           "status.sh", "stop.sh", "term.sh")
ENTITIES = {
    "dsh-device-shell-guide": "root/dsha-device-shell-guide",
    "dsh-task-notifier": "root/dsha-task-notifier",
    "dsh-status-overlay": "root/dsha-status-overlay",
    "dsh-mobile-lite": "root/dsh-mobile-lite",
    "dsh-quickchat-gesture": "root/dsh-quickchat-gesture",
    "dsh-smooth-stream": "root/dsh-smooth-stream",
}
VERSIONS = {"dsh-mobile-lite": "1.0.14", "dsh-device-shell-guide": "0.1.19",
            "dsh-smooth-stream": "0.12.4"}
DSH_VERSION = "0.3.0-rc.1"
DSH_ROOT = "usr/local/lib/node_modules/@deepseek-ai/dsh/"
DSH_PACKAGE = DSH_ROOT + "package.json"
SMOOTH_ROOT = "root/dsh-smooth-stream/"
SMOOTH_DEP = SMOOTH_ROOT + "node_modules/@deepseek-ai/schemastery"
SCHEMASTERY = DSH_ROOT + "node_modules/@deepseek-ai/schemastery"
SMOOTH_RELEASE = Path(__file__).with_name("smooth-stream-release.json")
SMOOTH_REQUIRED = {"package.json", "cordis.patch.yml", "lib/index.js", "lib/client.js"}
SMOOTH_COMPAT = ">=0.3.0-alpha.1 <0.4.0"
PROFILE = "root/.dsh/profiles/web/package.json"
BUILTIN = "root/dsha-builtin.txt"
MOBILE = "root/dsh-mobile-lite/"
GUIDE = ("root/dsha-device-shell-guide/package.json",
         "root/dsha-device-shell-guide/cordis.patch.yml",
         "root/dsha-device-shell-guide/lib/index.js")
MANAGEMENT = ("root/.dsh/plugin-lifecycle.py", "root/.dsh/plugin-manager.py",
              "root/.dsh/register-builtin-plugins.py", BUILTIN)
CAPTURE = {PROFILE, BUILTIN, DSH_PACKAGE, "root/.dsh/AGENTS.md",
           *(p + "/package.json" for p in ENTITIES.values())}
# These are the only non-overlay regular files the current offline migrations
# can rewrite. Their final semantic state is checked below; every change is
# still recorded with both digests. Other non-overlay changes fail closed.
MIGRATION_FILES = {PROFILE: "ordinary-plugins profile normalization",
                   "root/.dsh/AGENTS.md": "phone-routing managed instructions"}
PHONE_RULE = ('- 涉及手机操控与自动化任务时，使用 `mcp__phone__*`：先按任务选择原生接口，'
              '电话、短信、联系人、日历、媒体、闹钟、计时器直接调用对应原生工具，不先读屏，'
              '也不靠读屏确认原生结果；有事务状态接口则查同一请求ID。只有需要识别界面并点击、'
              '输入、滚动时才先 `screen`，编号只在该屏有效，界面动作后检查新屏幕。'
              '打开应用或链接用 `open`；登录、验证码、支付或没把握的界面步骤用 `handoff`；'
              '明确授权的原生拨号/发送/日历变更走工具及现有确认策略，被拒绝不绕过。'
              '银行 / 支付类 App、系统设置页、密码和验证码框默认不碰，被拦下就 `handoff`。')
PHONE_MANAGED = ('- 原生任务直接调用对应工具，不以 `screen` 为前置或结果验证；通过事务状态、'
                 'Provider回查或系统回执确认。只有界面点击、输入、滚动前才读 `screen`，'
                 '编号只在该观察内有效，界面动作后检查新屏幕。请求发出不等于事务完成，未知结果不能重复写入。')


def canonical(name):
    while name.startswith("./"):
        name = name[2:]
    name = name.rstrip("/") or "."
    if name.startswith("/") or "\x00" in name or ".." in name.split("/"):
        raise ValueError("unsafe archive path: " + repr(name))
    if posixpath.normpath(name) != name:
        raise ValueError("non-canonical archive path: " + repr(name))
    return name


def digest_stream(stream, capture=False):
    digest = hashlib.sha256()
    size = 0
    data = bytearray() if capture else None
    while True:
        chunk = stream.read(CHUNK)
        if not chunk:
            break
        digest.update(chunk)
        size += len(chunk)
        if data is not None:
            if size > SMALL_LIMIT:
                raise ValueError("manifest exceeds 1 MiB capture limit")
            data.extend(chunk)
    return digest.hexdigest(), size, bytes(data) if data is not None else None


def read_tar(raw, allow_repeated_base_paths=False):
    entries, captures = {}, {}
    # gzip.GzipFile validates the gzip trailer, unlike tarfile's r|gz adapter.
    with gzip.GzipFile(fileobj=raw, mode="rb") as compressed:
        with tarfile.open(fileobj=compressed, mode="r|") as archive:
            for member in archive:
                path = canonical(member.name)
                if path in entries and not allow_repeated_base_paths:
                    raise ValueError("duplicate tar path: " + path)
                # Published export archives can append a corrected link later.
                # Match extraction semantics: the last base entry is authoritative.
                captures.pop(path, None)
                kind = ("file" if member.isreg() else "hardlink" if member.islnk()
                        else "symlink" if member.issym() else "directory" if member.isdir()
                        else "special")
                entry = {"uid": member.uid, "gid": member.gid,
                         "mode": member.mode & 0o7777, "kind": kind,
                         "size": member.size, "type": member.type.decode("ascii", "replace")}
                if kind in ("hardlink", "symlink"):
                    entry["target"] = member.linkname
                if kind == "special":
                    entry["device"] = [member.devmajor, member.devminor]
                if member.isreg():
                    with archive.extractfile(member) as stream:
                        digest, size, data = digest_stream(stream, path in CAPTURE)
                    if size != member.size:
                        raise ValueError("short tar file: " + path)
                    entry["sha256"] = digest
                    if data is not None:
                        captures[path] = data
                entries[path] = entry
                # Stream mode otherwise retains one TarInfo per member too.
                archive.members.clear()
        while compressed.read(CHUNK):
            pass
    return entries, captures


def effective(entries, path):
    """Resolve tar hardlinks from metadata without seeking in the archive."""
    seen = set()
    while path in entries:
        if path in seen:
            raise ValueError("hardlink cycle: " + path)
        seen.add(path)
        entry = entries[path]
        if entry["kind"] != "hardlink":
            return entry
        path = canonical(entry["target"])
    raise ValueError("missing hardlink target: " + path)


def check(report, name, failures, **details):
    report["checks"][name] = {"passed": not failures, "failure_count": len(failures),
                              "failures": failures, **details}


def link_target(path, target):
    return posixpath.normpath(target if target.startswith("/") else
                             "/" + posixpath.join(posixpath.dirname(path), target))


def expected_migration(path, before, after):
    if path == PROFILE:
        doc = json.loads(before)
        doc.get("dependencies", {}).pop("dsh-classic-chat", None)
        config = doc.get("dsh", {}).get("profile", {})
        if "bundles" in config:
            config["bundles"] = [v for v in config["bundles"] if v != "dsh-classic-chat"]
        return after == (json.dumps(doc, indent=2, ensure_ascii=False) + "\n").encode()
    if path == "root/.dsh/AGENTS.md":
        text = before.decode("utf-8")
        lines, found = text.splitlines(keepends=True), False
        for i, line in enumerate(lines):
            if line.strip().startswith('- 涉及手机操控与自动化任务时，使用 `mcp__phone__*`'):
                lines[i], found = PHONE_RULE + "\n", True
            elif line.strip().startswith('- 先 `screen`，编号只在本次有效观察内使用；操作后检查返回的新屏幕与结果。'):
                lines[i] = PHONE_MANAGED + "\n"
        text = "".join(lines)
        if not found:
            text += ("\n" if text and not text.endswith("\n") else "") + "\n" + PHONE_RULE + "\n"
        return after == text.encode("utf-8")
    return False


def compare_archives(report, base, inner, overlay, base_captures, captures):
    common = base.keys() & inner.keys()
    metadata, structure, content, changes = [], [], [], []
    unchanged = ordinary = nonoverlay = 0
    for path in sorted(common):
        before, after = base[path], inner[path]
        delta = {key: {"base": before[key], "full": after[key]}
                 for key in ("uid", "gid", "mode") if before[key] != after[key]}
        if delta:
            metadata.append({"path": path, "differences": delta})
        a, b = effective(base, path), effective(inner, path)
        if a["kind"] != b["kind"]:
            structure.append({"path": path, "base_kind": a["kind"], "full_kind": b["kind"]})
        elif a["kind"] == "symlink" and link_target(path, a["target"]) != link_target(path, b["target"]):
            structure.append({"path": path, "base_target": a["target"], "full_target": b["target"]})
        elif a["kind"] == "special" and (a["type"], a["device"]) != (b["type"], b["device"]):
            structure.append({"path": path, "base": a, "full": b})
        if a["kind"] != "file" or b["kind"] != "file":
            continue
        ordinary += 1
        nonoverlay += path not in overlay
        if a["sha256"] == b["sha256"]:
            unchanged += 1
            continue
        change = {"path": path, "base_sha256": a["sha256"], "full_sha256": b["sha256"],
                  "overlay": path in overlay, "migration": MIGRATION_FILES.get(path)}
        changes.append(change)
        if path not in overlay and not (path in MIGRATION_FILES and
                expected_migration(path, base_captures.get(path, b""), captures.get(path, b""))):
            content.append(change)
    missing = sorted(base.keys() - inner.keys())
    check(report, "base_paths_retained", [{"path": p} for p in missing],
          base_paths=len(base), full_paths=len(inner), common_paths=len(common),
          new_paths=sorted(inner.keys() - base.keys()))
    check(report, "base_uid_gid_mode", metadata, compared=len(common))
    check(report, "base_entry_types_and_links", structure, compared=len(common))
    check(report, "non_overlay_file_content", content, compared=nonoverlay,
          common_regular_files=ordinary, unchanged_regular_files=unchanged,
          changes=changes, allowed_migration_paths=MIGRATION_FILES)
    counts = Counter((e["uid"], e["gid"]) for e in base.values())
    report["base_owner_counts"] = [{"uid": uid, "gid": gid, "paths": count}
                                   for (uid, gid), count in sorted(counts.items())]


def compare_overlay(report, base, inner, overlay):
    failures, modes, evidence = [], [], []
    for path, outer in sorted(overlay.items()):
        if path in base and outer["kind"] != "symlink":
            if outer["mode"] != base[path]["mode"]:
                modes.append({"path": path, "base_mode": oct(base[path]["mode"]),
                              "outer_mode": oct(outer["mode"])})
        if outer["kind"] != "file":
            continue
        item = {"path": path, "outer_sha256": outer["sha256"]}
        after = effective(inner, path) if path in inner else None
        item["inner_sha256"] = after.get("sha256") if after else None
        if item["inner_sha256"] != item["outer_sha256"]:
            failures.append({**item, "reason": "outer/inner overlay file differs or missing"})
    required = set(GUIDE + MANAGEMENT)
    # All ordinary Mobile files from either layer must exist in the outer
    # payload. A repository-only .gitignore is allowed to be absent in base.
    required.update(p for entries in (base, inner, overlay) for p, e in entries.items()
                    if p.startswith(MOBILE) and e["kind"] in ("file", "hardlink"))
    for path in sorted(required):
        a = effective(base, path) if path in base else None
        b = effective(inner, path) if path in inner else None
        c = overlay.get(path)
        row = {"path": path, "base_sha256": a.get("sha256") if a else None,
               "inner_sha256": b.get("sha256") if b else None,
               "outer_sha256": c.get("sha256") if c else None}
        evidence.append(row)
        if not b or not c or b["kind"] != "file" or c["kind"] != "file":
            failures.append({**row, "reason": "required ordinary overlay file missing"})
        elif a is None and path == MOBILE + ".gitignore":
            pass
        elif not a or a["kind"] != "file" or len({row[k] for k in
                         ("base_sha256", "inner_sha256", "outer_sha256")}) != 1:
            failures.append({**row, "reason": "synchronized payload must match fresh base"})
    check(report, "outer_overlay_modes", modes,
          compared=sum(p in base and e["kind"] != "symlink" for p, e in overlay.items()))
    check(report, "overlay_content", failures, required_regular_files=len(required),
          all_outer_regular_files=sum(e["kind"] == "file" for e in overlay.values()),
          synchronized_files=evidence, base_gitignore_optional=True)


def dsh_version(report, base_captures, captures):
    failures, versions = [], {}
    for layer, data in (("base", base_captures), ("inner", captures)):
        try:
            package = json.loads(data[DSH_PACKAGE])
            if not isinstance(package, dict) or package.get("name") != "@deepseek-ai/dsh":
                raise ValueError("invalid DSH package identity")
            versions[layer] = package.get("version")
            if versions[layer] != DSH_VERSION:
                failures.append({"layer": layer, "path": DSH_PACKAGE, "expected": DSH_VERSION,
                                 "actual": versions[layer]})
        except (KeyError, ValueError, UnicodeError) as exc:
            failures.append({"layer": layer, "path": DSH_PACKAGE, "error": str(exc)})
    check(report, "dsh_version", failures, versions=versions)
    report["versions"]["dsh"] = versions.get("inner")


def smooth_stream_release(report, base, inner, overlay, captures):
    """Pin the complete inherited distribution and reject installer overrides."""
    failures, evidence, compatibility = [], [], {}
    try:
        release = json.loads(SMOOTH_RELEASE.read_text(encoding="utf-8"))
        if not isinstance(release, dict):
            raise ValueError("release manifest must be a JSON object")
        files = release.get("files")
        if not isinstance(files, dict) or not files:
            raise ValueError("release files must be a nonempty path-to-sha256 mapping")
        if release.get("version") != VERSIONS["dsh-smooth-stream"]:
            raise ValueError("release version must be " + VERSIONS["dsh-smooth-stream"])
        if not isinstance(release.get("source_commit"), str) or not release["source_commit"].strip():
            raise ValueError("release source_commit is missing")
        for rel, digest in files.items():
            if not isinstance(rel, str) or canonical(rel) != rel or rel == ".":
                raise ValueError("invalid release relative path: " + repr(rel))
            if (not isinstance(digest, str) or len(digest) != 64
                    or any(c not in "0123456789abcdef" for c in digest)):
                raise ValueError("invalid release sha256 for " + rel)
    except (OSError, ValueError, TypeError) as exc:
        check(report, "smooth_stream_release", [{"path": str(SMOOTH_RELEASE),
              "reason": "invalid/missing release manifest", "error": str(exc)}])
        return
    for rel in sorted(SMOOTH_REQUIRED - files.keys()):
        failures.append({"path": SMOOTH_ROOT + rel,
                         "reason": "critical entry absent from release manifest"})
    for path in sorted(overlay):
        if path == SMOOTH_ROOT.rstrip("/") or path.startswith(SMOOTH_ROOT):
            failures.append({"path": path, "layer": "outer",
                             "reason": "smooth-stream must be inherited from the base"})
    for layer, entries in (("base", base), ("inner", inner)):
        for path, entry in entries.items():
            if (path.startswith(SMOOTH_ROOT) and entry["kind"] != "directory"
                    and path != SMOOTH_DEP and path[len(SMOOTH_ROOT):] not in files):
                failures.append({"path": path, "layer": layer, "reason": "unlisted release entry"})
        link = entries.get(SMOOTH_DEP, {})
        if (link.get("kind") != "symlink" or link_target(SMOOTH_DEP, link["target"]) != "/" + SCHEMASTERY
                or entries.get(SCHEMASTERY + "/package.json", {}).get("kind") != "file"):
            failures.append({"path": SMOOTH_DEP, "layer": layer, "reason": "invalid schemastery link or target"})
    for rel, digest in sorted(files.items()):
        path = SMOOTH_ROOT + rel
        before, after = base.get(path), inner.get(path)
        row = {"path": path, "release_sha256": digest,
               "inner_sha256": after.get("sha256") if after else None,
               "base_sha256": before.get("sha256") if before else None}
        evidence.append(row)
        for layer, entry in (("base", before), ("inner", after)):
            if not entry or entry["kind"] != "file" or entry.get("sha256") != digest:
                failures.append({**row, "layer": layer,
                                 "reason": "release file missing, not ordinary, or sha256 differs"})
    path = SMOOTH_ROOT + "package.json"
    try:
        package = json.loads(captures[path])
        if not isinstance(package, dict):
            raise ValueError("expected a JSON object")
        for field, group, key in (
                ("engines.dsh", "engines", "dsh"),
                ("peerDependencies.@deepseek-ai/dsh-client-ui-chat", "peerDependencies",
                 "@deepseek-ai/dsh-client-ui-chat"),
                ("peerDependencies.@deepseek-ai/dsh-client-ui-renderer", "peerDependencies",
                 "@deepseek-ai/dsh-client-ui-renderer")):
            value = package.get(group, {})
            value = value.get(key) if isinstance(value, dict) else None
            compatibility[field] = value
            if (not isinstance(value, str)
                    or SMOOTH_COMPAT not in [" ".join(branch.split()) for branch in value.split("||")]):
                failures.append({"path": path, "field": field, "actual": value,
                                 "required_range_branch": SMOOTH_COMPAT})
    except (KeyError, ValueError, UnicodeError) as exc:
        failures.append({"path": path, "reason": "invalid/missing smooth manifest", "error": str(exc)})
    check(report, "smooth_stream_release", failures, manifest=str(SMOOTH_RELEASE),
          version=release["version"], source_commit=release["source_commit"],
          release_files=len(files), files=evidence, compatibility=compatibility)


def plugin_state(report, inner, captures):
    failures, versions, links = [], {}, {}

    def parse_json(path):
        try:
            value = json.loads(captures[path])
            if not isinstance(value, dict):
                raise ValueError("expected a JSON object")
            return value
        except (KeyError, ValueError, UnicodeError) as exc:
            failures.append({"path": path, "reason": "invalid/missing manifest", "error": str(exc)})
            return {}

    for name, entity in ENTITIES.items():
        path = entity + "/package.json"
        package = parse_json(path)
        versions[name] = package.get("version")
        if package.get("name") != name or not isinstance(package.get("version"), str):
            failures.append({"path": path, "reason": "invalid plugin identity", "actual": package})
        if name in VERSIONS and package.get("version") != VERSIONS[name]:
            failures.append({"path": path, "expected_version": VERSIONS[name],
                             "actual_version": package.get("version")})
        main = package.get("main", "lib/index.js")
        if not isinstance(main, str) or not main:
            failures.append({"path": path, "reason": "invalid plugin main"})
        else:
            entrypoint = canonical(entity + "/" + main.removeprefix("./"))
            if entrypoint not in inner or effective(inner, entrypoint)["kind"] != "file":
                failures.append({"path": entrypoint, "reason": "plugin entrypoint missing"})
        for layer, parent in (("profile", "root/.dsh/profiles/web/node_modules/"),
                              ("global", "usr/local/lib/node_modules/")):
            path = parent + name
            entry = inner.get(path, {})
            target = "/" + entity
            links.setdefault(layer, {})[name] = entry.get("target")
            actual = entry.get("target", "")
            resolved = posixpath.normpath(actual if actual.startswith("/")
                                         else "/" + posixpath.join(parent, actual))
            if entry.get("kind") != "symlink" or resolved != target:
                failures.append({"path": path, "expected_target": target, "actual": entry})
    try:
        builtins = [line.strip() for line in captures[BUILTIN].decode("utf-8").splitlines()
                    if line.strip()]
    except (KeyError, UnicodeError) as exc:
        builtins = []
        failures.append({"path": BUILTIN, "reason": str(exc)})
    if Counter(builtins) != Counter(list(ENTITIES)):
        failures.append({"path": BUILTIN, "expected": list(ENTITIES), "actual": builtins})
    profile = parse_json(PROFILE)
    deps = profile.get("dependencies", {})
    expected_deps = {name: "link:/" + entity for name, entity in ENTITIES.items()}
    if deps != expected_deps:
        failures.append({"path": PROFILE, "field": "dependencies", "expected": expected_deps,
                         "actual": deps})
    dsh = profile.get("dsh", {})
    config = dsh.get("profile", {}) if isinstance(dsh, dict) else {}
    bundles = config.get("bundles", []) if isinstance(config, dict) else []
    expected_bundles = ["@deepseek-ai/dsh-base", "@deepseek-ai/dsh-web-app", *ENTITIES]
    if not isinstance(bundles, list) or Counter(bundles) != Counter(expected_bundles):
        failures.append({"path": PROFILE, "field": "dsh.profile.bundles",
                         "expected": expected_bundles, "actual": bundles})
    check(report, "six_builtin_plugins", failures, versions=versions, builtin_names=builtins,
          profile_dependencies=deps, profile_bundles=bundles, links=links)
    report["versions"]["plugins"] = versions


def overlay_manifest(report, archive, members, base, overlay):
    failures, modes = [], {}
    path = "rootfs-overlay-metadata.txt"
    info = members.get(path)
    if info is None or info.file_size > 8 * SMALL_LIMIT:
        check(report, "overlay_metadata_manifest", [{"path": path,
              "reason": "missing or oversized permission manifest"}])
        return
    for number, line in enumerate(archive.read(info).decode("utf-8").splitlines(), 1):
        fields = line.split("\t")
        if (len(fields) != 2 or len(fields[0]) != 4
                or any(c not in "01234567" for c in fields[0])):
            failures.append({"line": number, "reason": "expected octal mode TAB relative path",
                             "actual": line})
            continue
        mode, rel = int(fields[0], 8), canonical(fields[1])
        if rel in modes:
            failures.append({"path": rel, "reason": "duplicate metadata manifest path"})
        modes[rel] = mode
        outer = overlay.get(rel)
        if not outer or outer["kind"] == "symlink":
            failures.append({"path": rel, "reason": "manifest path absent or a symlink in ZIP"})
        elif outer["mode"] != mode:
            failures.append({"path": rel, "manifest_mode": oct(mode),
                             "outer_mode": oct(outer["mode"])})
        if rel in base and base[rel]["mode"] != mode:
            failures.append({"path": rel, "manifest_mode": oct(mode),
                             "base_mode": oct(base[rel]["mode"])})
    expected = {p for p, e in overlay.items() if e["kind"] != "symlink"}
    for rel in sorted(expected - modes.keys()):
        failures.append({"path": rel, "reason": "overlay path missing from metadata manifest"})
    check(report, "overlay_metadata_manifest", failures, entries=len(modes),
          special_modes=[{"path": p, "mode": oct(m)} for p, m in sorted(modes.items())
                         if m & 0o7000])


def verify(base_path, zip_path, report):
    print("Reading and hashing base tar...", file=sys.stderr, flush=True)
    with base_path.open("rb") as stream:
        base, base_captures = read_tar(stream, allow_repeated_base_paths=True)
    with zipfile.ZipFile(zip_path) as archive:
        members, overlay = {}, {}
        for info in archive.infolist():
            path = canonical(info.filename)
            if path in members:
                raise ValueError("duplicate ZIP path: " + path)
            members[path] = info
        prop = archive.read(members["module.prop"]).decode("utf-8")
        properties = {}
        for line in prop.splitlines():
            if "=" in line and not line.lstrip().startswith("#"):
                key, value = line.split("=", 1)
                if key.strip() in properties:
                    raise ValueError("duplicate module property: " + key)
                properties[key.strip()] = value.strip()
        expected = {"version": DSH_VERSION + "-u1", "versionCode": "167"}
        failures = [{"field": k, "expected": v, "actual": properties.get(k)}
                    for k, v in expected.items() if properties.get(k) != v]
        check(report, "module_version", failures, properties=properties)
        report["versions"].update({k: properties.get(k) for k in expected})
        failures = []
        for script in SCRIPTS:
            path = "scripts/" + script
            info = members.get(path)
            mode = info.external_attr >> 16 if info else 0
            if not info or info.is_dir() or not info.file_size or not mode & 0o111:
                failures.append({"path": path, "reason": "missing, empty or not executable"})
            else:
                with archive.open(info) as stream:
                    digest_stream(stream)  # consume for ZIP CRC validation
        check(report, "seven_control_scripts", failures, expected=list(SCRIPTS))
        for path, info in members.items():
            if path != "rootfs-overlay" and not path.startswith("rootfs-overlay/"):
                continue
            rel = "." if path == "rootfs-overlay" else canonical(path[len("rootfs-overlay/"):])
            mode = info.external_attr >> 16
            kind = "directory" if info.is_dir() else "symlink" if stat.S_ISLNK(mode) else "file"
            entry = {"kind": kind, "mode": stat.S_IMODE(mode)}
            if kind == "file":
                with archive.open(info) as stream:
                    entry["sha256"], entry["size"], _ = digest_stream(stream)
            overlay[rel] = entry
        print("Reading and hashing embedded rootfs tar...", file=sys.stderr, flush=True)
        with archive.open(members["rootfs.tar.gz"]) as stream:
            inner, captures = read_tar(stream)
            while stream.read(CHUNK):
                pass  # consume the entire ZIP member, including its CRC
        overlay_manifest(report, archive, members, base, overlay)
    compare_archives(report, base, inner, overlay, base_captures, captures)
    compare_overlay(report, base, inner, overlay)
    dsh_version(report, base_captures, captures)
    smooth_stream_release(report, base, inner, overlay, captures)
    plugin_state(report, inner, captures)
    report["counts"] = {"base_paths": len(base), "full_paths": len(inner),
                        "outer_overlay_paths": len(overlay),
                        "base_regular_files": sum(e["kind"] == "file" for e in base.values()),
                        "full_regular_files": sum(e["kind"] == "file" for e in inner.values())}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("BASE_TAR", type=Path)
    parser.add_argument("FULL_ZIP", type=Path)
    parser.add_argument("REPORT_JSON", type=Path)
    args = parser.parse_args()
    if args.REPORT_JSON.resolve() in (args.BASE_TAR.resolve(), args.FULL_ZIP.resolve()):
        parser.error("REPORT_JSON must not overwrite an input archive")
    report = {"schema": 1, "passed": False, "checks": {}, "versions": {},
              "inputs": {"base_tar": str(args.BASE_TAR), "full_zip": str(args.FULL_ZIP)},
              "policy": {"new_paths_allowed": True, "base_path_deletion_allowed": False,
                         "hash_chunk_bytes": CHUNK, "base_owners_assumed_root": False}}
    try:
        verify(args.BASE_TAR, args.FULL_ZIP, report)
    except (OSError, ValueError, KeyError, TypeError, tarfile.TarError, zipfile.BadZipFile,
            EOFError, RuntimeError) as exc:
        check(report, "archive_read", [{"reason": type(exc).__name__, "error": str(exc)}])
    report["passed"] = bool(report["checks"]) and all(c["passed"] for c in report["checks"].values())
    report["failure_count"] = sum(c["failure_count"] for c in report["checks"].values())
    for name, result in report["checks"].items():
        if not result["passed"]:
            print(json.dumps({"failed_check": name, "failures": result["failures"][:20]},
                             ensure_ascii=False), file=sys.stderr, flush=True)
    args.REPORT_JSON.parent.mkdir(parents=True, exist_ok=True)
    args.REPORT_JSON.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(json.dumps({"passed": report["passed"], "failure_count": report["failure_count"],
                      "report": str(args.REPORT_JSON)}, ensure_ascii=False))
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
