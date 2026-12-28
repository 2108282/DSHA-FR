#!/usr/bin/env python3
"""校验冻结日志与配置页冻结测试按钮的界面契约（静态 + 结构检查，不调用设备接口）。"""
from pathlib import Path
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1] / 'app/src/main'
ANDROID = '{http://schemas.android.com/apk/res/android}'


def main():
    layout = ET.parse(ROOT / 'res/layout/dialog_freeze_log.xml')
    root_el = layout.getroot()
    nodes = {n.get(ANDROID + 'id'): n for n in root_el.iter()}
    parents = {child: parent for parent in root_el.iter() for child in parent}

    assert any(n.tag.endswith('ModernCardView') for n in root_el.iter())
    for name in (
        'freeze_log_card', 'freeze_log_header', 'freeze_log_title', 'freeze_log_mode',
        'freeze_log_hint', 'freeze_log_entries', 'freeze_log_scroll', 'freeze_log_content',
        'freeze_log_actions', 'freeze_log_secondary_actions',
        'freeze_log_delete', 'freeze_log_location', 'freeze_log_close',
    ):
        assert '@+id/' + name in nodes, f'missing id: {name}'

    # 标题与切换模式按钮必须在同一标题行，不与底部操作区混排。
    header = nodes['@+id/freeze_log_header']
    assert parents[nodes['@+id/freeze_log_title']] is header
    assert parents[nodes['@+id/freeze_log_mode']] is header
    assert nodes['@+id/freeze_log_title'].get(ANDROID + 'text') == '冻结日志'

    # 正文列表与原文滚动容器必须占据剩余垂直权重。
    for key in ('entries', 'scroll'):
        body = nodes['@+id/freeze_log_' + key]
        assert body.get(ANDROID + 'layout_height') == '0dp'
        assert body.get(ANDROID + 'layout_weight') == '1'

    # 底部操作区：默认两行，四按钮均自适应高度且不低于 48dp。
    actions = nodes['@+id/freeze_log_actions']
    secondary = nodes['@+id/freeze_log_secondary_actions']
    assert parents[secondary] is actions
    assert parents[nodes['@+id/freeze_log_delete']] is secondary
    assert parents[nodes['@+id/freeze_log_location']] is secondary
    assert parents[nodes['@+id/freeze_log_close']] is actions
    for key in ('mode', 'delete', 'location', 'close'):
        button = nodes['@+id/freeze_log_' + key]
        assert button.get(ANDROID + 'layout_height') == 'wrap_content'
        assert button.get(ANDROID + 'minHeight') == '48dp'

    # 配置页冻结区：20dp 发光状态点、主次分明的测试按钮、定时唤醒权限面板与轻量分组列表行。
    config = ET.parse(ROOT / 'res/layout/fragment_config.xml')
    config_nodes = {n.get(ANDROID + 'id'): n for n in config.iter()}
    assert '@+id/config_btn_clear_freeze_log' not in config_nodes
    assert '@+id/config_btn_freeze_whitelist' in config_nodes
    assert config_nodes['@+id/config_freeze_dot'].get(ANDROID + 'layout_width') == '20dp'
    assert config_nodes['@+id/config_freeze_dot'].get(ANDROID + 'layout_height') == '20dp'
    assert config_nodes['@+id/config_exact_alarm_dot'].get(ANDROID + 'layout_width') == '20dp'
    assert config_nodes['@+id/config_exact_alarm_dot'].get(ANDROID + 'layout_height') == '20dp'
    assert config_nodes['@+id/config_btn_test_freeze'].get(ANDROID + 'text') == '测试冻结'
    assert config_nodes['@+id/config_btn_test_wake'].get(ANDROID + 'text') == '测试解冻'
    for btn_id in (
        'config_btn_test_freeze',
        'config_btn_test_wake',
        'config_btn_exact_alarm_settings',
        'config_btn_exact_alarm_root',
    ):
        btn = config_nodes['@+id/' + btn_id]
        assert btn.tag == 'Button', btn_id
        assert btn.get(ANDROID + 'layout_height') == 'wrap_content', btn_id
        assert btn.get(ANDROID + 'minHeight') == '40dp', btn_id
        assert 'SIGSTOP' not in (btn.get(ANDROID + 'text') or '')
        assert 'SIGCONT' not in (btn.get(ANDROID + 'text') or '')
    for row_id in ('config_btn_view_freeze_log', 'config_btn_freeze_whitelist'):
        row = config_nodes['@+id/' + row_id]
        assert row.tag == 'LinearLayout', row_id
        assert row.get(ANDROID + 'clickable') == 'true', row_id
        assert row.get(ANDROID + 'layout_height') == 'wrap_content', row_id
        assert row.get(ANDROID + 'minHeight') == '52dp', row_id

    fragment = (ROOT / 'java/com/deepseekharness/app/ui/ConfigFragment.java').read_text()
    presenter = (ROOT / 'java/com/deepseekharness/app/ui/contract/ConfigPresenter.java').read_text()
    actions_src = (ROOT / 'java/com/deepseekharness/app/ui/contract/ConfigActions.java').read_text()
    adapter = (ROOT / 'java/com/deepseekharness/app/ui/FreezeLogAdapter.java').read_text()
    builder = (ROOT / 'java/com/deepseekharness/app/ui/DshaDialogBuilder.java').read_text()

    assert 'CardSheet.' not in fragment and 'CardPage ' not in fragment
    assert 'MonetEngine.applyToViewTree(root' in fragment
    assert 'FreezeLogDialogLayout.resolve(' in fragment
    assert 'FreezeLogAdapter.applyLayout(root, layoutSpec)' in fragment
    assert '.setPreferredHeight(layoutSpec.dialogHeightPx)' in fragment
    assert 'android.view.Gravity.CENTER' in fragment
    assert 'fitShortWindow' not in fragment and 'fitShortWindow' not in adapter
    assert 'HorizontalScrollView' not in adapter and 'body.getHeight()' not in adapter
    assert 'setPreferredHeight(int heightPx)' in builder and 'preferredHeightPx = 0' in builder
    assert 'confirmFreezeLogDeletion()' in fragment and 'R.layout.dialog_confirm_action' in fragment
    assert 'actions.onDeleteFreezeLog()' in fragment
    assert 'FreezeLogRepository.delete(' in presenter
    assert 'FreezeLogRepository.locationInfo(' in presenter
    assert 'FreezeWhitelistRepository.prepareLocation(' in presenter
    assert 'RootFileLocation.open(' in fragment
    for retired in ('onSaveFreezeWhitelist', 'onShowFreezeWhitelist', 'onClearFreezeLog', 'freezeWhitelistInput'):
        assert retired not in fragment + presenter + actions_src
    print('PASS Skia/莫奈/定高居中日志卡片、标题固定、配置页自适应按钮、删除确认与路径入口检查通过（非真机）')


if __name__ == '__main__':
    main()
