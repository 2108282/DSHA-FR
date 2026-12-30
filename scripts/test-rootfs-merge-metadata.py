#!/usr/bin/env python3
"""用小型归档验证非 root 云合成保留特殊权限且不泄漏 runner 所有者。"""
import io
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import sysconfig
import tarfile
import tempfile
import unittest
import runpy

REPO = Path(__file__).resolve().parents[1]


class MergeMetadataTest(unittest.TestCase):
    def test_nonroot_pack_does_not_follow_inaccessible_absolute_symlink(self):
        with tempfile.TemporaryDirectory(prefix="dsha-pack-symlink-") as directory:
            root = Path(directory)
            root.chmod(0o777)
            private = root / "private"
            private.mkdir(mode=0o700)
            (private / "target").mkdir()
            stage = root / "stage"
            stage.mkdir()
            (stage / "skill-link").symlink_to(private / "target")
            packer = root / "pack.py"
            shutil.copyfile(REPO / "tools/pack-rootfs-preserve-metadata.py", packer)
            base, output = root / "base.tar.gz", root / "output.tar.gz"
            with tarfile.open(base, "w:gz") as archive:
                info = tarfile.TarInfo("skill-link")
                info.type, info.linkname = tarfile.SYMTYPE, str(private / "target")
                archive.addfile(info)
            command = [sys.executable, str(packer), str(base), str(stage), str(output)]
            if os.geteuid() == 0:
                owner = Path(sysconfig.get_paths()["stdlib"]).stat()
                command = ["/usr/bin/setpriv", "--reuid=" + str(owner.st_uid),
                           "--regid=" + str(owner.st_gid), "--clear-groups"] + command
            else:
                private.chmod(0o000)
            try:
                subprocess.run(command, check=True, capture_output=True, text=True, timeout=10)
                with tarfile.open(output) as archive:
                    member = archive.getmember("./skill-link")
                    self.assertTrue(member.issym())
                    self.assertEqual(str(private / "target"), member.linkname)
            finally:
                private.chmod(0o700)

    def test_outer_overlay_manifest_preserves_modes_and_rejects_nonroot_owner(self):
        align = runpy.run_path(str(REPO / "tools/align-full-overlay-metadata.py"))["main"]
        with tempfile.TemporaryDirectory(prefix="dsha-overlay-modes-") as directory:
            root = Path(directory)
            overlay = root / "overlay"
            overlay.mkdir()
            (overlay / "space name").write_bytes(b"overlay")
            (overlay / "link").symlink_to("space name")
            metadata = root / "metadata.txt"
            for uid, gid in ((0, 0), (1001, 102)):
                base = root / "base.tar.gz"
                with tarfile.open(base, "w:gz") as archive:
                    info = tarfile.TarInfo(".")
                    info.type, info.mode = tarfile.DIRTYPE, 0o755
                    archive.addfile(info)
                    info = tarfile.TarInfo("space name")
                    info.uid, info.gid, info.mode = uid, gid, 0o2750
                    archive.addfile(info)
                if uid:
                    with self.assertRaisesRegex(ValueError, "cannot preserve non-root owner"):
                        align(base, overlay, metadata)
                else:
                    align(base, overlay, metadata)
                    self.assertEqual("2750\tspace name\n0755\t.\n", metadata.read_text())
                    self.assertEqual(0o2750, (overlay / "space name").stat().st_mode & 0o7777)

    def test_outer_plugin_owner_roundtrip(self):
        align = runpy.run_path(str(REPO / 'tools/align-full-overlay-metadata.py'))['main']
        source = (REPO / 'magisk-module/customize.sh').read_text()
        helper = re.search(r'^apply_full_overlay_metadata\(\) \{.*?^\}', source, re.M | re.S).group()
        with tempfile.TemporaryDirectory(prefix='dsha-owner-') as tmp:
            root = Path(tmp)
            overlay = root / 'overlay'
            plugin = overlay / 'root/dsha-example'
            plugin.mkdir(parents=True)
            (plugin / 'package.json').write_text('{}')
            (plugin / 'new.js').write_text('')
            base, metadata = root / 'base.tar.gz', root / 'metadata.txt'
            with tarfile.open(base, 'w:gz') as archive:
                for name, mode, kind in [('root/dsha-example', 0o755, tarfile.DIRTYPE),
                                         ('root/dsha-example/package.json', 0o644, tarfile.REGTYPE)]:
                    member = tarfile.TarInfo(name)
                    member.type, member.uid, member.gid, member.mode = kind, 1001, 1001, mode
                    archive.addfile(member)
            align(base, overlay, metadata)
            lines = metadata.read_text().splitlines()
            self.assertIn('0644:1001:1001\troot/dsha-example/package.json', lines)
            self.assertIn('0755:1001:1001\troot/dsha-example', lines)
            self.assertFalse(any(':' in line for line in lines if line.endswith('/new.js')))
            with self.assertRaisesRegex(ValueError, 'cannot preserve non-root owner'):
                align(base, overlay)

            # CI 无需 root；记录隔离安装器请求的精确属主和路径，不在宿主修改权限。
            def apply():
                script = 'chown() { printf "%s %s\\n" "$1" "$2"; }\n' + helper
                return subprocess.run(['sh', '-c', script + '\napply_full_overlay_metadata "$1" "$2"',
                                       'fixture', str(metadata), str(overlay)], capture_output=True, text=True)
            result = apply()
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual([f'1001:1001 {plugin}/package.json', f'1001:1001 {plugin}'], result.stdout.splitlines())
            (plugin / 'link').symlink_to(root, target_is_directory=True)
            (root / 'outside').touch()
            for row in ('0644:1001:1001\troot', '0644:1001:1001\troot/dsha-example/..',
                        '0644:1001:1001\troot/dsha-example/link/outside',
                        '0644:1001:102\troot/dsha-example', '4755:1001:1001\troot/dsha-example'):
                metadata.write_text(row + '\n')
                result = apply()
                self.assertNotEqual(0, result.returncode, row)
                self.assertEqual('', result.stdout)

    def test_reverse_sorted_hardlink_chain_and_entry_types(self):
        pack = runpy.run_path(str(REPO / "tools/pack-rootfs-preserve-metadata.py"))["main"]
        with tempfile.TemporaryDirectory(prefix="dsha-hardlink-types-") as directory:
            root = Path(directory)
            base = root / "base.tar.gz"
            stage = root / "stage"
            stage.mkdir()
            (stage / "z-target").write_bytes(b"payload")
            os.link(stage / "z-target", stage / "b-link")
            os.link(stage / "b-link", stage / "a-link")
            (stage / "symbolic").symlink_to("z-target")
            os.mkfifo(stage / "fifo", 0o640)
            (stage / "split-target").write_bytes(b"old")
            (stage / "split-link").write_bytes(b"overlaid")
            with tarfile.open(base, "w:gz") as archive:
                for name in ("z-target", "split-target"):
                    info = tarfile.TarInfo(name)
                    info.mode, info.uid, info.gid = 0o640, 1001, 102
                    data = (stage / name).read_bytes()
                    info.size = len(data)
                    archive.addfile(info, io.BytesIO(data))
                for name, target in (("b-link", "z-target"), ("a-link", "b-link"),
                                     ("split-link", "split-target")):
                    info = tarfile.TarInfo(name)
                    info.type, info.linkname = tarfile.LNKTYPE, target
                    info.mode, info.uid, info.gid = 0o640, 1001, 102
                    archive.addfile(info)
                for name, kind in (("symbolic", tarfile.SYMTYPE), ("fifo", tarfile.FIFOTYPE)):
                    info = tarfile.TarInfo(name)
                    info.type, info.linkname = kind, "z-target" if name == "symbolic" else ""
                    info.mode, info.uid, info.gid = 0o640, 1001, 102
                    archive.addfile(info)
            output = root / "output.tar.gz"
            pack(base, stage, output)
            with tarfile.open(output) as archive:
                items = list(archive)
                members = {item.name.removeprefix("./"): item for item in items}
                names = [item.name for item in items]
                for name, target in (("b-link", "z-target"), ("a-link", "b-link")):
                    member = members[name]
                    self.assertTrue(member.islnk(), name)
                    self.assertEqual("./" + target, member.linkname)
                    self.assertLess(names.index("./" + target), names.index("./" + name))
                    self.assertEqual(b"payload", archive.extractfile(member).read())
                self.assertTrue(members["symbolic"].issym())
                self.assertEqual("z-target", members["symbolic"].linkname)
                self.assertTrue(members["fifo"].isfifo())
                self.assertTrue(members["split-link"].isreg())
                self.assertEqual(b"overlaid", archive.extractfile(members["split-link"]).read())
                for name in members.keys() - {"."}:
                    self.assertEqual((1001, 102, 0o640),
                                     (members[name].uid, members[name].gid, members[name].mode), name)
                restored = root / "restored"
                restored.mkdir()
                archive.extractall(restored, filter="fully_trusted")
                self.assertEqual((restored / "z-target").stat().st_ino,
                                 (restored / "a-link").stat().st_ino)
                self.assertNotEqual((restored / "split-target").stat().st_ino,
                                    (restored / "split-link").stat().st_ino)

    def test_nonroot_merge_preserves_modes_and_base_owners(self):
        with tempfile.TemporaryDirectory(prefix="dsha-merge-metadata-") as directory:
            root = Path(directory)
            root.chmod(0o777)
            tools = root / "tools"
            tools.mkdir()
            engine = tools / "dynamic-rootfs-merge.sh"
            shutil.copyfile(REPO / "tools/dynamic-rootfs-merge.sh", engine)
            engine.chmod(0o755)
            shutil.copyfile(REPO / "tools/pack-rootfs-preserve-metadata.py",
                            tools / "pack-rootfs-preserve-metadata.py")
            base = root / "base.tar.gz"
            modes = {"tmp": (0o1777, 0, 0), "usr/bin/su": (0o4755, 0, 0),
                     "usr/bin/group-helper": (0o2755, 1001, 1001),
                     "usr/lib/dbus-helper": (0o4754, 0, 102),
                     "usr/share/base-file": (0o640, 1001, 1001),
                     "root/dsh-mobile-lite/package.json": (0o660, 1001, 1001)}
            with tarfile.open(base, "w:gz") as archive:
                for name, (mode, uid, gid) in modes.items():
                    info = tarfile.TarInfo(name)
                    info.mode = mode
                    info.uid, info.gid = uid, gid
                    info.type = tarfile.DIRTYPE if name == "tmp" else tarfile.REGTYPE
                    data = b"" if name == "tmp" else b"fixture bytes\n"
                    info.size = len(data)
                    archive.addfile(info, io.BytesIO(data))
                linked = tarfile.TarInfo("usr/share/hardlink")
                linked.type = tarfile.LNKTYPE
                linked.linkname = "usr/share/base-file"
                linked.mode = 0o640
                linked.uid = linked.gid = 1001
                archive.addfile(linked)
            base.chmod(0o644)
            overlay = root / "overlay"
            overlay.mkdir(mode=0o755)
            (overlay / "new-file").write_text("new overlay bytes\n")
            (overlay / "new-file").chmod(0o644)
            existing_overlay = overlay / "root/dsh-mobile-lite/package.json"
            existing_overlay.parent.mkdir(parents=True)
            existing_overlay.write_text("overlaid package\n")
            existing_overlay.chmod(0o644)
            output = root / "merged.tar.gz"
            command = ["/bin/bash", str(engine), "base.tar.gz", "overlay", "merged.tar.gz"]
            if os.geteuid() == 0:
                self.assertTrue(Path("/usr/bin/setpriv").is_file(), "root test requires setpriv")
                stdlib_owner = Path(sysconfig.get_paths()["stdlib"]).stat()
                command = ["/usr/bin/setpriv", "--reuid=" + str(stdlib_owner.st_uid),
                           "--regid=" + str(stdlib_owner.st_gid),
                           "--clear-groups"] + command
            env = {key: value for key, value in os.environ.items()
                   if key not in ("BASH_ENV", "PYTHONHOME", "PYTHONPATH", "PYTHONSTARTUP")}
            env["PATH"] = "/usr/bin:/bin:/usr/sbin:/sbin"
            result = subprocess.run(command, capture_output=True, text=True,
                                    timeout=30, env=env,
                                    cwd=root, preexec_fn=lambda: os.umask(0o022))
            self.assertEqual(0, result.returncode, result.stdout + result.stderr)
            with tarfile.open(output) as archive:
                members = {member.name.removeprefix("./"): member for member in archive}
                for name, (mode, uid, gid) in modes.items():
                    member = members[name]
                    self.assertEqual(mode, member.mode, name)
                    self.assertEqual((uid, gid), (member.uid, member.gid), name)
                    self.assertEqual(("", ""), (member.uname, member.gname), name)
                self.assertTrue(members["usr/share/hardlink"].islnk())
                self.assertEqual("./usr/share/base-file", members["usr/share/hardlink"].linkname)
                introduced = members["new-file"]
                self.assertEqual((0, 0), (introduced.uid, introduced.gid))
                self.assertEqual(("", ""), (introduced.uname, introduced.gname))
                self.assertEqual(b"new overlay bytes\n",
                                 archive.extractfile(members["new-file"]).read())
                overlaid = members["root/dsh-mobile-lite/package.json"]
                self.assertEqual((1001, 1001), (overlaid.uid, overlaid.gid))
                self.assertEqual(0o660, overlaid.mode)
                self.assertEqual(b"overlaid package\n", archive.extractfile(overlaid).read())

    def test_sparse_pax_base_is_written_as_readable_dense_data(self):
        with tempfile.TemporaryDirectory(prefix="dsha-sparse-metadata-") as directory:
            root = Path(directory)
            source = root / "source"
            source.mkdir()
            sparse = source / "sparse-file"
            with sparse.open("wb") as stream:
                stream.seek(1024 * 1024 - 1)
                stream.write(b"Z")
            base = root / "base.tar.gz"
            env = {key: value for key, value in os.environ.items()
                   if key not in ("BASH_ENV", "PYTHONHOME", "PYTHONPATH", "PYTHONSTARTUP")}
            env["PATH"] = "/usr/bin:/bin:/usr/sbin:/sbin"
            subprocess.run(["/bin/tar", "--sparse", "--format=pax", "-czf", str(base),
                            "-C", str(source), "."], check=True, env=env,
                           capture_output=True, text=True)
            stage = root / "stage"
            stage.mkdir()
            with tarfile.open(base, "r:gz") as archive:
                sparse_members = [member for member in archive if "sparse-file" in member.name]
                self.assertEqual(1, len(sparse_members))
                self.assertTrue(any(key.startswith("GNU.sparse.")
                                    for key in sparse_members[0].pax_headers))
                member = sparse_members[0]
                target = stage / member.name.removeprefix("./")
                target.parent.mkdir(parents=True, exist_ok=True)
                with archive.extractfile(member) as source_stream, target.open("wb") as target_stream:
                    shutil.copyfileobj(source_stream, target_stream)
                target.chmod(member.mode)
            overlay = root / "empty-overlay"
            overlay.mkdir()
            output = root / "output.tar.gz"
            subprocess.run([sys.executable, str(REPO / "tools/pack-rootfs-preserve-metadata.py"),
                            str(base), str(stage), str(output)],
                           check=True, env=env, capture_output=True, text=True)
            with tarfile.open(output, "r:gz") as archive:
                member = next(item for item in archive if "sparse-file" in item.name)
                self.assertEqual(1024 * 1024, member.size)
                self.assertFalse(any(key.startswith("GNU.sparse.") or key == "SCHILY.realsize"
                                     for key in member.pax_headers))
                payload = archive.extractfile(member).read()
                self.assertEqual(1024 * 1024, len(payload))
                self.assertEqual(b"\0" * 32, payload[:32])
                self.assertEqual(b"Z", payload[-1:])


if __name__ == "__main__":
    unittest.main()
