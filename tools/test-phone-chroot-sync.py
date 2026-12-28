#!/usr/bin/env python3
"""校验 PhoneControl/PhoneGuest 的 chroot 同步逻辑：运行时只更新 bridge.json，不覆写 start.sh 生成的 phone.patch.yml。"""
from pathlib import Path
import os
import re
import stat
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
PHONE_CONTROL = ROOT / 'app/src/main/java/com/deepseekharness/app/phone/PhoneControl.kt'
PHONE_GUEST = ROOT / 'app/src/main/java/com/deepseekharness/app/phone/PhoneGuest.kt'
SHELL_QUOTE = ROOT / 'app/src/main/java/com/deepseekharness/app/util/ShellQuote.java'


def shell_quote(value: str) -> str:
    return "'" + value.replace("'", "'\\''") + "'"


def extract_chroot_sync_body(guest_src: str) -> str:
    m = re.search(
        r'fun chrootSyncCommand\([\s\S]*?\): String \{([\s\S]*?)\n    \}',
        guest_src,
    )
    assert m, 'missing PhoneGuest.chrootSyncCommand()'
    return m.group(1)


def extract_return_template(branch_code: str) -> str:
    ret_idx = branch_code.find('return ')
    assert ret_idx >= 0, f'missing return statement in branch: {branch_code}'
    ret_expr = branch_code[ret_idx:]
    parts = re.findall(r'"((?:[^"\\]|\\.)*)"', ret_expr)
    assert parts, f'failed to extract string literal parts from: {ret_expr}'
    return ''.join(parts)


def render_command(guest_src: str, enabled: bool, src_dir: str | None, root_dir: str, run_dir: str) -> str:
    body = extract_chroot_sync_body(guest_src)
    split = body.split('if (!enabled || srcDir.isNullOrEmpty()) {')
    assert len(split) == 2, 'unexpected branch structure in chrootSyncCommand'
    disabled_block, enabled_block = split[1].split('}', 1)
    template = extract_return_template(disabled_block if (not enabled or not src_dir) else enabled_block)
    vars_map = {
        '$qRun': shell_quote(run_dir),
        '$qDisabled': shell_quote(f'{run_dir}/phone_control_disabled'),
        '$qEnabled': shell_quote(f'{run_dir}/phone_control_enabled'),
        '$qStateDir': shell_quote(f'{root_dir}/var/lib/dsh-app/phone'),
        '$qBridgeDst': shell_quote(f'{root_dir}/var/lib/dsh-app/phone/bridge.json'),
        '$qBridgeTmp': shell_quote(f'{root_dir}/var/lib/dsh-app/phone/.bridge.json.tmp'),
        '$qGuestDir': shell_quote(f'{root_dir}/opt/dsh-app/phone'),
        '$qRelaySrc': shell_quote(f'{src_dir}/relay.cjs') if src_dir else "''",
        '$qRelayDst': shell_quote(f'{root_dir}/opt/dsh-app/phone/relay.cjs'),
        '$qPatchSrc': shell_quote(f'{src_dir}/phone.patch.yml') if src_dir else "''",
        '$qPatchDst': shell_quote(f'{root_dir}/opt/dsh-app/phone/phone.patch.yml'),
        '$qBridgeSrc': shell_quote(f'{src_dir}/bridge.json') if src_dir else "''",
    }
    cmd = template
    for key, val in vars_map.items():
        cmd = cmd.replace(key, val)
    assert '$' not in cmd, f'unresolved Kotlin template variable in command: {cmd}'
    return cmd


def run_sh(cmd: str) -> None:
    syntax = subprocess.run(['/bin/sh', '-n', '-c', cmd], capture_output=True, text=True)
    assert syntax.returncode == 0, f'POSIX sh syntax error: {syntax.stderr}\ncmd={cmd}'
    proc = subprocess.run(['/bin/sh', '-c', cmd], capture_output=True, text=True)
    assert proc.returncode == 0, f'command failed ({proc.returncode}): {proc.stdout}{proc.stderr}\ncmd={cmd}'


