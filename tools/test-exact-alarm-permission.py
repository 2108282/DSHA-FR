#!/usr/bin/env python3
"""隔离验证精确闹钟权限策略、命令转义、Manifest 声明、首次启动引导弹窗与配置页接线（不调用设备 su）。"""
from pathlib import Path
import subprocess
import tempfile
import xml.etree.ElementTree as ET

MAIN = Path(__file__).resolve().parents[1] / 'app/src/main'
JAVA = MAIN / 'java/com/deepseekharness/app'
ANDROID = '{http://schemas.android.com/apk/res/android}'

JAVA_TEST = r'''
import com.deepseekharness.app.core.ExactAlarmPolicy;

public class CheckExactAlarmPolicy {
    private static void expectIllegal(String pkg, int uid) {
        try {
            ExactAlarmPolicy.grantCommand(pkg, uid);
            throw new AssertionError("expected IllegalArgumentException for pkg=" + pkg + " uid=" + uid);
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }

    public static void main(String[] args) {
        assert ExactAlarmPolicy.isValidPackageName("com.dsha.fr");
        assert ExactAlarmPolicy.isValidPackageName("com.deepseekharness.app_dev");
        assert !ExactAlarmPolicy.isValidPackageName(null);
        assert !ExactAlarmPolicy.isValidPackageName("");
        assert !ExactAlarmPolicy.isValidPackageName("singleword");
        assert !ExactAlarmPolicy.isValidPackageName("com.dsha.fr; id");
        assert !ExactAlarmPolicy.isValidPackageName("com.dsha.$(id)");
        assert !ExactAlarmPolicy.isValidPackageName("com.dsha..fr");
        assert !ExactAlarmPolicy.isValidPackageName("1com.dsha.fr");
        String maxValidPkg = "a." + "b".repeat(253);
        assert maxValidPkg.length() == 255 && ExactAlarmPolicy.isValidPackageName(maxValidPkg);
        String overMaxPkg = "a." + "b".repeat(254);
        assert overMaxPkg.length() == 256 && !ExactAlarmPolicy.isValidPackageName(overMaxPkg);

        String cmd = ExactAlarmPolicy.grantCommand("com.dsha.fr", 0);
        assert cmd.contains("cmd appops set --user 0 --uid 'com.dsha.fr' SCHEDULE_EXACT_ALARM allow") : cmd;
        assert cmd.contains("cmd appops set --user 0 --uid 'com.dsha.fr' android:schedule_exact_alarm allow") : cmd;
        assert cmd.contains("cmd appops set --uid 'com.dsha.fr' SCHEDULE_EXACT_ALARM allow") : cmd;
        assert cmd.contains("cmd appops set --user 0 'com.dsha.fr' SCHEDULE_EXACT_ALARM allow") : cmd;
        assert cmd.contains("android:schedule_exact_alarm allow") : cmd;
        assert cmd.contains("appops set 'com.dsha.fr' SCHEDULE_EXACT_ALARM allow") : cmd;
        assert cmd.contains("ok=0;") && cmd.contains("[ \"$ok\" -eq 1 ]") : cmd;
        String workCmd = ExactAlarmPolicy.grantCommand("com.dsha.fr", 10);
        assert workCmd.contains("--user 10 --uid") && workCmd.contains("--user 10 'com.dsha.fr'") : workCmd;

        expectIllegal(null, 0);
        expectIllegal("com.dsha.fr; rm -rf /", 0);
        expectIllegal(overMaxPkg, 0);
        expectIllegal("com.dsha.fr", -1);

        // 首次启动弹窗门禁矩阵：仅在已欢迎、未授权且未提示过时弹出
        assert ExactAlarmPolicy.shouldPromptOnStartup(true, false, false);
        assert !ExactAlarmPolicy.shouldPromptOnStartup(false, false, false);
        assert !ExactAlarmPolicy.shouldPromptOnStartup(true, true, false);
        assert !ExactAlarmPolicy.shouldPromptOnStartup(true, false, true);

        assert ExactAlarmPolicy.badgeText(true).equals("已开启");
        assert ExactAlarmPolicy.badgeText(false).equals("未开启");
        assert ExactAlarmPolicy.settingsButtonText(true).equals("管理闹钟权限");
        assert ExactAlarmPolicy.settingsButtonText(false).equals("前往系统开启");
        assert ExactAlarmPolicy.statusSummary(false).contains("Root 兜底授权");
        assert ExactAlarmPolicy.statusSummary(true).contains("提前 5 分钟");

        assert ExactAlarmPolicy.sanitizeOutput("line1\r\nline2  ").equals("line1  line2");
        assert ExactAlarmPolicy.sanitizeOutput("a".repeat(200)).endsWith("…");
        System.out.println("PASS ExactAlarmPolicy 包名校验、命令转义、首次启动矩阵与状态文案验证通过");
    }
}
'''


