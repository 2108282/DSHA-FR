#!/usr/bin/env python3
"""Generate module script mirrors and terminal guards from top-level scripts/.

Edit the eight base scripts only in scripts/; guard overlay files are extracted
from scripts/start.sh. --check verifies every expected output without writing.
No APK checkout, running service or device deployment is used.
"""
import argparse
from pathlib import Path
import re
import stat

REPO = Path(__file__).resolve().parents[1]
BASE_SCRIPTS = (
    'start.sh', 'stop.sh', 'status.sh', 'term.sh', 'lan-proxy.sh',
    'idle-freezer.sh', 'block-guard.sh', 'storage-guard.sh',
)


def heredoc(text, marker):
    matches = re.findall(r"^cat << '" + re.escape(marker) + r"'[^\n]*\n(.*?)^" + re.escape(marker) + r"$", text, re.M | re.S)
    if len(matches) != 1:
        raise ValueError(f'Expected exactly one {marker} heredoc in scripts/start.sh')
    return matches[0]


def rendered_files(repo=REPO):
    # Read and validate every source before any output is created or repaired.
    outputs = {}
    for name in BASE_SCRIPTS:
        source = repo / 'scripts' / name
        outputs['magisk-module/scripts/' + name] = (source.read_bytes(), stat.S_IMODE(source.stat().st_mode))
    text = outputs['magisk-module/scripts/start.sh'][0].decode('utf-8')
    versions = re.findall(r'^echo ([0-9]+) > "\$DSH_BIN/\.version"$', text, re.M)
    if len(versions) != 1:
        raise ValueError('Expected exactly one guard .version assignment in scripts/start.sh')
    files = {
        'dsh-confirm.sh': heredoc(text, 'CONFIRM_EOF'),
        'dsh-guard-policy.sh': heredoc(text, 'POLICY_EOF'),
        'dsh-guard.sh': heredoc(text, 'GUARD_EOF'),
        'dsh-bin/rm': heredoc(text, 'RM_WRAPPER_EOF'),
        'dsh-bin/find': heredoc(text, 'FIND_WRAPPER_EOF'),
        'dsh-bin/adb': heredoc(text, 'ADB_WRAPPER_EOF'),
        'dsh-bin/.version': versions[0] + '\n',
    }
    loops = re.findall(r"^for C in (.+); do\ncat << 'WRAPPER_EOF'", text, re.M)
    if len(loops) != 1:
        raise ValueError('Expected exactly one generic guard wrapper loop in scripts/start.sh')
    commands = loops[0].split()
    if len(set(commands)) != len(commands) or not commands:
        raise ValueError('Generic guard commands must be nonempty and unique')
    for command in commands:
        if not re.fullmatch(r'[a-zA-Z0-9][a-zA-Z0-9_.-]*', command) or 'dsh-bin/' + command in files:
            raise ValueError(f'Invalid or duplicate generic guard command: {command}')
        files['dsh-bin/' + command] = heredoc(text, 'WRAPPER_EOF')
    for relative, content in files.items():
        mode = 0o644 if relative == 'dsh-bin/.version' else 0o755
        outputs['rootfs-overlay/root/' + relative] = (content.encode('utf-8'), mode)
    return outputs


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--check', action='store_true')
    args = parser.parse_args()
    try:
        files = rendered_files()
    except (OSError, UnicodeError, ValueError) as error:
        parser.exit(1, f'Cannot render script outputs: {error}\n')
    mismatches = []
    for relative, (content, mode) in files.items():
        path = REPO / relative
        content_matches = path.is_file() and path.read_bytes() == content
        mode_matches = path.is_file() and stat.S_IMODE(path.stat().st_mode) == mode
        if args.check:
            if not content_matches:
                mismatches.append(relative)
            elif not mode_matches:
                mismatches.append(relative + ' (mode differs)')
        else:
            if not content_matches:
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(content)
            if not mode_matches:
                path.chmod(mode)
    if mismatches:
        parser.exit(1, 'Generated script outputs differ: ' + ', '.join(mismatches) + '\n')
    print(('Verified' if args.check else 'Rendered') + f' {len(BASE_SCRIPTS)} module script mirrors and {len(files) - len(BASE_SCRIPTS)} terminal guard overlay files')


if __name__ == '__main__':
    main()
