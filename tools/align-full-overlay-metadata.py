#!/usr/bin/env python3
"""Align the outer Full ZIP overlay with modes and plugin owners in the published base."""
import os
from pathlib import Path
import stat
import sys
import tarfile


def canonical(name):
    while name.startswith("./"):
        name = name[2:]
    return name.rstrip("/") or "."


def main(base_tar, overlay_dir, metadata_file=None):
    root = Path(overlay_dir)
    with tarfile.open(base_tar, "r:gz") as archive:
        base = {canonical(member.name): member for member in archive}

    paths = sorted([root, *root.rglob("*")],
                   key=lambda path: (len(path.parts), str(path)), reverse=True)
    metadata = []
    for path in paths:
        if path.is_symlink():
            continue
        rel = canonical(path.relative_to(root).as_posix())
        if any(part == ".." for part in Path(rel).parts) or "\n" in rel or "\r" in rel or "\t" in rel:
            raise ValueError("unsupported outer ZIP overlay path: " + repr(rel))
        member = base.get(rel)
        mode = stat.S_IMODE(member.mode if member is not None else path.stat().st_mode)
        owner = ""
        if member is not None and (member.uid, member.gid) != (0, 0):
            # 部分旧内置插件由 1001:1001 发布。仅从已校验底包继承，绝不使用 runner 的 uid/gid。
            parts = Path(rel).parts
            if not (metadata_file and (member.uid, member.gid) == (1001, 1001)
                    and len(parts) >= 2 and parts[0] == 'root' and parts[1].startswith(('dsha-', 'dsh-'))
                    and (root / 'root' / parts[1] / 'package.json').is_file()
                    and not (root / 'root' / parts[1] / 'package.json').is_symlink()
                    and (member.isfile() or member.isdir()) and mode in (0o644, 0o755)):
                raise ValueError(
                    "outer ZIP overlay cannot preserve non-root owner for existing path "
                    + rel + f" ({member.uid}:{member.gid})"
                )
            owner = ':1001:1001'
        os.chmod(path, mode)
        metadata.append(f"{mode:04o}{owner}\t{rel}\n")
    if metadata_file is not None:
        Path(metadata_file).write_text("".join(metadata), encoding="utf-8")


if __name__ == "__main__":
    if len(sys.argv) not in (3, 4):
        raise SystemExit("usage: align-full-overlay-metadata.py BASE.tar.gz OVERLAY_DIR [MODE_MANIFEST]")
    main(*sys.argv[1:])