def main():
    with tempfile.TemporaryDirectory(prefix='exact-alarm-policy-') as directory:
        test_file = Path(directory) / 'CheckExactAlarmPolicy.java'
        test_file.write_text(JAVA_TEST, encoding='utf-8')
        subprocess.run(
            ['javac', '--release', '17', '-encoding', 'UTF-8', '-d', directory,
             str(JAVA / 'util/ShellQuote.java'),
             str(JAVA / 'core/ExactAlarmPolicy.java'),
             str(test_file)],
            check=True,
        )
        subprocess.run(['java', '-ea', '-cp', directory, 'CheckExactAlarmPolicy'], check=True)

    # Manifest 同时保留 SCHEDULE_EXACT_ALARM 与 USE_EXACT_ALARM
    manifest = ET.parse(MAIN / 'AndroidManifest.xml')
    perms = {n.get(ANDROID + 'name') for n in manifest.findall('uses-permission')}
    assert 'android.permission.SCHEDULE_EXACT_ALARM' in perms
    assert 'android.permission.USE_EXACT_ALARM' in perms

    # 首次启动弹窗 XML 结构
    dialog = ET.parse(MAIN / 'res/layout/dialog_exact_alarm_permission.xml').getroot()
    dialog_nodes = {n.get(ANDROID + 'id'): n for n in dialog.iter()}
    assert any(n.tag.endswith('ModernCardView') for n in dialog.iter())
    for vid in ('exact_alarm_dialog_title', 'exact_alarm_dialog_message',
                'exact_alarm_dialog_settings', 'exact_alarm_dialog_later', 'exact_alarm_dialog_root'):
        assert '@+id/' + vid in dialog_nodes, vid
    for btn_id in ('exact_alarm_dialog_settings', 'exact_alarm_dialog_later', 'exact_alarm_dialog_root'):
        assert dialog_nodes['@+id/' + btn_id].get(ANDROID + 'layout_height') == 'wrap_content', btn_id

    # 运行时接线静态检查
    perm_src = (JAVA / 'core/ExactAlarmPermission.java').read_text(encoding='utf-8')
    assert 'GRANT_IN_FLIGHT.compareAndSet(false, true)' in perm_src
    assert 'Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM' in perm_src
    assert 'Settings.ACTION_APPLICATION_DETAILS_SETTINGS' in perm_src
    assert 'FreezeAlarmReceiver.restoreAfterPermissionChange(' in perm_src
    assert 'destroyForcibly()' in perm_src and 'MAX_OUTPUT_BYTES' in perm_src
    assert 'waitFor(15, TimeUnit.SECONDS)' in perm_src
    assert 'reader.setDaemon(true)' in perm_src
    assert 'closeProcessStreams(process)' in perm_src
    assert 'closeQuietly(process.getOutputStream())' in perm_src

    main_src = (JAVA / 'ui/MainActivity.java').read_text(encoding='utf-8')
    assert 'maybePromptExactAlarmOnStartup()' in main_src
    assert 'dialog_exact_alarm_permission' in main_src
    assert 'onRequestPermissionsResult(' in main_src
    assert 'launchedPendingLink' in main_src
    assert 'ExactAlarmPolicy.shouldPromptOnStartup(' in main_src
    assert 'ExactAlarmPermission.grantWithRoot(' in main_src
    assert 'dialog.setCancelable(false)' in main_src
    assert 'dialog.setCanceledOnTouchOutside(false)' in main_src
    assert 'dialog.setOnCancelListener(' in main_src
    assert 'FreezeAlarmReceiver.restoreAfterPermissionChange(this)' in main_src
    # 点击「前往系统设置开启」时不能提前关闭弹窗，避免回退指引与 onResume 自动收起失效
    settings_click = main_src.split('btnSettings.setOnClickListener', 1)[1].split('btnRoot.setOnClickListener', 1)[0]
    assert 'dialog.dismiss()' not in settings_click, 'btnSettings click must keep dialog open for fallback/onResume'

    monet_src = (JAVA / 'ui/MonetEngine.java').read_text(encoding='utf-8')
    for primary_id in ('R.id.config_btn_test_freeze', 'R.id.config_btn_exact_alarm_root',
                       'R.id.exact_alarm_dialog_settings'):
        assert primary_id in monet_src, primary_id

    presenter_src = (JAVA / 'ui/contract/ConfigPresenter.java').read_text(encoding='utf-8')
    fragment_src = (JAVA / 'ui/ConfigFragment.java').read_text(encoding='utf-8')
    assert 'onOpenExactAlarmSettings()' in presenter_src and 'onGrantExactAlarmWithRoot()' in presenter_src
    assert 'toastLong(' in presenter_src and 'Toast.LENGTH_LONG' in presenter_src
    assert 'onExactAlarmBusy(' in presenter_src and 'onExactAlarmBusy(' in fragment_src
    destroy_view = fragment_src.split('public void onDestroyView()', 1)[1].split('super.onDestroyView()', 1)[0]
    for field in ('exactAlarmDotView', 'exactAlarmBadgeText', 'exactAlarmStatusText',
                  'btnExactAlarmSettings', 'btnExactAlarmRoot', 'btnViewFreezeLog', 'btnFreezeWhitelist'):
        assert f'{field} = null;' in destroy_view, f'missing null cleanup for {field} in onDestroyView'
    assert 'config_exact_alarm_panel' in (MAIN / 'res/layout/fragment_config.xml').read_text(encoding='utf-8')
    print('PASS Manifest、首次启动弹窗、Root 兜底并发安全与配置页接线静态检查通过（隔离验证，非真机）')


if __name__ == '__main__':
    main()
