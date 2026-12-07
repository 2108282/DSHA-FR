#!/usr/bin/env python3
"""Exercise production SSH trust/config logic using temporary keys; no network."""
import importlib.util
from pathlib import Path
import stat
import subprocess
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location("dsha_ssh", ROOT / "app/src/main/assets/dsha-ssh.py")
ssh = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(ssh)


class TrustTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.keys = tempfile.TemporaryDirectory(prefix="dsha-ssh-test-keys-")
        cls.public = []
        for name in ("first", "replacement"):
            path = Path(cls.keys.name) / name
            subprocess.run(["ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", str(path)], check=True)
            cls.public.append(path.with_suffix(".pub").read_text().split()[:2])

    @classmethod
    def tearDownClass(cls):
        cls.keys.cleanup()

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="dsha-ssh-test-")
        self.addCleanup(self.temp.cleanup)
        self.known = Path(self.temp.name) / "known_hosts"
        self.config = Path(self.temp.name) / "config"
        self.patches = patch.multiple(ssh, KNOWN_HOSTS=str(self.known), CONFIG=str(self.config))
        self.patches.start()
        self.addCleanup(self.patches.stop)

    def key_line(self, names="example.invalid", index=0):
        return names + " " + " ".join(self.public[index]) + "\n"

    def candidate(self, index=0, host="example.invalid", port=22):
        line = self.key_line(ssh.target(host, port), index).strip()
        return [ssh.key_info(line.split())], [line]

    def inspect(self, index=0):
        with patch.object(ssh, "scan", return_value=self.candidate(index)):
            return ssh.inspect("example.invalid", 22)

    def confirm(self, trust, index=0):
        request = dict(trust, host="example.invalid", port=22)
        with patch.object(ssh, "scan", return_value=self.candidate(index)):
            return ssh.confirm(request)

    def test_aliases_allow_unicode_but_not_patterns_or_shell_syntax(self):
        for name in ("dev", "7500", "家"):
            self.assertTrue(ssh.valid_alias(name), name)
        for name in ("", "-oProxyCommand=x", "a b", "*", "!dev", "x\ny", "a;echo", "$(id)"):
            self.assertFalse(ssh.valid_alias(name), name)

    def test_inspect_does_not_store_unknown_candidate(self):
        trust = self.inspect()
        self.assertEqual(trust["state"], "unknown")
        self.assertFalse(self.known.exists())
        self.assertTrue(trust["newFingerprints"])

    def test_confirm_stores_complete_key_and_repeat_is_known(self):
        trust = self.inspect()
        self.assertTrue(self.confirm(trust)["ok"])
        self.assertIn(" ".join(self.public[0]), self.known.read_text())
        self.assertEqual(stat.S_IMODE(self.known.stat().st_mode), 0o600)
        self.assertEqual(self.inspect()["state"], "known")

    def test_candidate_changed_since_dialog_is_rejected(self):
        trust = self.inspect()
        with self.assertRaises(Exception):
            self.confirm(trust, index=1)
        self.assertFalse(self.known.exists())

    def test_known_file_changed_since_dialog_is_preserved(self):
        trust = self.inspect()
        other = self.key_line("other.invalid")
        self.known.write_text(other)
        with self.assertRaises(Exception):
            self.confirm(trust)
        self.assertEqual(self.known.read_text(), other)

    def test_known_file_changed_during_probe_is_preserved(self):
        trust = self.inspect()
        other = self.key_line("other.invalid")
        def concurrent_change(*args):
            self.known.write_text(other)
            return self.candidate()
        with patch.object(ssh, "scan", side_effect=concurrent_change):
            with self.assertRaises(Exception):
                ssh.confirm(dict(trust, host="example.invalid", port=22))
        self.assertEqual(self.known.read_text(), other)

    def test_ports_have_separate_identity_records(self):
        self.known.write_text(self.key_line())
        self.assertEqual(ssh.parse_matching(self.known.read_bytes(), "example.invalid", 2222), [])
        kept = ssh.remove_target_lines(self.known.read_bytes(), "example.invalid", 2222)
        self.assertEqual(kept, self.known.read_bytes())

    def test_updating_shared_host_line_preserves_other_host(self):
        self.known.write_text(self.key_line("example.invalid,other.invalid"))
        trust = self.inspect(index=1)
        self.assertEqual(trust["state"], "changed")
        self.assertTrue(self.confirm(trust, index=1)["ok"])
        actual = self.known.read_bytes()
        self.assertIn(ssh.key_info(self.key_line(index=0).split()),
                      ssh.parse_matching(actual, "other.invalid", 22))
        self.assertEqual(ssh.parse_matching(actual, "example.invalid", 22), self.candidate(1)[0])

    def test_hashed_host_record_can_be_updated_without_stale_key(self):
        self.known.write_text(self.key_line())
        subprocess.run(["ssh-keygen", "-q", "-H", "-f", str(self.known)],
                       check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        self.assertTrue(self.known.read_text().startswith("|1|"))
        trust = self.inspect(index=1)
        self.assertEqual(trust["state"], "changed")
        self.assertTrue(self.confirm(trust, index=1)["ok"])
        self.assertEqual(ssh.parse_matching(self.known.read_bytes(), "example.invalid", 22), self.candidate(1)[0])
        found = subprocess.run(["ssh-keygen", "-F", "example.invalid", "-f", str(self.known)],
                               text=True, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        keys = [ssh.key_info(line.split()) for line in found.stdout.splitlines() if not line.startswith("#")]
        self.assertEqual(keys, self.candidate(1)[0], "old hashed key must not survive confirmation")

    def test_config_update_preserves_unmanaged_options_and_include(self):
        self.config.write_text("# user config\nInclude ~/.ssh/conf.d/*\n\nHost dev\n"
                               "    HostName old.invalid\n    User old\n    Port 22\n"
                               "    ProxyJump gateway\n    ServerAliveInterval 30\n"
                               "\nHost other\n    HostName other.invalid\n")
        ssh.config_update(dict(name="dev", host="new.invalid", port=2222, user="tester"))
        actual = self.config.read_text()
        for value in ("Include ~/.ssh/conf.d/*", "ProxyJump gateway", "ServerAliveInterval 30",
                      "Host other\n    HostName other.invalid", "HostName new.invalid", "Port 2222"):
            self.assertIn(value, actual)
        self.assertNotIn("HostName old.invalid", actual)
        self.assertEqual(actual.count("Host dev\n"), 1)

    def test_identity_path_with_spaces_is_valid_openssh_config(self):
        key_path = str(Path(self.temp.name) / "key with spaces")
        ssh.config_update(dict(name="家", host="example.invalid", port=22,
                               user="tester", identityFile=key_path))
        proc = subprocess.run(["ssh", "-G", "-F", str(self.config), "家"],
                              text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("identityfile " + key_path, proc.stdout)


if __name__ == "__main__":
    core_spec = importlib.util.spec_from_file_location("dsha_ssh_core_tests", ROOT / "tools/test-ssh-core.py")
    core_tests = importlib.util.module_from_spec(core_spec)
    core_spec.loader.exec_module(core_tests)
    suite = unittest.TestSuite((unittest.defaultTestLoader.loadTestsFromTestCase(TrustTests),
                               unittest.defaultTestLoader.loadTestsFromModule(core_tests)))
    outcome = unittest.TextTestRunner(verbosity=2).run(suite)
    raise SystemExit(0 if outcome.wasSuccessful() else 1)
