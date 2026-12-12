#!/usr/bin/env python3
"""Pack a merged rootfs while preserving published-base ownership and modes."""
import copy
import os
from pathlib import Path
import stat
import sys
import tarfile


def canonical(name):
    value = name
    while value.startswith("./"):
        value = value[2:]
    value = value.rstrip("/")
    return value or "."


def walk(root):
    """Yield root-relative paths without following symbolic links."""
    yield Path(".")
    pending = [Path(root)]
    while pending:
        parent = pending.pop()
        children = sorted(parent.iterdir(), key=lambda child: child.name)
        dirs = []
        for child in children:
            rel = child.relative_to(root)
            yield rel
            if child.is_dir() and not child.is_symlink():
                dirs.append(child)
        pending.extend(reversed(dirs))


def load_base_members(base_tar):
    members = {}
    with tarfile.open(base_tar, "r:gz") as archive:
        for member in archive:
            members[canonical(member.name)] = copy.copy(member)
    return members


def hardlink_target(path, base, root):
    """Return the original link target only while the stage still shares its inode."""
    if base is None or not base.islnk():
        return None
    target = canonical(base.linkname)
    target_path = root / Path(target)
    try:
        source_stat, target_stat = path.lstat(), target_path.lstat()
    except FileNotFoundError:
        return None
    if not stat.S_ISDIR(source_stat.st_mode) and os.path.samestat(source_stat, target_stat):
        return target
    return None


def ordered_paths(root, base):
    """Emit hardlink targets first, independent of filesystem name ordering."""
    paths = {canonical(str(relative)): relative for relative in walk(root)}
    emitted, visiting = set(), set()
    for rel in paths:
        pending = [(rel, False)]
        while pending:
            current, ready = pending.pop()
            if current in emitted:
                continue
            if ready:
                visiting.remove(current)
                emitted.add(current)
                yield paths[current]
                continue
            if current in visiting:
                raise ValueError("cyclic rootfs hardlink: " + current)
            visiting.add(current)
            pending.append((current, True))
            target = hardlink_target(root / paths[current], base.get(current), root)
            if target in paths and target not in emitted:
                pending.append((target, False))


def make_member(path, name, base, emitted, root):
    st = path.lstat()
    info = copy.copy(base) if base is not None else tarfile.TarInfo(name)
    info.name = name
    info.pax_headers = {key: value for key, value in getattr(info, "pax_headers", {}).items()
                        if key not in ("path", "linkpath", "size", "uid", "gid",
                                       "uname", "gname", "mtime")
                        and not key.startswith("GNU.sparse.")
                        and key != "SCHILY.realsize"}
    info.sparse = None

    if base is not None:
        info.uid, info.gid = base.uid, base.gid
        # Match export-rootfs.sh --numeric-owner: restore numeric IDs, not
        # host-dependent account-name lookups during later extraction.
        info.uname = info.gname = ""
        info.mtime = base.mtime
        # Content overlays do not rewrite a published path's permission bits.
        info.mode = base.mode
    else:
        # Files introduced by the tracked overlay are owned by container root.
        info.uid = info.gid = 0
        info.uname = info.gname = ""
        info.mode = stat.S_IMODE(st.st_mode)
        info.mtime = int(st.st_mtime)

    target = hardlink_target(path, base, root)
    if target in emitted:
        info.type, info.size, info.linkname = tarfile.LNKTYPE, 0, "./" + target
    elif stat.S_ISDIR(st.st_mode):
        info.type, info.size, info.linkname = tarfile.DIRTYPE, 0, ""
    elif stat.S_ISLNK(st.st_mode):
        info.type, info.size, info.linkname = tarfile.SYMTYPE, 0, os.readlink(path)
    elif stat.S_ISREG(st.st_mode):
        info.type, info.linkname = tarfile.REGTYPE, ""
        info.size = st.st_size
    elif stat.S_ISCHR(st.st_mode) or stat.S_ISBLK(st.st_mode) or stat.S_ISFIFO(st.st_mode):
        info.type = (tarfile.CHRTYPE if stat.S_ISCHR(st.st_mode) else
                     tarfile.BLKTYPE if stat.S_ISBLK(st.st_mode) else tarfile.FIFOTYPE)
        info.size = 0
        info.devmajor, info.devminor = os.major(st.st_rdev), os.minor(st.st_rdev)
        info.linkname = ""
    else:
        raise ValueError("unsupported rootfs filesystem entry: " + str(path))
    return info


def main(base_tar, stage, output_tar):
    root = Path(stage)
    base = load_base_members(base_tar)
    output = Path(output_tar)
    output.parent.mkdir(parents=True, exist_ok=True)
    with tarfile.open(output, "w:gz", format=tarfile.PAX_FORMAT) as archive:
        emitted = set()
        for relative in ordered_paths(root, base):
            rel = canonical(str(relative))
            name = "." if rel == "." else "./" + rel
            path = root if rel == "." else root / Path(rel)
            member = make_member(path, name, base.get(rel), emitted, root)
            if member.isreg():
                with path.open("rb") as stream:
                    archive.addfile(member, stream)
            else:
                archive.addfile(member)
            emitted.add(rel)


if __name__ == "__main__":
    if len(sys.argv) != 4:
        raise SystemExit("usage: pack-rootfs-preserve-metadata.py BASE.tar.gz STAGE OUTPUT.tar.gz")
    main(*sys.argv[1:])
