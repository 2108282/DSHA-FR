#!/usr/bin/env python3
"""Inert localhost tests for the dsh-confirm FIFO clients (no Android/service calls)."""
from __future__ import annotations

import http.server
import os
import pathlib
import shutil
import signal
import socketserver
import subprocess
import tempfile
import threading
import urllib.parse

REPO = pathlib.Path(__file__).resolve().parents[1]
CLIENT = REPO / "rootfs-overlay/root/dsh-confirm.sh"
STARTS = [
    REPO / "scripts/start.sh",
    REPO / "magisk-module/scripts/start.sh",
]
OWNER = {
    "root_session_id": "root-å 1&=\"",
    "session_id": "session-中/2",
    "conversation_title": "对话 + 标题\"&",
    "agent_title": "代理=甲",
}
COMMAND = "printf '中文 &= \"quoted\"'"
TOKEN = "inert-test-token"


class HarnessHandler(http.server.BaseHTTPRequestHandler):
    scenario = ""
    calls: list[tuple[str, dict[str, list[str]], str]] = []
    statuses = 0
    submit_event: threading.Event
    status_event: threading.Event

    def log_message(self, *_args):
        pass

    def do_GET(self):
        parsed = urllib.parse.urlsplit(self.path)
        query = urllib.parse.parse_qs(parsed.query, keep_blank_values=True)
        self.calls.append((parsed.path, query, self.headers.get("X-Token", "")))
        if self.headers.get("X-Token") != TOKEN:
            self.send_response(401)
            self.end_headers()
            return
        if parsed.path == "/confirm/submit":
            self.submit_event.set()
            if self.scenario == "legacy_yes":
                self._json('{"result":"YES"}')
            elif self.scenario == "retry_same_id" and len([c for c in self.calls if c[0] == parsed.path]) == 1:
                self.send_response(503)
                self.end_headers()
            elif self.scenario == "auto_yes":
                self._json('{"protocol":2,"result":"YES"}')
            elif self.scenario == "no":
                self._json('{"protocol":2,"result":"SHOWING"}')
            else:
                self._json('{"protocol":2,"result":"QUEUED"}')
            return
        if parsed.path == "/confirm/status":
            type(self).statuses += 1
            self.status_event.set()
            if self.scenario == "no":
                self._json('{"protocol":2,"result":"NO"}')
            elif self.scenario == "timeout_network":
                self.send_response(503)
                self.end_headers()
            elif self.scenario in ("queue", "retry_same_id"):
                state = "SHOWING" if self.statuses == 1 else "YES"
                self._json('{"protocol":2,"result":"%s"}' % state)
            else:
                self._json('{"protocol":2,"result":"SHOWING"}')
            return
        if parsed.path == "/confirm/cancel":
            self._json('{"protocol":2,"result":"CANCELLED"}')
            return
        self.send_response(404)
        self.end_headers()

    def _json(self, body: str):
        raw = body.encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


