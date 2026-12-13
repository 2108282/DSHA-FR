package com.deepseekharness.app.phone

import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test

class SystemIntentReceiptTest {
    private fun parse(kind: String, vararg fields: Pair<String, Any?>) =
        IntentSpec.parse(Args(mapOf("kind" to kind, *fields)), ZoneOffset.UTC)

    @Test fun clockRequestsDescribeSubmissionWithoutManualConfirmationOrRetry() {
        val timer = (parse("timer", "seconds" to 300) as Either.Right).value
        val alarm = (parse("alarm", "hour" to 8, "days" to listOf(7, 1, 7)) as Either.Right).value
        assertTrue(timer.requestDescription().contains("300 秒"))
        assertTrue(alarm.requestDescription().contains("08:00"))
        assertTrue(alarm.requestDescription().contains("周一、周日"))
        for (request in listOf(timer, alarm)) {
            val receipt = intentReceipt(request.requestDescription(), "clock", "时钟", false) { error("unexpected notification") }
            assertTrue(receipt.ok)
            assertFalse(receipt.verified)
            assertEquals("dispatched", receipt.status)
            assertEquals("possible", receipt.effect)
            assertEquals("clock", receipt.packageName)
            assertTrue(receipt.message.contains("提交请求"))
            assertFalse(Regex("已打开|已启动|已设置|用户|点击|观察|回查|handoff").containsMatchIn(receipt.message))
        }
    }

    @Test fun invalidClockInputCannotTurnIntoAnotherTimeOrPartialRepeat() {
        assertTrue(parse("alarm", "hour" to 8, "minute" to "abc") is Either.Left)
        assertTrue(parse("alarm", "hour" to 8, "days" to listOf(1, "abc")) is Either.Left)
        assertTrue(parse("alarm", "hour" to 8, "days" to listOf(0)) is Either.Left)
        assertTrue(parse("timer", "seconds" to 0) is Either.Left)
        assertTrue(parse("alarm", "hour" to 0, "minute" to 0, "days" to emptyList<Int>()) is Either.Right)
    }

    @Test fun backgroundNoticeCannotChangeTheSubmittedOperationOrReplayIt() {
        var notices = 0
        val receipt = intentReceipt("设置倒计时。", null, null, true) { notices++; true }
        assertEquals(1, notices)
        assertEquals("unconfirmed", receipt.status)
        assertFalse(receipt.verified)
        assertTrue(receipt.message.contains("仅用于返回 DSHA"))
        val noNotice = intentReceipt("设置倒计时。", null, null, true) { false }
        val blocked = intentReceipt("设置倒计时。", null, null, true) { throw SecurityException() }
        for (result in listOf(noNotice, blocked)) {
            assertTrue(result.ok)
            assertEquals("unconfirmed", result.status)
            assertEquals("possible", result.effect)
            assertFalse(result.message.contains("通知"))
        }
    }

    @Test fun geoIsLocationOnlyEvenForLegacyRouteParameters() {
        for (mode in listOf("drive", "transit", "walk", "ride")) {
            val result = parse("navigate", "destination" to "A & B", "lat" to 0, "lng" to 0, "map" to "amap", "mode" to mode)
            val spec = (result as Either.Right).value as IntentSpec.Navigate
            assertEquals("geo:0,0?q=A%20%26%20B", NavUris.geo(spec))
            assertTrue(spec.requestDescription().contains("不支持指定出行方式或地图应用"))
            assertTrue(spec.requestDescription().contains("未请求启动路线导航"))
        }
        val zero = (parse("navigate", "lat" to 0, "lng" to 0) as Either.Right).value as IntentSpec.Navigate
        assertEquals("geo:0.0,0.0?q=0.0,0.0", NavUris.geo(zero))
        val place = (parse("navigate", "lat" to 0, "lng" to 30, "destination" to "A") as Either.Right).value as IntentSpec.Navigate
        assertEquals("geo:0.0,30.0?q=0.0,30.0(A)", NavUris.geo(place))
        assertTrue(parse("navigate", "destination" to "A", "mode" to "other") is Either.Left)
    }

    @Test fun editorsAndSharingCannotClaimCompletion() {
        assertTrue(IntentSpec.Dial("123").requestDescription().contains("未发起呼叫"))
        assertTrue(IntentSpec.SmsDraft(null, "message").requestDescription().contains("未发送短信"))
        assertTrue(IntentSpec.Calendar("日程", 0, 1, false, null, null).requestDescription().contains("保存状态未知"))
        val share = IntentSpec.Share("message", null)
        assertTrue(share.requestDescription().contains("系统分享面板"))
        assertTrue(share.requestDescription(AppEntry("目标", "example")).contains("发送结果未知"))
        assertTrue(IntentSpec.Settings("wifi", null).requestDescription().contains("未修改设置"))
    }
}
