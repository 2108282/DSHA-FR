#!/usr/bin/env python3
"""验证冻结日志读/定位/存在性检查/模拟删除夹具及纯 Java 路径解析，不调用设备 su。"""
import json
from pathlib import Path
import re
import subprocess
import tempfile

REPO = Path(__file__).resolve().parents[1]
SOURCE = REPO / 'app/src/main/java/com/deepseekharness/app/core/FreezeLogRepository.java'
LITERAL = r'"(?:\\.|[^"\\])*"'


def strings(expression):
    tokens = re.findall(LITERAL, expression)
    residue = re.sub(LITERAL, '', expression).replace('+', '').strip()
    assert not residue, residue
    return ''.join(json.loads(token) for token in tokens)


def log_commands():
    text = SOURCE.read_text()
    selection = strings(text.split('private static final String SELECT_LOG =', 1)[1].split(';\n', 1)[0])
    commands = {}
    for mode in ('read', 'clear', 'location', 'locationInfo', 'delete'):
        body = text.split('static String ' + mode + 'Command()', 1)[1].split('\n    }', 1)[0]
        expression = body.split('return ', 1)[1].rstrip().removesuffix(';')
        expression = expression.replace('SELECT_LOG', json.dumps(selection)).replace('MAX_LOG_BYTES', '"65536"')
        commands[mode] = strings(expression)
    return commands


def run_parse_location_info_java():
    with tempfile.TemporaryDirectory(prefix='freeze-log-locparse-') as directory:
        test = Path(directory) / 'CheckLocationParse.java'
        test.write_text(r'''
package com.deepseekharness.app.core;

import java.io.IOException;

public class CheckLocationParse {
    private static void expectFail(String raw) {
        try {
            FreezeLogRepository.parseLocationInfo(raw);
            throw new AssertionError("expected failure for: " + raw);
        } catch (IOException expected) {
            // ok
        }
    }

    public static void main(String[] args) throws Exception {
        FreezeLogRepository.LocationInfo p1 = FreezeLogRepository.parseLocationInfo("1\n" + FreezeLogRepository.PATH);
        assert p1.path.equals(FreezeLogRepository.PATH) && p1.exists;
        FreezeLogRepository.LocationInfo p0 = FreezeLogRepository.parseLocationInfo("0\n" + FreezeLogRepository.PATH);
        assert p0.path.equals(FreezeLogRepository.PATH) && !p0.exists;
        FreezeLogRepository.LocationInfo f1 = FreezeLogRepository.parseLocationInfo("1\n" + FreezeLogRepository.FALLBACK_PATH);
        assert f1.path.equals(FreezeLogRepository.FALLBACK_PATH) && f1.exists;
        FreezeLogRepository.LocationInfo f0 = FreezeLogRepository.parseLocationInfo("0\n" + FreezeLogRepository.FALLBACK_PATH);
        assert f0.path.equals(FreezeLogRepository.FALLBACK_PATH) && !f0.exists;
        expectFail(null);
        expectFail("");
        expectFail("2\n" + FreezeLogRepository.PATH);
        expectFail("1:" + FreezeLogRepository.PATH);
        expectFail("1\n/data/adb/dsha/run/evil.log");
        expectFail("0\n" + FreezeLogRepository.PATH + "\n");
        System.out.println("PASS FreezeLogRepository.parseLocationInfo 存在/缺失与异常输出校验");
    }
}
''', encoding='utf-8')
        subprocess.run(['javac', '--release', '17', '-encoding', 'UTF-8', '-d', directory,
                        str(SOURCE), str(test)], check=True)
        subprocess.run(['java', '-ea', '-cp', directory, 'com.deepseekharness.app.core.CheckLocationParse'], check=True)


