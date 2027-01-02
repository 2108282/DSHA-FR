#!/usr/bin/env python3
"""Test the production uptime guard and native UI wiring without an APK/device.

The Java checks execute the production guard. UI checks below are structural;
Android rendering and event dispatch are verified by the cloud build/manual QA.
"""
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
JAVA = ROOT / 'app/src/main/java/com/deepseekharness/app'


class ApprovalTouchGuardTests(unittest.TestCase):
    def test_production_time_and_touch_boundaries(self):
        with tempfile.TemporaryDirectory(prefix='dsha-touch-guard-') as directory:
            subprocess.run([
                'javac', '--release', '17', '-encoding', 'UTF-8', '-Xlint:all', '-Werror',
                '-d', directory, str(JAVA / 'ApprovalTouchGuard.java'),
                str(ROOT / 'app/src/test/java/com/deepseekharness/app/ApprovalTouchGuardTest.java'),
            ], check=True, timeout=30)
            subprocess.run(['java', '-cp', directory,
                            'com.deepseekharness.app.ApprovalTouchGuardTest'],
                           check=True, timeout=30)

    def test_header_ring_uses_theme_and_keeps_its_slot(self):
        overlay = (JAVA / 'DangerConfirmOverlay.kt').read_text()
        self.assertLess(overlay.index('header.addView(protectionView,'),
                        overlay.index('header.addView(collapseBtn,'))
        self.assertIn('AuthorizationCountdownView(context, textColor)', overlay)
        self.assertIn('val titleColor = textColor', overlay)
        self.assertNotIn('#FBBF24', overlay)
        self.assertNotIn('#B45309', overlay)
        self.assertIn('protectionView.visibility = View.INVISIBLE', overlay)
        self.assertIn('canvas.drawText("1s"', overlay)
        self.assertIn('canvas.drawArc(arc, -90f, 360f * fraction', overlay)
        self.assertNotIn('ValueAnimator', overlay)  # Animator scale must not skip the safety delay.

    def test_all_positive_choices_share_guard_and_deny_bypasses_it(self):
        overlay = (JAVA / 'DangerConfirmOverlay.kt').read_text()
        for choice in ('ALLOW_ONCE', 'ALLOW_CONVERSATION', 'ALLOW_CONVERSATION_FULL', 'ALLOW_10MIN'):
            self.assertIn('onClick = { decide(ShellDecision.' + choice + ') }', overlay)
        self.assertIn('decision != ShellDecision.DENY && !touchGuard.canApprove()', overlay)
        self.assertIn('listOfNotNull(btnAllowOnce, btnConversation, btnFullConversation, btn10Min)', overlay)
        self.assertIn('button.isEnabled = enabled', overlay)
        self.assertIn('touchGuard.canApproveTouch(event.downTime)', overlay)
        self.assertLess(overlay.index('updateAuthorizationButtons(false)'),
                        overlay.index('targetWm.addView(root, params)'))

    def test_first_draw_reopen_and_stale_callback_guards(self):
        overlay = (JAVA / 'DangerConfirmOverlay.kt').read_text()
        self.assertIn('protectionView.onFirstDraw = start@{', overlay)
        self.assertLess(overlay.index('protectionView.onFirstDraw = start@{'),
                        overlay.index('touchGuard.presented()'))
        self.assertIn('touchGuard.hide()', overlay)
        self.assertIn('resetProtection(!minimized)', overlay)
        self.assertIn('presentation != generation', overlay)
        self.assertIn('post { start() }', overlay)
        self.assertIn('mainHandler.removeCallbacks(protection)', overlay)
        self.assertIn('activeRequest !== request || activeRoot !== root || currentEpoch != epoch', overlay)

    def test_fallback_banners_do_not_disappear_after_ignored_allow(self):
        for name, epoch in (('QuickChatSheetActivity.java', 'currentBannerEpoch'),
                            ('PureQuickChatSheetActivity.java', 'currentApprovalEpoch')):
            source = (JAVA / 'ui' / name).read_text()
            start = source.index('if (svc != null && svc.resolveConfirm(true, ' + epoch + ')) {')
            body = source[start:source.index('});', start)]
            self.assertIn('syncApprovalDecision(true); hideApprovalBanner(); }', ' '.join(body.split()))
        overlay = (JAVA / 'OverlayController.java').read_text()
        start = overlay.index('confirmRow.findViewById(R.id.overlay_confirm_allow).setOnClickListener')
        body = overlay[start:overlay.index('});', start)]
        self.assertNotIn('finishConfirm(ctx)', body)

    def test_service_rejects_early_allows_before_claiming_epoch(self):
        source = (JAVA / 'HttpShellService.java').read_text()
        start = source.index('public boolean resolveConfirm(ShellDecision decision, long epoch)')
        end = source.index('/** 兼容原有 boolean 回调 */', start)
        body = source[start:end]
        gate = '!visible.core && decision != ShellDecision.DENY && !visible.touchGuard.canApprove()'
        self.assertIn(gate, body)
        self.assertLess(body.index(gate), body.index('approvalRequests.claim(epoch)'))
        self.assertIn('activeApproval.touchGuard,', source)
        self.assertIn('activeApproval.touchGuard.presented();', source)


if __name__ == '__main__':
    unittest.main()
