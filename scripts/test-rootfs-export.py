#!/usr/bin/env python3
"""Regression checks for the public exporter; uses only an isolated tar fixture."""
import json
import pathlib
import subprocess
import tempfile
import unittest

EXPORTER = pathlib.Path(__file__).resolve().parents[1] / 'tools/export-rootfs.sh'
SOURCE = EXPORTER.read_text()


class PublicRootfsExportTest(unittest.TestCase):
    def test_clean_excludes_secrets_and_local_extras_but_keeps_runtime(self):
        # Run the actual array and CLI loop with empty, fixture-independent inputs.
        section = SOURCE[SOURCE.index('    CLEAN_EXCLUDES=('):].split('\n    mkdir -p', 1)[0]
        script = 'BASE_EXCLUDES=(); SYMLINK_EXCLUDES=(); SKILL_EXCLUDES=(); PYTHON_EXCLUDES=()\n'
        script += section + '\nprintf "%s\\n" "${CLEAN_EXCLUDES[@]}"'
        excludes = subprocess.check_output(['bash', '-eu', '-c', script], text=True).splitlines()
        excluded = [
            'root/.git-credentials', 'root/.git-credentials.backup',
            'root/.claude.json', 'root/.claude/credentials.json',
            'root/.dsh/mobile-access/tls/ca-key.pem',
            'root/.dsh/mobile-access/devices.json',
            'root/.dsh/.credentials.yaml', 'root/.dsh/.bridge_token',
            'root/.dsh/.auth_url', 'root/.dsh/.launch_token',
            'root/.dsh/freezer-v1/plan', 'root/.dsh/freezer-v1/state',
            'root/.dsh/.lan_native_pid', 'root/.dsh/.lan_public_host', 'root/.dsh/.lan_public_pid',
            'root/.dsh/app.uid', 'root/.dsh/prompt-custom.json',
            'root/.dsh/profiles/web/pnpm-lock.yaml',
            'root/.dsh/profiles/headless/.plugin-manager/logs/pnpm.log',
            'root/.dsh/profiles/sdk/.npmrc',
            'root/dsh-classic-chat/package.json',
            'root/dsh-classic-chat-installed',
            'usr/local/lib/node_modules/dsh-classic-chat/package.json',
            'root/.dsh/plugin-src/dsh-classic-chat/lib/index.js',
            'root/.dsh/plugin-upload-demo.bin',
            'root/.dsh/maintenance/backup/config.yml',
            'root/.dsh/maintenance-backups/deploy/config.yml',
            'root/.dsh/backups/approval/config.yml',
            'root/.dsh/browser-hub-data/history.json',
            'root/.dsh/better-sidebar-data/clues/private.json',
            'root/.dsh/state/environment-ssh/connection.json',
            'root/.dsh/.dsh-mobile-lite/session/prefs.json',
            'root/.dsh/AGENTS.md.bak',
            'root/.dsh/plugin-archives/private.tgz',
            'root/.dsh/plugin-retired/private/package.json',
            'root/.dsh/plugin-transactions/install/journal.json',
            'root/.android/debug.keystore',
            'root/.android/analytics.settings',
            'root/.guard-rm-test/t2.txt',
            'root/.dsh/skill-backups/private/SKILL.md',
            'root/.dsh/fujiang-skills/private/SKILL.md',
            'root/.dsh/speech-to-text/sensevoice/model.onnx',
            'root/.dsh/planners-form/state/user.json',
            'root/.dsh/planners-form/state.json',
            'root/obscura/v0.2.6/obscura',
            'usr/local/n/versions/node/24.22.3/bin/node',
            'usr/local/include/node/node.h', 'usr/include/nodejs/src/node.h',
            'usr/include/node/v8.h', 'usr/local/share/doc/node/gdbinit',
            'root/.node-gyp/cache', 'root/.nvm/nvm.sh',
            'root/.dsh/profiles/node_modules/typescript',
            'usr/local/lib/node_modules/@esbuild/linux-arm64/bin/esbuild',
            'usr/local/lib/node_modules/.package-lock.json',
            'root/workspaces/project/private.txt',
        ]
        for tool in ('tsc', 'tsserver', 'esbuild', 'node-gyp', 'n', 'corepack'):
            excluded.extend(['usr/local/bin/' + tool, 'usr/local/lib/node_modules/.bin/' + tool])
        for package in ('typescript', 'esbuild', 'node-gyp', 'n', 'corepack'):
            excluded.append('usr/local/lib/node_modules/' + package + '/package.json')
        preserved = [
            'usr/local/bin/node',
            'usr/local/bin/pnpm', 'usr/local/bin/npm', 'usr/local/bin/npx',
            'usr/local/lib/node_modules/npm/node_modules/node-gyp/bin/node-gyp.js',
            'usr/local/lib/dsha-pnpm/bin/pnpm.cjs',
            'usr/local/lib/node_modules/@deepseek-ai/dsh/node_modules/@types/node/index.d.ts',
            'usr/local/lib/node_modules/@deepseek-ai/dsh/package.json',
            'usr/local/lib/node_modules/rea-agents/package.json',
            'root/.dsh/node_modules/runtime/index.js',
            'root/.dsh/profiles/node_modules/runtime/index.js',
            'root/.dsh/planners-form/lib/index.js',
            'root/dsha-device-shell-guide/lib/index.js',
            'root/dsha-status-overlay/lib/index.js',
            'root/dsha-task-notifier/lib/index.js',
            'root/dsh-mobile-lite/lib/client.js',
            'root/dsh-quickchat-gesture/lib/client.js',
            'root/.dsh/dsha-lan-proxy.js', 'root/.dsh/dsha-lan-config.js',
            'root/.dsh/dsha-lan-runtime.js', 'root/.dsh/dsha-lan.patch.yml',
            'opt/jadx/lib/jadx.jar',
            'usr/lib/jvm/java-21-openjdk-arm64/lib/modules',
        ]
        with tempfile.TemporaryDirectory(prefix='dsha-export-test-') as temp:
            root = pathlib.Path(temp) / 'fixture'
            root.mkdir()
            for name in excluded + preserved:
                f = root / name
                f.parent.mkdir(parents=True, exist_ok=True)
                f.write_text('fixture')
            archive = pathlib.Path(temp) / 'fixture.tar'
            subprocess.run(['tar', '-cf', str(archive), *excludes, '-C', str(root), '.'], check=True)
            members = set(subprocess.check_output(['tar', '-tf', str(archive)], text=True).splitlines())
            for name in excluded:
                self.assertNotIn('./' + name, members, name)
            for name in preserved:
                self.assertIn('./' + name, members, name)

    def test_clean_profile_registers_exactly_five_builtins(self):
        raw = SOURCE.split("<< 'EOF_PKG'\n", 1)[1].split('\nEOF_PKG', 1)[0]
        pkg = json.loads(raw)
        expected = {'dsh-device-shell-guide', 'dsh-task-notifier', 'dsh-status-overlay',
                    'dsh-mobile-lite', 'dsh-quickchat-gesture'}
        self.assertEqual(set(pkg['dependencies']), expected)
        self.assertEqual(set(pkg['dsh']['profile']['bundles']),
                         expected | {'@deepseek-ai/dsh-base', '@deepseek-ai/dsh-web-app'})
        self.assertNotIn('classic-chat', raw)

    def test_links_into_excluded_profile_modules_are_filtered(self):
        condition = next(line.strip() for line in SOURCE.splitlines()
                         if line.strip().startswith('if [[ "$target" == *"plugin-src"* ]]'))
        with tempfile.TemporaryDirectory(prefix='dsha-export-links-') as temp:
            existing = pathlib.Path(temp) / 'existing'
            existing.write_text('fixture')
            link = pathlib.Path(temp) / 'link'
            link.symlink_to(existing)
            for target, expected in [
                ('/root/.dsh/profiles/web/node_modules/dsh-ops', 'excluded'),
                ('/root/.dsh/plugin-src/dsh-classic-chat', 'excluded'),
                ('/root/dsh-mobile-lite', 'kept'),
                ('/usr/local/lib/node_modules/@deepseek-ai/dsh', 'kept'),
            ]:
                script = 'target="$1"; link_entry="$2"; ' + condition + \
                         ' printf excluded; else printf kept; fi'
                value = subprocess.check_output(['bash', '-c', script, 'fixture', target, str(link)], text=True)
                self.assertEqual(value, expected, target)

    def test_smooth_stream_injection_keeps_distribution_and_links(self):
        script = SOURCE.split("<<'PY_SMOOTH'\n", 1)[1].split('\nPY_SMOOTH', 1)[0]
        with tempfile.TemporaryDirectory(prefix='dsha-export-smooth-') as temp:
            source = pathlib.Path(temp) / 'source'
            stage = pathlib.Path(temp) / 'stage'
            source.mkdir()
            (source / 'package.json').write_text(json.dumps({
                'name': 'dsh-smooth-stream', 'version': '0.12.2',
                'files': ['lib/**/*.js', 'cordis.patch.yml', 'LICENSE'],
            }))
            for name in ['lib/index.js', 'lib/client.js', 'lib/nested/chunk.js',
                         'cordis.patch.yml', 'LICENSE', 'node_modules/private/key',
                         'tests/private.txt']:
                item = source / name
                item.parent.mkdir(parents=True, exist_ok=True)
                item.write_text('fixture')
            profile = stage / 'root/.dsh/profiles/web/package.json'
            profile.parent.mkdir(parents=True)
            profile.write_text(json.dumps({'dependencies': {}, 'dsh': {'profile': {'bundles': []}}}))
            script = script.replace("pathlib.Path('/root/.dsh/profiles/web/node_modules/dsh-smooth-stream')",
                                    'pathlib.Path(' + repr(str(source)) + ')')
            subprocess.run(['python3', '-c', script, str(stage)], check=True, capture_output=True)
            target = stage / 'root/dsh-smooth-stream'
            for name in ['lib/index.js', 'lib/client.js', 'lib/nested/chunk.js', 'LICENSE']:
                self.assertTrue((target / name).is_file(), name)
            self.assertFalse((target / 'tests').exists())
            self.assertFalse((target / 'node_modules/private').exists())
            self.assertTrue((target / 'node_modules/@deepseek-ai/schemastery').is_symlink())
            self.assertEqual(json.loads(profile.read_text())['dependencies']['dsh-smooth-stream'],
                             'link:/root/dsh-smooth-stream')

    def test_script_syntax_and_guarded_cleanup(self):
        subprocess.run(['bash', '-n', str(EXPORTER)], check=True)
        self.assertIn('mktemp -d /tmp/dsha_export_stage.', SOURCE)
        self.assertIn('resolved="$(realpath -- "$STAGE_DIR")"', SOURCE)
        self.assertNotIn('shutil.rmtree', SOURCE)


if __name__ == '__main__':
    unittest.main()