def main():
    commands = log_commands()
    # 仅运行目标选择逻辑。不要在开发机执行宿主 rm，避免触发设备命令确认。
    delete_suffix = 'rm -f -- "$LOG"'
    assert commands['delete'].endswith(delete_suffix)
    commands['delete'] = commands['delete'].removesuffix(delete_suffix) + '''mock_delete() {
        printf '%s' "$1";
    }; mock_delete "$LOG"'''
    with tempfile.TemporaryDirectory(prefix='dsha-freeze-log-test-') as directory:
        root = Path(directory).resolve()
        primary = root / 'run/idle-freezer.log'
        fallback = root / 'rootfs/root/.dsh/idle-freezer.log'
        primary.parent.mkdir()
        fallback.parent.mkdir(parents=True)

        def shell(mode, ok=True):
            command = commands[mode].replace('/data/adb/dsha', str(root))
            assert 'rm -' not in command and '/data/adb/dsha' not in command
            result = subprocess.run(['sh', '-c', command], capture_output=True)
            assert (result.returncode == 0) == ok, result.stderr
            if mode == 'delete' and ok:
                # 只模拟已解析到两个已知临时文件的操作；异常输出不作为文件名使用。
                target = Path(result.stdout.decode())
                if target not in (primary, fallback) or target.is_symlink() or target.resolve() != target:
                    raise AssertionError('unexpected fixture target')
                target.unlink(missing_ok=True)
            return result

        assert shell('read').stdout.decode() == '暂无冻结日志'
        assert shell('location').stdout.decode() == str(primary)
        assert shell('locationInfo').stdout.decode() == '0\n' + str(primary)
        shell('delete')
        fallback.write_text('回退日志\n')
        assert shell('read').stdout.decode() == '回退日志\n'
        assert shell('location').stdout.decode() == str(fallback)
        assert shell('locationInfo').stdout.decode() == '1\n' + str(fallback)
        shell('delete')
        assert not fallback.exists()
        assert shell('locationInfo').stdout.decode() == '0\n' + str(primary)
        primary.write_bytes(b'a' * 70000 + b'LATEST\n')
        assert len(shell('read').stdout) == 65536
        assert shell('read').stdout.endswith(b'LATEST\n')
        assert shell('locationInfo').stdout.decode() == '1\n' + str(primary)
        shell('clear')
        assert primary.read_bytes() == b''
        shell('delete')
        assert not primary.exists()

        fallback.write_text('软链接日志\n')
        primary.symlink_to(fallback)
        assert shell('location').stdout.decode() == str(fallback)
        assert shell('locationInfo').stdout.decode() == '1\n' + str(fallback)
        shell('delete')
        assert primary.is_symlink() and not fallback.exists()
        assert shell('locationInfo').stdout.decode() == '0\n' + str(fallback)
        # 守护的 >> 会沿保留的软链接重建实际日志。
        with primary.open('a') as stream:
            stream.write('再次追加\n')
        assert fallback.read_text() == '再次追加\n'
        assert shell('locationInfo').stdout.decode() == '1\n' + str(fallback)
        shell('delete')
        shell('delete')  # 缺失日志允许重复删除。
        primary.unlink()  # exact temporary fixture
        victim = root / 'do-not-touch'
        victim.write_text('keep')
        primary.symlink_to(victim)
        for mode in ('read', 'clear', 'location', 'locationInfo', 'delete'):
            shell(mode, ok=False)
        assert victim.read_text() == 'keep'
        primary.unlink()  # exact temporary fixture
        primary.mkdir()
        shell('delete', ok=False)
        primary.rmdir()
        primary.parent.rmdir()
        # 父目录缺失时必须失败报错，不得误报为文件缺失。
        shell('locationInfo', ok=False)
        print('PASS 日志主/回退/软链接定位、存在性标记、64KiB读取、模拟删除、保留软链接、目录缺失报错与异常目标拒绝')

    run_parse_location_info_java()

    helper = (REPO / 'app/src/main/java/com/deepseekharness/app/util/RootFileLocation.java').read_text()
    assert 'StrictMode.setVmPolicy(previous)' in helper and 'finally {' in helper
    assert 'Uri.fromFile(new File(absoluteFile)), "*/*"' in helper
    assert 'resource/folder' not in helper
    assert 'am start -a android.intent.action.VIEW -d ' in helper
    assert 'ShellQuote.arg("file://" + absoluteFile)' in helper
    assert 'openWithRoot(File cacheDir' in helper
    presenter = (REPO / 'app/src/main/java/com/deepseekharness/app/ui/contract/ConfigPresenter.java').read_text()
    log_action = presenter.split('private void accessFreezeLog(', 1)[1].split('public void onOpenFreezeWhitelistLocation()', 1)[0]
    assert 'RootFileLocation.openWithRoot(' not in log_action
    assert 'callback.onOpenFreezeLocation(result.path, result.exists)' in log_action
    assert presenter.count('RootFileLocation.openWithRoot(') == 1  # whitelist only
    fragment = (REPO / 'app/src/main/java/com/deepseekharness/app/ui/ConfigFragment.java').read_text()
    assert 'message.setTextIsSelectable(true)' in fragment and 'message.setText(path + detail)' in fragment
    assert 'if (whitelist && com.deepseekharness.app.util.RootFileLocation.open(' in fragment
    assert '当前日志文件尚未生成（或已被删除）' in fragment
    assert 'boolean allowExternalOpen = !whitelist && exists;' in fragment
    assert 'ClipData.newPlainText("文件路径", path)' in fragment
    assert 'FileProvider' not in helper and '.exists()' not in helper
    assert 'return false;' in helper and 'isSupported(absoluteFile)' in helper
    print('PASS Root定位与缺失日志提示契约检查通过')


if __name__ == '__main__':
    main()
