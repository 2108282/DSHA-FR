package com.deepseekharness.app.phone.tasks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SimSelectionTest {
    private val missing = TaskNativeArgs(emptyMap())
    private fun call(id: Any?) = TaskNativeArgs(mapOf("phone_account_id" to id))
    private fun sms(id: Any?) = TaskNativeArgs(mapOf("subscription_id" to id))
    private fun noLookup(): Int = error("Unexpected default SMS lookup")
    private fun expectFault(code: String, block: () -> Unit) {
        assertEquals(code, assertThrows(TaskNativeFault::class.java) { block() }.code)
    }

    @Test fun accountSlotMappingRequiresUniqueSystemBinding() {
        val active = listOf(8 to 0, 5 to 1)
        assertEquals(mapOf("a" to (5 to 1), "b" to (8 to 0)),
            SimSelection.accountSlots(listOf("a" to 5, "b" to 8, "voip" to null), active))
        assertEquals(emptyMap<String, Pair<Int, Int>>(), SimSelection.accountSlots(
            listOf("a" to 5, "b" to 5, "c" to 8, "c" to 42, "d" to -1), active))
        assertNull(SimSelection.accountSlots(listOf("a" to 8), listOf(8 to 0, 5 to 0))["a"])
        assertNull(SimSelection.accountSlots(listOf("a" to 8), listOf(8 to -1))["a"])
    }

    @Test fun omittedAccountAlwaysDefersToTelecom() {
        for (args in listOf(missing, call(null), call(""), call("  "))) {
            assertNull(SimSelection.callAccount(args, listOf("a")) { it })
            assertNull(SimSelection.callAccount(args, listOf("a", "b")) { it })
        }
    }

    @Test fun explicitCallAccountMustMatchExactlyOnce() {
        val accounts = listOf("a", "b")
        assertEquals("b", SimSelection.callAccount(call("b"), accounts) { it })
        expectFault("PHONE_ACCOUNT_INVALID") { SimSelection.callAccount(call("c"), accounts) { it } }
        expectFault("PHONE_ACCOUNT_INVALID") { SimSelection.callAccount(call("a"), listOf("a", "a")) { it } }
        expectFault("INVALID_ARGUMENT") { SimSelection.callAccount(call(1), accounts) { it } }
        expectFault("NO_CALL_ACCOUNT") { SimSelection.callAccount(missing, emptyList<String>()) { it } }
    }

    @Test fun omittedSubscriptionUsesSingleOrActiveSmsDefault() {
        for (args in listOf(missing, sms(null), sms(""), sms("  "))) {
            assertEquals(5, SimSelection.smsSubscription(args, setOf(5), ::noLookup))
            assertEquals(8, SimSelection.smsSubscription(args, setOf(5, 8)) { 8 })
        }
    }

    @Test fun unavailableSmsDefaultOrMissingSimStopsBeforeSend() {
        expectFault("NO_ACTIVE_SUBSCRIPTION") { SimSelection.smsSubscription(missing, emptySet(), ::noLookup) }
        for (id in listOf(-1, 0, 42, Int.MAX_VALUE)) {
            expectFault("SUBSCRIPTION_REQUIRED") { SimSelection.smsSubscription(missing, setOf(5, 8)) { id } }
        }
    }

    @Test fun explicitSmsNeverFallsBackEvenForZero() {
        assertEquals(0, SimSelection.smsSubscription(sms(0), setOf(0, 8), ::noLookup))
        assertEquals(8, SimSelection.smsSubscription(sms(8L), setOf(5, 8), ::noLookup))
        for (id in listOf(0, "0", 2)) {
            expectFault("SUBSCRIPTION_INVALID") { SimSelection.smsSubscription(sms(id), setOf(8), ::noLookup) }
        }
        for (id in listOf(-1, Int.MAX_VALUE, "bad", false)) {
            expectFault("INVALID_ARGUMENT") { SimSelection.smsSubscription(sms(id), setOf(8), ::noLookup) }
        }
    }
}
