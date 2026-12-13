package com.deepseekharness.app.phone.tasks

internal object SimSelection {
    /** Join account → subscription → slot only when every step is unambiguous. */
    fun accountSlots(accounts: List<Pair<String?, Int?>>, active: List<Pair<Int, Int>>): Map<String, Pair<Int, Int>> {
        val result = mutableMapOf<String, Pair<Int, Int>>()
        for ((id, subId) in accounts) {
            if (id.isNullOrBlank() || subId == null || subId !in 0 until Int.MAX_VALUE) continue
            if (accounts.count { it.first == id || it.second == subId } != 1) continue
            val binding = active.singleOrNull { it.first == subId } ?: continue
            if (binding.second < 0 || active.count { it.second == binding.second } != 1) continue
            result[id] = binding
        }
        return result
    }

    /** Null leaves the account to Telecom, even on a single-SIM device. */
    fun <T : Any> callAccount(args: TaskNativeArgs, accounts: List<T>, id: (T) -> String?): T? {
        if (accounts.isEmpty()) fail("NO_CALL_ACCOUNT", "没有可用通话账户")
        val requested = args.text("phone_account_id", false, 200)?.takeUnless { it.isBlank() } ?: return null
        return accounts.singleOrNull { id(it) == requested }
            ?: fail("PHONE_ACCOUNT_INVALID", "指定通话账户不可用或不唯一，未拨号。")
    }

    fun smsSubscription(args: TaskNativeArgs, active: Set<Int>, defaultSmsId: () -> Int): Int {
        // Zero may be a real subscription ID. Never reinterpret it as a slot or a missing ID.
        val raw = args.values["subscription_id"]
        if (raw != null && !(raw is String && raw.isBlank())) {
            val requested = args.int("subscription_id", -1, 0, Int.MAX_VALUE - 1)
            if (requested !in active) fail("SUBSCRIPTION_INVALID", "指定短信订阅不在当前活动 SIM 中，未发送。")
            return requested
        }
        if (active.isEmpty()) fail("NO_ACTIVE_SUBSCRIPTION", "没有可用的活动 SIM，未发送短信。")
        active.singleOrNull()?.let { return it }
        return defaultSmsId().takeIf { it in active }
            ?: fail("SUBSCRIPTION_REQUIRED", "有多张可用 SIM 且没有有效的默认短信卡，需明确短信卡后才能发送。")
    }
}