def start_server(scenario: str):
    class Server(socketserver.ThreadingMixIn, http.server.HTTPServer):
        daemon_threads = True
        allow_reuse_address = True

    Handler = type("ScenarioHandler", (HarnessHandler,), {})
    Handler.scenario = scenario
    Handler.calls = []
    Handler.statuses = 0
    Handler.submit_event = threading.Event()
    Handler.status_event = threading.Event()
    server = Server(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server, Handler, thread


def extracted_client(temp: pathlib.Path, port: int) -> pathlib.Path:
    content = CLIENT.read_text(encoding="utf-8")
    content = content.replace("127.0.0.1:3095", "127.0.0.1:%d" % port)
    content = content.replace("port:3095", "port:%d" % port)
    content = content.replace("/root/.dsh/.bridge_token", str(temp / "bridge-token"))
    assert port != 3095, "tests must never use the live bridge"
    assert "127.0.0.1:3095" not in content and "port:3095" not in content
    assert "/root/.dsh/.bridge_token" not in content
    path = temp / "dsh-confirm.sh"
    path.write_text(content, encoding="utf-8")
    path.chmod(0o755)
    (temp / "bridge-token").write_text(TOKEN, encoding="utf-8")
    return path


def run_case(client_kind: str, scenario: str, *, signal_cancel=False, owner=OWNER):
    server, handler, thread = start_server(scenario)
    try:
        with tempfile.TemporaryDirectory(prefix="dsh-confirm-test-") as temp_name:
            temp = pathlib.Path(temp_name)
            script = extracted_client(temp, server.server_address[1])
            env = os.environ.copy()
            env.update({
                "BASH_ENV": "",
                "ENV": "",
                "PYTHONDONTWRITEBYTECODE": "1",
                "DSH_CONFIRM_HTTP_CLIENT": client_kind,
                "DSH_APPROVAL_ROOT_SESSION_ID": owner["root_session_id"],
                "DSH_SESSION_ID": owner["session_id"],
                "DSH_APPROVAL_CONVERSATION_TITLE": owner["conversation_title"],
                "DSH_APPROVAL_AGENT_TITLE": owner["agent_title"],
                "DSH_CONFIRM_TIMEOUT_SECONDS": "3",
                "DSH_CONFIRM_POLL_INTERVAL": "1",
            })
            proc = subprocess.Popen(["/bin/bash", "--noprofile", "--norc", str(script), "--force", COMMAND], env=env,
                                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
            try:
                if signal_cancel:
                    assert handler.status_event.wait(5), "client never polled status"
                    proc.send_signal(signal.SIGTERM)
                stdout, stderr = proc.communicate(timeout=8)
                calls = list(handler.calls)
            finally:
                if proc.poll() is None:
                    proc.kill()  # Only the subprocess created above, never a service.
                    proc.communicate(timeout=8)
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=2)
    return proc.returncode, stdout, stderr, calls, handler


def one(calls, path):
    return [call for call in calls if call[0] == path]


def check_common(calls, owner=OWNER):
    submits = one(calls, "/confirm/submit")
    assert submits, "missing submit request"
    for path, query, token in calls:
        assert token == TOKEN, "missing X-Token"
        for key in ("root_session_id", "session_id"):
            assert query.get(key) == [owner[key]], "owner field %s lost or changed: %r" % (key, query)
        if path == "/confirm/submit":
            for key in ("conversation_title", "agent_title"):
                assert query.get(key) == [owner[key]], "title field %s lost or changed: %r" % (key, query)
    ids = [c[1].get("request_id") for c in calls]
    assert all(i and len(i[0]) >= 24 for i in ids), "invalid request id"
    assert len({i[0] for i in ids}) == 1, "request id changed across transactions"
    for _, query, _ in submits:
        assert query.get("cmd") == [COMMAND], "command URL encoding changed content"
        assert query.get("force") == ["1"], "force field missing"


def main():
    kinds = ["curl", "python3", "node"]
    missing = [kind for kind in kinds if not shutil.which(kind)]
    if missing:
        raise SystemExit("required local clients missing: " + ", ".join(missing))

    for kind in kinds:
        code, _, err, calls, _ = run_case(kind, "queue")
        assert code == 0, (kind, err)
        assert len(one(calls, "/confirm/status")) == 2, (kind, calls)
        check_common(calls)

        code, _, err, calls, _ = run_case(kind, "no")
        assert code != 0 and "拒绝" in err, (kind, code, err)
        assert len(one(calls, "/confirm/status")) == 1, (kind, calls)
        check_common(calls)

        code, _, err, calls, _ = run_case(kind, "auto_yes")
        assert code == 0, (kind, err)
        assert not one(calls, "/confirm/status"), (kind, calls)
        check_common(calls)

        empty_owner = {key: "" for key in OWNER}
        code, _, err, calls, _ = run_case(kind, "auto_yes", owner=empty_owner)
        assert code == 0, (kind, err)
        check_common(calls, owner=empty_owner)

        code, _, err, calls, _ = run_case(kind, "retry_same_id")
        assert code == 0, (kind, err)
        assert len(one(calls, "/confirm/submit")) == 2, (kind, calls)
        check_common(calls)

        code, _, err, calls, _ = run_case(kind, "legacy_yes")
        assert code != 0 and "protocol:2" in err, (kind, code, err)
        assert len(one(calls, "/confirm/submit")) == 1, (kind, calls)
        assert one(calls, "/confirm/cancel"), (kind, calls)
        check_common(calls)

        code, _, _, calls, _ = run_case(kind, "queue", signal_cancel=True)
        assert code != 0 and one(calls, "/confirm/cancel"), (kind, code, calls)
        check_common(calls)

        code, _, err, calls, _ = run_case(kind, "timeout_network")
        assert code != 0 and "超时" in err, (kind, code, err)
        assert len(one(calls, "/confirm/submit")) == 1, (kind, calls)
        assert len(one(calls, "/confirm/status")) >= 1, (kind, calls)
        assert one(calls, "/confirm/cancel"), (kind, calls)
        check_common(calls)

    # Only backend materialized clients are relevant; no APK checkout is needed.
    installed = CLIENT.read_text(encoding="utf-8")
    paths = STARTS
    for path in paths:
        text = path.read_text(encoding="utf-8")
        marker = "cat << 'CONFIRM_EOF'"
        delimiter = "CONFIRM_EOF"
        start = text.index(marker)
        body_start = text.index("\n", start) + 1
        end = text.index("\n" + delimiter, body_start)
        generated = text[body_start:end]
        assert generated.rstrip("\n") == installed.rstrip("\n"), "generated client out of sync: " + str(path)
    print("PASS: FIFO shell clients (curl/python3/node), errors, cancel, idempotency, auth, protocol guard, templates")


if __name__ == "__main__":
    main()