def main() -> None:
    control_src = PHONE_CONTROL.read_text(encoding='utf-8')
    guest_src = PHONE_GUEST.read_text(encoding='utf-8')
    quote_src = SHELL_QUOTE.read_text(encoding='utf-8')

    # 1. 静态契约：PhoneControl.syncChrootState 必须委托给 PhoneGuest.chrootSyncCommand，禁止硬编码覆写。
    assert 'PhoneGuest.chrootSyncCommand(enabled && ep != null, localDir.absolutePath)' in control_src
    assert 'cp -f \'$srcDir/phone.patch.yml\'' not in control_src
    assert 'cp -f \'$srcDir/relay.cjs\'' not in control_src
    assert 'ShellQuote.arg(' in guest_src
    assert "v.replace(\"'\", \"'\\\\''\")" in quote_src

    with tempfile.TemporaryDirectory(prefix='dsha-phone-sync-') as tmp:
        base = Path(tmp)
        local_dir = base / "app files/phone's"
        root_dir = base / 'rootfs'
        run_dir = base / 'run'
        local_dir.mkdir(parents=True)

        (local_dir / 'bridge.json').write_text('{"v":1,"token":"tok-1"}\n', encoding='utf-8')
        (local_dir / 'relay.cjs').write_text('// apk relay\n', encoding='utf-8')
        (local_dir / 'phone.patch.yml').write_text('# apk eager fallback\n', encoding='utf-8')

        # 2. 已有 start.sh 生成的 on-demand patch 与 relay.cjs 时，同步不得修改内容或 mtime（避免触发 DSH HMR）。
        guest_dir = root_dir / 'opt/dsh-app/phone'
        guest_dir.mkdir(parents=True)
        patch_dst = guest_dir / 'phone.patch.yml'
        relay_dst = guest_dir / 'relay.cjs'
        on_demand = '- insert:\n    - id: dsh-app-phone\n      config:\n        toolLoading: on-demand\n'
        start_relay = '// start.sh relay\n'
        patch_dst.write_text(on_demand, encoding='utf-8')
        relay_dst.write_text(start_relay, encoding='utf-8')
        fixed_ns = 1_700_000_000_123_456_789
        os.utime(patch_dst, ns=(fixed_ns, fixed_ns))
        os.utime(relay_dst, ns=(fixed_ns, fixed_ns))
        before_patch_mtime = patch_dst.stat().st_mtime_ns
        before_relay_mtime = relay_dst.stat().st_mtime_ns

        run_dir.mkdir(parents=True)
        (run_dir / 'phone_control_disabled').write_text('1\n', encoding='utf-8')

        cmd_enable = render_command(guest_src, True, str(local_dir), str(root_dir), str(run_dir))
        run_sh(cmd_enable)

        assert patch_dst.read_text(encoding='utf-8') == on_demand
        assert relay_dst.read_text(encoding='utf-8') == start_relay
        assert patch_dst.stat().st_mtime_ns == before_patch_mtime, 'phone.patch.yml mtime changed (would trigger HMR!)'
        assert relay_dst.stat().st_mtime_ns == before_relay_mtime, 'relay.cjs mtime changed'

        bridge_dst = root_dir / 'var/lib/dsh-app/phone/bridge.json'
        assert bridge_dst.read_text(encoding='utf-8') == '{"v":1,"token":"tok-1"}\n'
        assert stat.S_IMODE(bridge_dst.stat().st_mode) == 0o600
        assert stat.S_IMODE(bridge_dst.parent.stat().st_mode) == 0o700
        assert not (bridge_dst.parent / '.bridge.json.tmp').exists()
        assert not (run_dir / 'phone_control_disabled').exists()
        assert (run_dir / 'phone_control_enabled').read_text(encoding='utf-8').strip() == '1'

        # 3. 缺失或 0 字节时自动兜底写入并设置 0644。
        patch_dst.write_text('', encoding='utf-8')
        relay_dst.unlink()
        (local_dir / 'bridge.json').write_text('{"v":1,"token":"tok-2"}\n', encoding='utf-8')
        run_sh(cmd_enable)
        assert patch_dst.read_text(encoding='utf-8') == '# apk eager fallback\n'
        assert relay_dst.read_text(encoding='utf-8') == '// apk relay\n'
        assert stat.S_IMODE(patch_dst.stat().st_mode) == 0o644
        assert stat.S_IMODE(relay_dst.stat().st_mode) == 0o644
        assert bridge_dst.read_text(encoding='utf-8') == '{"v":1,"token":"tok-2"}\n'

        # 4. 禁用时写 disabled 标记、删除 enabled 与 bridge.json，不改动 phone.patch.yml。
        patch_dst.write_text(on_demand, encoding='utf-8')
        os.utime(patch_dst, ns=(fixed_ns, fixed_ns))
        cmd_disable = render_command(guest_src, False, None, str(root_dir), str(run_dir))
        run_sh(cmd_disable)
        assert (run_dir / 'phone_control_disabled').read_text(encoding='utf-8').strip() == '1'
        assert not (run_dir / 'phone_control_enabled').exists()
        assert not bridge_dst.exists()
        assert patch_dst.read_text(encoding='utf-8') == on_demand
        assert patch_dst.stat().st_mtime_ns == before_patch_mtime

        # 5. bridge.json 源缺失时必须返回非零退出码，且不遗留临时文件。
        (local_dir / 'bridge.json').unlink()
        failed = subprocess.run(['/bin/sh', '-c', cmd_enable], capture_output=True, text=True)
        assert failed.returncode != 0, 'expected non-zero exit when bridge.json source is missing'
        assert not (bridge_dst.parent / '.bridge.json.tmp').exists()

    print('PASS PhoneGuest.chrootSyncCommand 静态契约、按需配置保留、mtime 零扰动与原子同步测试通过')


if __name__ == '__main__':
    main()
