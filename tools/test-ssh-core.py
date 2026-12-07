#!/usr/bin/env python3
"""Focused SSH core tests; all endpoints are mocked and files are temporary."""
import base64
import hashlib
import hmac
import importlib.util
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location("dsha_ssh_core", ROOT / "app/src/main/assets/dsha-ssh.py")
ssh = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(ssh)


class CoreTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="dsha-ssh-core-")
        self.addCleanup(self.temp.cleanup)
        self.directory = Path(self.temp.name)
        self.known = self.directory / "known_hosts"
        self.config = self.directory / "config"
        self.passwords = self.directory / "passwords.json"
        paths = patch.multiple(ssh, KNOWN_HOSTS=str(self.known), CONFIG=str(self.config),
                               PASSWORDS=str(self.passwords), ASKPASS=str(self.directory / "askpass"))
        paths.start()
        self.addCleanup(paths.stop)
        self.host = dict(name="家", alias="家", host="example.invalid", port=2222,
                         user="tester", identityFile="", password="  secret $(echo unsafe)  ")

    def test_node_version_range_matches_environment_contract(self):
        for version, supported in (("v24.22.2", False), ("v24.22.3", True),
                                   ("v25.0.0", False), ("v26.13.0", False),
                                   ("v26.13.1", True), ("v27.0.0", True),
                                   ("v24.22.3-rc.1", False), ("v28.0.0-beta.1", False),
                                   ("v22.99.99", False)):
            with self.subTest(version=version):
                self.assertEqual(ssh.node_supported(version), supported)

    def test_unknown_and_changed_hosts_never_receive_credentials(self):
        for state in ("unknown", "changed", "error"):
            with patch.object(ssh, "inspect", return_value=dict(state=state, message="untrusted")), \
                    patch.object(ssh, "ssh_run") as run:
                for mode in ("test", "key-test", "push", "environment"):
                    self.assertNotEqual(ssh.connection(mode, self.host)["code"], 0)
                run.assert_not_called()

    def test_proxy_configuration_is_explicitly_rejected_without_keyscan(self):
        for option in ("proxyjump gateway", "proxycommand nc remote 22"):
            resolved = subprocess.CompletedProcess([], 0, "hostname example.invalid\nport 2222\n" + option + "\n", "")
            with patch.object(ssh.subprocess, "run", return_value=resolved) as run:
                with self.assertRaisesRegex(RuntimeError, "ProxyJump/ProxyCommand"):
                    ssh.scan("example.invalid", 2222, "家", "tester")
            self.assertEqual(run.call_count, 1)
            self.assertNotIn("ssh-keyscan", run.call_args.args[0])

    def test_config_change_during_inspection_is_rejected(self):
        with patch.object(ssh, "config_snapshot", side_effect=["original", "changed"]), \
                patch.object(ssh, "_ssh_config", return_value=("example.invalid", 2222, "key-alias")), \
                patch.object(ssh, "scan", return_value=(["fingerprint"], ["candidate"])):
            with self.assertRaisesRegex(RuntimeError, "配置在探测期间发生变化"):
                ssh.inspect("example.invalid", 2222, "家", "tester")

    def test_indented_config_block_preserves_unmanaged_directives(self):
        self.config.write_text("Include /root/.ssh/extra/*\n  Host 家\n    HostName=old.invalid\n    User old\n    Port 22\n    ProxyJump gateway\nHost other\n    HostName other.invalid\n")
        ssh.config_update(self.host)
        actual = self.config.read_text()
        self.assertIn("ProxyJump gateway", actual)
        self.assertIn("Include /root/.ssh/extra/*", actual)
        self.assertIn("Host other\n    HostName other.invalid", actual)
        self.assertNotIn("old.invalid", actual)
        self.assertEqual(actual.count("Host 家"), 1)

    def test_all_ssh_argv_is_strict_and_contains_no_password(self):
        for password in (False, True):
            args = ssh.ssh_args(self.host, password)
            self.assertIn("StrictHostKeyChecking=yes", args)
            self.assertIn("UserKnownHostsFile=" + str(self.known), args)
            self.assertIn("ControlPath=none", args)
            self.assertIn("UpdateHostKeys=no", args)
            self.assertEqual(args[-2:], ["--", "家"])
            self.assertNotIn(self.host["password"], " ".join(args))

    def test_password_stays_in_askpass_environment_and_is_not_trimmed(self):
        completed = subprocess.CompletedProcess([], 0, "ok", "")
        with patch.object(ssh.subprocess, "run", return_value=completed) as run:
            ssh.ssh_run(self.host, "echo ok", self.host["password"])
        args, kwargs = run.call_args
        self.assertNotIn(self.host["password"], " ".join(args[0]))
        self.assertEqual(kwargs["env"]["SSHPASS"], self.host["password"])
        self.assertEqual(kwargs["env"]["SSH_ASKPASS_REQUIRE"], "force")
        self.assertEqual((self.directory / "askpass").read_text(), '#!/bin/sh\nprintf "%s\\n" "$SSHPASS"\n')

    def test_error_messages_do_not_echo_remote_credentials(self):
        completed = subprocess.CompletedProcess([], 255, self.host["password"], "banner " + self.host["password"])
        response = ssh.connection_failure(completed, True)
        self.assertNotIn(self.host["password"], response["message"])

    def test_mixed_hash_and_shared_line_preserves_other_hosts(self):
        key1 = base64.b64encode(b"key1").decode()
        key2 = base64.b64encode(b"key2").decode()
        salt = b"temporary test salt!!"
        digest = hmac.new(salt, b"example.invalid", hashlib.sha1).digest()
        hashed = "|1|" + base64.b64encode(salt).decode() + "|" + base64.b64encode(digest).decode()
        text = f"example.invalid,other.invalid ssh-ed25519 {key1}\n{hashed} ssh-ed25519 {key2}\nthird.invalid ssh-ed25519 {key1}\n"
        updated = ssh.remove_target_lines(text.encode(), "example.invalid", 22).decode()
        self.assertIn(f"other.invalid ssh-ed25519 {key1}", updated)
        self.assertIn(f"third.invalid ssh-ed25519 {key1}", updated)
        self.assertNotIn(hashed, updated)
        self.assertNotIn("example.invalid", updated)

    def test_password_update_rejects_deleted_or_modified_host(self):
        ssh.config_dispatch("config-update", self.host)
        expected = dict(self.host, newPassword="new password")
        ssh.config_dispatch("config-delete", dict(name="家"))
        self.assertFalse(ssh.config_dispatch("password-update", expected)["ok"])
        self.assertNotIn("Host 家", self.config.read_text())
        ssh.config_dispatch("config-update", dict(self.host, host="changed.invalid"))
        self.assertFalse(ssh.config_dispatch("password-update", expected)["ok"])
        self.assertEqual(json.loads(self.passwords.read_text())["家"], self.host["password"])

    def test_environment_requires_posix_and_never_installs(self):
        trusted = dict(state="known", message="trusted")
        proc = subprocess.CompletedProcess([], 127, "", "sh is not recognized")
        with patch.object(ssh, "inspect", return_value=trusted), patch.object(ssh, "ssh_run", return_value=proc) as run:
            response = ssh.connection("environment", self.host)
        self.assertNotEqual(response["code"], 0)
        self.assertIn("POSIX", response["message"])
        self.assertEqual(run.call_count, 1)
        self.assertEqual(run.call_args.args[2], "")

    def test_missing_bwrap_warns_but_supported_node_passes(self):
        trusted = dict(state="known", message="trusted")
        responses = [subprocess.CompletedProcess([], 0, "__DSHA_POSIX_OK__\n", ""),
                     subprocess.CompletedProcess([], 0, "__DSHA_ENV_OK__\nv24.22.3\n__DSHA_BWRAP_MISSING__\n", "")]
        with patch.object(ssh, "inspect", return_value=trusted), patch.object(ssh, "ssh_run", side_effect=responses):
            response = ssh.connection("environment", self.host)
        self.assertEqual(response["code"], 0)
        self.assertIn("SANDBOX_UNAVAILABLE", response["message"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
