#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
tmp_dir="$(mktemp -d /tmp/dsha-approval-test.XXXXXXXX)"
cleanup() {
  local resolved_tmp
  resolved_tmp="$(realpath -- "${tmp_dir:?}")"
  case "$resolved_tmp" in
    /tmp/dsha-approval-test.*) rm -r -- "$resolved_tmp" ;;
    *) printf 'Refusing unexpected temporary path: %s\n' "$resolved_tmp" >&2 ;;
  esac
}
trap cleanup EXIT

javac -encoding UTF-8 -d "$tmp_dir" \
  "$repo_root/app/src/main/java/com/deepseekharness/app/CommandApprovalSource.java" \
  "$repo_root/app/src/main/java/com/deepseekharness/app/CommandApprovalQueue.java" \
  "$repo_root/app/src/test/java/com/deepseekharness/app/CommandApprovalQueueTest.java"
java -cp "$tmp_dir" com.deepseekharness.app.CommandApprovalQueueTest
