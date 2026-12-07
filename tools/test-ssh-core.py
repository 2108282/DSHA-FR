#!/usr/bin/env python3
"""SSH core tests: endpoints mocked, real local ssh -G, temporary files only."""
import base64
import hashlib
import hmac
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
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
        self.system_config = self.directory / "system_ssh_config"
        paths = patch.multiple(ssh, KNOWN_HOSTS=str(self.known), CONFIG=str(self.config),
                               PASSWORDS=str(self.passwords), ASKPASS=str(self.directory / "askpass"),
                               SYSTEM_CONFIG=str(self.system_config), create=True)
        paths.start()
        self.addCleanup(paths.stop)
        self.host = dict(name="家", alias="家", host="example.invalid", port=2222,
                         user="tester", identityFile="", password="  secret $(echo unsafe)  ")

    def test_android_path_reproduces_failure_and_real_config_dump_now_works(self):
        self.config.write_text("Host 家\n    HostName example.invalid\n    User tester\n    Port 2222\n")
        android = dict(os.environ, PATH="/system/bin:/system/xbin", HOME="/data/local/tmp")
        with self.assertRaises(FileNotFoundError):
            subprocess.run(["ssh", "-G", "-F", str(self.config), "家"], env=android,
                           stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=False)
        original = ssh.run_local

        def isolated_dump(args, **kwargs):
            # Only this temporary config is read; never read live ~/.ssh.
            self.assertEqual(args[:2], ["ssh", "-G"])
            return original(args[:2] + ["-F", str(self.config)] + args[2:], **kwargs)

        with patch.dict(os.environ, android, clear=True), patch.object(ssh, "run_local", side_effect=isolated_dump):
            token = ssh.config_snapshot("example.invalid", 2222, "家", "tester")
            resolved = ssh._ssh_config("example.invalid", 2222, "家", "tester")
        self.assertRegex(token, r"^[0-9a-f]{64}$")
        self.assertEqual(resolved, ("example.invalid", 2222, "example.invalid"))

    def test_scan_and_keygen_use_linux_environment_even_with_android_path(self):
        proc = subprocess.CompletedProcess([], 0, "example.invalid ssh-ed25519 a2V5\n", "")
        with patch.dict(os.environ, PATH="/system/bin:/system/xbin", HOME="/data/local/tmp"), \
                patch.object(ssh, "_ssh_config", return_value=("example.invalid", 22, "example.invalid")), \
                patch.object(ssh.subprocess, "run", return_value=proc) as run:
            ssh.scan("example.invalid", 22)
        self.assertEqual(run.call_args.kwargs["env"]["PATH"], ssh.LINUX_PATH)
        self.assertEqual(run.call_args.kwargs["env"]["HOME"], "/root")
        with patch.dict(os.environ, PATH="/system/bin:/system/xbin", HOME="/data/local/tmp"), \
                patch.object(ssh, "atomic_write"), patch.object(ssh.os, "makedirs"), \
                patch.object(ssh.os, "unlink"), \
                patch.object(ssh.subprocess, "run", return_value=subprocess.CompletedProcess([], 1, b"", b"")) as run:
            ssh.key_import(dict(name="家", fileName="id_test", key=base64.b64encode(b"fake key").decode()))
        self.assertEqual(run.call_args.args[0][0], "ssh-keygen")
        self.assertEqual(run.call_args.kwargs["env"]["HOME"], "/root")
        self.assertEqual(run.call_args.kwargs["env"]["PATH"], ssh.LINUX_PATH)

    def test_raw_config_roundtrip_preserves_text_and_never_reads_passwords(self):
        original = b"# comment\r\nHost old\r\n\tHostName old.invalid\r\n"
        self.config.write_bytes(original)
        self.passwords.write_bytes(b"this is intentionally not JSON")
        expected = ssh.config_dispatch("config-read", {})
        self.assertEqual(expected["content"].encode(), original)
        text = "# 注释\r\nHost 测试\r\n\tHostName test.invalid  \r\n\tPort 2222"
        with patch.object(ssh, "passwords_get", side_effect=AssertionError("must not read passwords")), \
                patch.dict(os.environ, PATH="/system/bin:/system/xbin", HOME="/data/local/tmp"):
            out = ssh.config_dispatch("config-write", dict(snapshot=expected["snapshot"], content=text))
        self.assertTrue(out["ok"])
        self.assertEqual(self.config.read_bytes(), text.encode())
        self.assertEqual(self.config.stat().st_mode & 0o777, 0o600)
        self.assertEqual(self.passwords.read_bytes(), b"this is intentionally not JSON")
        self.assertEqual(list(self.directory.glob(".dsha-ssh-*")), [])

    def test_config_edit_conflict_does_not_overwrite_current_file(self):
        self.config.write_text("# original\n")
        expected = ssh.config_dispatch("config-read", {})
        self.config.write_text("# changed by another editor\n")
        with patch.object(ssh, "config_validate") as validate:
            out = ssh.config_dispatch("config-write", dict(snapshot=expected["snapshot"], content="# stale\n"))
        self.assertFalse(out["ok"])
        self.assertIn("已变化", out["message"])
        validate.assert_not_called()
        self.assertEqual(self.config.read_text(), "# changed by another editor\n")

    def test_two_config_writers_cannot_both_save_same_snapshot(self):
        expected = ssh.config_dispatch("config-read", {})["snapshot"]
        with ThreadPoolExecutor(max_workers=2) as pool:
            outputs = list(pool.map(lambda text: ssh.config_dispatch("config-write", dict(snapshot=expected, content=text)),
                                    ["# first\n", "# second\n"]))
        self.assertEqual(sum(out["ok"] for out in outputs), 1)

    def test_config_change_during_validation_is_not_overwritten(self):
        self.config.write_text("# original\n")
        expected = ssh.config_dispatch("config-read", {})["snapshot"]

        def external_edit(text):
            self.config.write_text("# external editor won\n")
            return False

        with patch.object(ssh, "config_validate", side_effect=external_edit):
            out = ssh.config_dispatch("config-write", dict(snapshot=expected, content="# stale\n"))
        self.assertFalse(out["ok"])
        self.assertEqual(self.config.read_text(), "# external editor won\n")

    def test_invalid_config_never_damages_original(self):
        original = b"# keep this file\n"
        self.config.write_bytes(original)
        expected = ssh.config_dispatch("config-read", {})["snapshot"]
        for text in ("Host test\n Port invalid\n", "UnknownDSHAOption yes\n", "Include\n", "Host \"unfinished\n", "Host x\x00\n"):
            with self.subTest(text=text), self.assertRaises(RuntimeError):
                ssh.config_dispatch("config-write", dict(snapshot=expected, content=text))
            self.assertEqual(self.config.read_bytes(), original)
            self.assertEqual(list(self.directory.glob(".dsha-ssh-*")), [])

    def test_match_exec_is_rejected_without_executing_any_user_command(self):
        marker = self.directory / "command-must-not-run"
        self.config.write_text("# original\n")
        expected = ssh.config_dispatch("config-read", {})["snapshot"]
        for match in ("Match exec", "mAtCh=exec", "Match !exec", 'Match "exec"',
                      "Match exec=", "Match exec =", "Match !exec=", "Match=exec=",
                      'Match ex""ec', "Match EXEC=", "Match !exec ="):
            with self.subTest(match=match), patch.object(ssh, "run_local") as run:
                with self.assertRaisesRegex(RuntimeError, "Match exec"):
                    ssh.config_dispatch("config-write", dict(snapshot=expected, content=f'{match} "touch {marker}"\n'))
                run.assert_not_called()
        self.assertFalse(marker.exists())
        self.assertEqual(self.config.read_text(), "# original\n")

    def test_include_is_preserved_but_not_expanded_or_executed(self):
        marker = self.directory / "include-command-must-not-run"
        included = self.directory / "untrusted-include"
        included.write_text(f'Match exec "touch {marker}"\nUnknownDSHAOption yes\n')
        expected = ssh.config_dispatch("config-read", {})["snapshot"]
        text = f'Include "{included}"\nHost test\n HostName example.invalid\n'
        out = ssh.config_dispatch("config-write", dict(snapshot=expected, content=text))
        self.assertTrue(out["ok"])
        self.assertIn("未展开验证", out["message"])
        self.assertEqual(self.config.read_text(), text)
        self.assertFalse(marker.exists())

    def test_missing_and_empty_config_have_different_snapshots(self):
        missing = ssh.config_dispatch("config-read", {})
        self.config.write_bytes(b"")
        empty = ssh.config_dispatch("config-read", {})
        self.assertEqual(missing["content"], empty["content"])
        self.assertNotEqual(missing["snapshot"], empty["snapshot"])
        self.assertFalse(ssh.config_dispatch("config-write", dict(snapshot=missing["snapshot"], content="# stale"))["ok"])

    def test_invalid_utf8_config_is_not_silently_replaced(self):
        self.config.write_bytes(b"# invalid UTF-8 \xff\n")
        with self.assertRaises(UnicodeDecodeError):
            ssh.config_dispatch("config-read", {})
        self.assertEqual(self.config.read_bytes(), b"# invalid UTF-8 \xff\n")

    def test_failed_atomic_replace_keeps_original(self):
        self.config.write_text("# original\n")
        expected = ssh.config_dispatch("config-read", {})["snapshot"]
        with patch.object(ssh.os, "replace", side_effect=OSError("simulated write failure")):
            with self.assertRaises(OSError):
                ssh.config_dispatch("config-write", dict(snapshot=expected, content="# replacement\n"))
        self.assertEqual(self.config.read_text(), "# original\n")
        self.assertEqual(list(self.directory.glob(".dsha-ssh-*")), [])

    def test_local_helper_main_reads_and_writes_with_android_environment(self):
        # Import into a fresh Python exactly as an APK-launched helper runs,
        # overriding only filesystem constants to keep live ~/.ssh untouched.
        bootstrap = ("import importlib.util,sys; "
                     "s=importlib.util.spec_from_file_location('helper',sys.argv.pop(1)); "
                     "m=importlib.util.module_from_spec(s); s.loader.exec_module(m); "
                     "m.CONFIG=sys.argv.pop(1); sys.exit(m.main())")
        env = dict(os.environ, PATH="/system/bin:/system/xbin", HOME="/data/local/tmp")

        def invoke(mode, payload):
            proc = subprocess.run([sys.executable, "-c", bootstrap, str(SPEC.origin), str(self.config), mode],
                                  env=env, input=json.dumps(payload), text=True,
                                  stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=15, check=False)
            self.assertEqual(proc.returncode, 0, proc.stderr + proc.stdout)
            return json.loads(proc.stdout)

        expected = invoke("config-read", {})
        self.assertTrue(expected["ok"])
        out = invoke("config-write", dict(snapshot=expected["snapshot"], content="Host test\n HostName example.invalid\n"))
        self.assertTrue(out["ok"])
        self.assertEqual(invoke("config-read", {})["content"], "Host test\n HostName example.invalid\n")

    def test_node_version_range_matches_environment_contract(self):
        for version, supported in (("v24.22.2", False), ("v24.22.3", True),
                                   ("v25.0.0", False), ("v26.13.0", False),
                                   ("v26.13.1", True), ("v27.0.0", True),
                                   ("v24.22.3-rc.1", False), ("v28.0.0-beta.1", False),
                                   ("v22.99.99", False)):
            with self.subTest(version=version):
                self.assertEqual(ssh.node_supported(version), supported)

    def test_missing_saved_trust_never_starts_credential_operation(self):
        with patch.object(ssh, "saved_trust", return_value=False), \
                patch.object(ssh, "ssh_run") as run:
            for mode in ("test", "key-test", "push", "environment"):
                self.assertNotEqual(ssh.connection(mode, self.host)["code"], 0)
            run.assert_not_called()

    def test_unknown_endpoint_cannot_be_authorized_by_ui_flags(self):
        with patch.object(ssh, "_ssh_config", return_value=("example.invalid", 2222, "example.invalid")), \
                patch.object(ssh, "scan", side_effect=AssertionError("no network preflight")), \
                patch.object(ssh, "ssh_run") as run:
            for mode in ("test", "key-test", "push", "environment"):
                response = ssh.connection(mode, dict(self.host, trusted=True, state="known"))
                self.assertNotEqual(response["code"], 0)
                self.assertIn("指纹", response["message"])
            run.assert_not_called()

    def test_known_operation_uses_strict_ssh_without_repeating_keyscan(self):
        self.known.write_text("[example.invalid]:2222 ssh-ed25519 a2V5\n")
        complete = subprocess.CompletedProcess([], 0, "__DSHA_SSH_TEST_OK__\n", "")
        with patch.object(ssh, "_ssh_config", return_value=("example.invalid", 2222, "example.invalid")), \
                patch.object(ssh, "inspect", side_effect=AssertionError("must not inspect again")), \
                patch.object(ssh, "scan", side_effect=AssertionError("must not scan again")), \
                patch.object(ssh.subprocess, "run", return_value=complete) as run:
            response = ssh.connection("test", self.host)
        self.assertEqual(response["code"], 0)
        self.assertEqual(run.call_count, 1)
        args = run.call_args.args[0]
        self.assertEqual(args[0], "ssh")
        self.assertIn("StrictHostKeyChecking=yes", args)
        self.assertIn("UserKnownHostsFile=" + str(self.known), args)
        self.assertIn("GlobalKnownHostsFile=/dev/null", args)
        self.assertIn("KnownHostsCommand=none", args)
        self.assertIn("VerifyHostKeyDNS=no", args)
        self.assertEqual(run.call_args.kwargs["env"]["SSHPASS"], self.host["password"])

    def test_changed_or_revoked_live_key_is_rejected_by_strict_ssh(self):
        # No local sshd is required: model OpenSSH's pre-authentication refusal,
        # while invoking the real saved-trust gate, ssh_run and strict argv.
        # This verifies routing/options, not a real cryptographic handshake.
        for diagnostic in ("REMOTE HOST IDENTIFICATION HAS CHANGED!\nHost key verification failed.",
                           "WARNING: REVOKED HOST KEY DETECTED!\nHost key verification failed."):
            with self.subTest(diagnostic=diagnostic):
                self.known.write_text("[example.invalid]:2222 ssh-ed25519 a2V5\n")
                original = self.known.read_bytes()
                denied = subprocess.CompletedProcess([], 255, "", diagnostic)
                with patch.object(ssh, "_ssh_config", return_value=("example.invalid", 2222, "example.invalid")), \
                        patch.object(ssh, "scan", side_effect=AssertionError("must not rediscover or trust a changed key")), \
                        patch.object(ssh.subprocess, "run", return_value=denied) as run:
                    response = ssh.connection("test", self.host)
                self.assertNotEqual(response["code"], 0)
                self.assertIn("指纹", response["message"])
                self.assertNotEqual(response["code"], 1, "host-key refusal must not request a password")
                self.assertIn("StrictHostKeyChecking=yes", run.call_args.args[0])
                self.assertEqual(run.call_count, 1, "host-key refusal must not retry authentication")
                self.assertEqual(self.known.read_bytes(), original)

    def test_failed_account_does_not_poison_next_account_or_saved_trust(self):
        self.known.write_text("[example.invalid]:2222 ssh-ed25519 a2V5\n")
        original = self.known.read_bytes()
        responses = [subprocess.CompletedProcess([], 255, "", "Permission denied (publickey)."),
                     subprocess.CompletedProcess([], 0, "__DSHA_SSH_TEST_OK__\n", "")]
        with patch.object(ssh, "_ssh_config", return_value=("example.invalid", 2222, "example.invalid")), \
                patch.object(ssh, "scan", side_effect=AssertionError("must not scan after failed authentication")), \
                patch.object(ssh.subprocess, "run", side_effect=responses) as run:
            failed = ssh.connection("key-test", dict(self.host, name="wrong-account", user="invalid"))
            passed = ssh.connection("key-test", self.host)
        self.assertNotEqual(failed["code"], 0)
        self.assertEqual(passed["code"], 0)
        self.assertEqual(run.call_count, 2)
        self.assertEqual(self.known.read_bytes(), original)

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
            self.assertIn("GlobalKnownHostsFile=/dev/null", args)
            self.assertIn("KnownHostsCommand=none", args)
            self.assertIn("VerifyHostKeyDNS=no", args)
            if not password:
                self.assertIn("PreferredAuthentications=publickey", args)
                self.assertIn("PasswordAuthentication=no", args)
                self.assertIn("KbdInteractiveAuthentication=no", args)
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

    def byte_output_fixture(self, stdout, stderr, returncode=0):
        # Replace only the executable/argv. The helper's real subprocess kwargs
        # must decode pipe bytes; a CompletedProcess mock skips that failure.
        original = ssh.run_local
        script = ("import os,sys; "
                  f"os.write(1, bytes.fromhex({stdout.hex()!r})); "
                  f"os.write(2, bytes.fromhex({stderr.hex()!r})); "
                  f"sys.exit({returncode})")

        def execute(args, **kwargs):
            self.assertEqual(args[0], "ssh")
            self.assertIn("StrictHostKeyChecking=yes", args)
            self.assertNotIn(self.host["password"], " ".join(args))
            return original([sys.executable, "-c", script], **kwargs)

        return execute

    def test_ssh_run_decodes_real_cp936_pipe_bytes_without_raising(self):
        progress = "正在准备首次使用模块。".encode("cp936")
        stderr = b"#< CLIXML\r\n<Objs>" + progress + b"</Objs>\r\n"
        # This is the encoding mismatch seen with Windows PowerShell 5.1.
        with self.assertRaises(UnicodeDecodeError):
            stderr.decode("utf-8")
        for stdout in (b"__DSHA_KEY_DEPLOY_OK__\r\n",
                       progress + b"\r\n__DSHA_KEY_DEPLOY_OK__\r\n"):
            with self.subTest(stdout=stdout):
                with patch.object(ssh, "run_local", side_effect=self.byte_output_fixture(stdout, stderr)):
                    proc = ssh.ssh_run(self.host, "fixture command", self.host["password"])
                self.assertEqual(proc.returncode, 0)
                self.assertIn("__DSHA_KEY_DEPLOY_OK__", proc.stdout.splitlines())
                self.assertIn("\ufffd", proc.stderr)

    def test_push_accepts_windows_marker_with_real_cp936_stderr(self):
        identity = self.directory / "id_fixture"
        blob = b"\x00\x00\x00\x0bssh-ed25519\x00\x00\x00\x20" + bytes(range(32))
        Path(str(identity) + ".pub").write_text("ssh-ed25519 " + base64.b64encode(blob).decode() + "\n")
        host = dict(self.host, identityFile=str(identity))
        stderr = (b"#< CLIXML\r\n<Objs>" + "正在准备首次使用模块。".encode("cp936")
                  + b" PRIVATE_REMOTE_DIAGNOSTIC " + host["password"].encode() + b"</Objs>\r\n")
        for returncode in (0, 1):
            fixture = self.byte_output_fixture(b"__DSHA_KEY_DEPLOY_OK__\r\n", stderr, returncode)
            with self.subTest(returncode=returncode):
                with patch.object(ssh, "saved_trust", return_value=True), \
                        patch.object(ssh, "run_local", side_effect=fixture) as run:
                    response = ssh.connection("push", host)
                if returncode == 0:
                    self.assertEqual(response["code"], 0)
                    self.assertIn("Windows", response["message"])
                    self.assertEqual(run.call_count, 1, "Windows success must not try a POSIX fallback")
                else:
                    self.assertNotEqual(response["code"], 0, "A marker cannot override a nonzero exit status")
                self.assertNotIn(host["password"], json.dumps(response, ensure_ascii=False))
                self.assertNotIn("PRIVATE_REMOTE_DIAGNOSTIC", json.dumps(response, ensure_ascii=False))
                self.assertNotIn("CLIXML", json.dumps(response, ensure_ascii=False))
                self.assertNotIn("\ufffd", json.dumps(response, ensure_ascii=False))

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
        proc = subprocess.CompletedProcess([], 127, "", "sh is not recognized")
        with patch.object(ssh, "saved_trust", return_value=True), patch.object(ssh, "ssh_run", return_value=proc) as run:
            response = ssh.connection("environment", self.host)
        self.assertNotEqual(response["code"], 0)
        self.assertIn("POSIX", response["message"])
        self.assertEqual(run.call_count, 1)
        self.assertEqual(run.call_args.args[2], "")

    def test_missing_bwrap_warns_but_supported_node_passes(self):
        responses = [subprocess.CompletedProcess([], 0, "__DSHA_POSIX_OK__\n", ""),
                     subprocess.CompletedProcess([], 0, "__DSHA_ENV_OK__\nv24.22.3\n__DSHA_BWRAP_MISSING__\n", "")]
        with patch.object(ssh, "saved_trust", return_value=True), patch.object(ssh, "ssh_run", side_effect=responses):
            response = ssh.connection("environment", self.host)
        self.assertEqual(response["code"], 0)
        self.assertIn("SANDBOX_UNAVAILABLE", response["message"])

    def test_environment_transport_failures_are_not_reported_as_missing_posix(self):
        for diagnostic, code in (("Connection refused", 3), ("Connection timed out", 4),
                                 ("Connection closed by remote host", 5),
                                 ("Host key verification failed.", 5)):
            with self.subTest(diagnostic=diagnostic), \
                    patch.object(ssh, "saved_trust", return_value=True), \
                    patch.object(ssh, "ssh_run", return_value=subprocess.CompletedProcess([], 255, "", diagnostic)) as run:
                response = ssh.connection("environment", self.host)
            self.assertEqual(response["code"], code)
            self.assertNotIn("POSIX", response["message"])
            self.assertEqual(run.call_count, 1)

    def test_check_snapshot_invalidates_on_local_revisions_without_key_reads(self):
        identity = self.directory / "identity-fixture"
        identity.write_bytes(b"temporary private fixture must never leave this test")
        host = dict(self.host, identityFile=str(identity))
        ssh.config_dispatch("config-update", host)
        self.known.write_text("[example.invalid]:2222 ssh-ed25519 a2V5\n")
        dump = subprocess.CompletedProcess([], 0, "hostname example.invalid\nidentityfile " + str(identity) + "\n", "")

        def token():
            with patch.object(ssh, "run_local", return_value=dump) as run:
                value = ssh.check_snapshot(host)["snapshot"]
            self.assertEqual(run.call_args.args[0][:2], ["ssh", "-G"])
            self.assertRegex(value, r"^[0-9a-f]{64}$")
            self.assertNotIn(host["password"], value)
            return value

        previous = token()
        self.assertEqual(token(), previous, "unchanged local inputs must remain stable")
        self.config.write_text(self.config.read_text() + "# changed local configuration\n")
        changed = token()
        self.assertNotEqual(previous, changed)
        previous = changed
        self.known.write_text(self.known.read_text() + "other.invalid ssh-ed25519 b3RoZXI=\n")
        changed = token()
        self.assertNotEqual(previous, changed)
        previous = changed
        info = self.passwords.stat()
        os.utime(self.passwords, ns=(info.st_atime_ns, info.st_mtime_ns + 1_000_000))
        changed = token()
        self.assertNotEqual(previous, changed, "password-store stat changes must invalidate the result")
        previous = changed
        replacement = self.directory / "replacement-fixture"
        replacement.write_bytes(b"same path now holds a different temporary key")
        replacement.replace(identity)
        self.assertNotEqual(previous, token(), "private-key replacement must invalidate without reading its contents")

    def test_check_snapshot_rejects_deleted_or_outdated_profile_before_ssh_dump(self):
        ssh.config_dispatch("config-update", self.host)
        for field, value in (("name", "missing"), ("host", "changed.invalid"), ("port", 22),
                             ("user", "other"), ("identityFile", "/temporary/changed-key"), ("password", "changed")):
            with self.subTest(field=field), patch.object(ssh, "run_local") as run:
                self.assertEqual(ssh.check_snapshot(dict(self.host, **{field: value})), {"snapshot": ""})
                run.assert_not_called()
        self.config.write_text("# profile removed\n")
        with patch.object(ssh, "run_local") as run:
            self.assertEqual(ssh.check_snapshot(self.host), {"snapshot": ""})
            run.assert_not_called()

    def test_check_snapshot_rejects_top_level_match_exec_before_ssh_dump(self):
        ssh.config_dispatch("config-update", self.host)
        original = self.config.read_text()
        marker = self.directory / "snapshot-command-must-not-run"
        for match in ("Match exec", "Match !exec", "mAtCh=exec", "Match EXEC=", 'Match ex""ec'):
            with self.subTest(match=match):
                text = original + f'\n{match} "touch {marker}"\n'
                self.config.write_text(text)
                with patch.object(ssh, "run_local") as run:
                    self.assertEqual(ssh.check_snapshot(self.host), {"snapshot": ""})
                    run.assert_not_called()
                self.assertFalse(marker.exists())
                self.assertEqual(self.config.read_text(), text, "snapshot checks must not rewrite configuration")

    def test_check_snapshot_rejects_nested_include_match_exec_without_running_commands(self):
        ssh.config_dispatch("config-update", self.host)
        original = self.config.read_text()
        first = self.directory / "include-first"
        second = self.directory / "include-second"
        marker = self.directory / "included-command-must-not-run"
        first.write_text(f'Include "{second}"\n')
        second.write_text(f'Match exec "touch {marker}"\n')
        self.config.write_text(f'Include "{first}"\n' + original)
        before = {path: path.read_bytes() for path in (self.config, first, second)}
        with patch.object(ssh, "run_local") as run:
            self.assertEqual(ssh.check_snapshot(self.host), {"snapshot": ""})
            run.assert_not_called()
        self.assertFalse(marker.exists())
        for path, content in before.items():
            self.assertEqual(path.read_bytes(), content)

    def test_check_snapshot_rejects_match_exec_in_system_include_graph(self):
        ssh.config_dispatch("config-update", self.host)
        included = self.directory / "system-included"
        marker = self.directory / "system-command-must-not-run"
        self.system_config.write_text(f'Include "{included}"\n')
        included.write_text(f'Match exec "touch {marker}"\n')
        with patch.object(ssh, "run_local") as run:
            self.assertEqual(ssh.check_snapshot(self.host), {"snapshot": ""})
            run.assert_not_called()
        self.assertFalse(marker.exists())

    def test_check_snapshot_preserves_ordinary_include_and_allows_safe_dump(self):
        ssh.config_dispatch("config-update", self.host)
        original = self.config.read_text()
        included = self.directory / "ordinary-include"
        included.write_text("# normal shared SSH preferences\nHost *\n  ServerAliveInterval 20\n")
        self.config.write_text(f'Include "{included}"\n' + original)
        self.system_config.write_text("# isolated system configuration\n")
        before = {path: path.read_bytes() for path in (self.config, included, self.system_config)}
        dump = subprocess.CompletedProcess([], 0, "hostname example.invalid\nidentityfile " + str(self.directory / "key") + "\n", "")
        with patch.object(ssh, "run_local", return_value=dump) as run:
            result = ssh.check_snapshot(self.host)
        self.assertRegex(result["snapshot"], r"^[0-9a-f]{64}$")
        self.assertEqual(run.call_count, 1)
        self.assertEqual(run.call_args.args[0][:2], ["ssh", "-G"])
        for path, content in before.items():
            self.assertEqual(path.read_bytes(), content)

    def test_check_snapshot_rejects_dynamic_include_before_ssh_dump(self):
        ssh.config_dispatch("config-update", self.host)
        original = self.config.read_text()
        for pattern in ("/temporary/%n/config", "/temporary/${DSHA_INCLUDE}/config"):
            with self.subTest(pattern=pattern):
                self.config.write_text(f'Include "{pattern}"\n' + original)
                with patch.object(ssh, "run_local") as run:
                    self.assertEqual(ssh.check_snapshot(self.host), {"snapshot": ""})
                    run.assert_not_called()

    def test_check_snapshot_rejects_unexpanded_identity_or_certificate_paths(self):
        ssh.config_dispatch("config-update", self.host)
        for keyword in ("identityfile", "certificatefile"):
            for suffix in ("%C", "${DSHA_KEY}"):
                with self.subTest(keyword=keyword, suffix=suffix):
                    dump = subprocess.CompletedProcess([], 0, f"hostname example.invalid\n{keyword} /temporary/key-{suffix}\n", "")
                    with patch.object(ssh, "run_local", return_value=dump) as run:
                        self.assertEqual(ssh.check_snapshot(self.host), {"snapshot": ""})
                    self.assertEqual(run.call_count, 1)

    def test_check_snapshot_expands_alias_and_port_before_stating_identity(self):
        ssh.config_dispatch("config-update", self.host)
        identity = self.directory / ("key-" + self.host["name"] + "-" + str(self.host["port"]))
        identity.write_bytes(b"temporary identity fixture")
        template = str(self.directory / "key-%n-%p")
        dump = subprocess.CompletedProcess([], 0, "hostname example.invalid\nidentityfile " + template + "\n", "")
        original_revision = ssh.file_revision
        with patch.object(ssh, "run_local", return_value=dump), \
                patch.object(ssh, "file_revision", wraps=original_revision) as revision:
            before = ssh.check_snapshot(self.host)["snapshot"]
            self.assertRegex(before, r"^[0-9a-f]{64}$")
            revision.assert_any_call(str(identity))
            identity.write_bytes(b"replaced temporary identity fixture")
            after = ssh.check_snapshot(self.host)["snapshot"]
        self.assertNotEqual(before, after, "expanded actual key path must participate in invalidation")


if __name__ == "__main__":
    unittest.main(verbosity=2)
