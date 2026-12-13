package com.deepseekharness.app.phone

import com.deepseekharness.app.phone.tasks.TaskNativeLedger
import com.deepseekharness.app.phone.tasks.TaskNativeRules
import java.time.ZoneOffset
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Drive the real serialized MCP path. No device, telephony, SMS or clocks are touched. */
class PhoneNativeFlowTest : PhoneEnv, SystemApi, UserGate {
    private val store = mutableMapOf<String, String>()
    private var storageAvailable = true
    private val ledger = TaskNativeLedger(store::get) { id, value ->
        if (storageAvailable) store[id] = value
        storageAvailable
    }
    private val core = PhoneCore(this, PhoneTasks(), ActionLog(), ledger)
    private var policy = PhonePolicies(confirmMode = ConfirmMode.ALWAYS)
    private var locked = false
    private var decision = Decision.ALLOW_ONCE
    private val prompts = mutableListOf<String>()
    private var handoffs = 0
    private var writes = 0
    private var interruptedDispatch = false
    private val timer = mapOf("kind" to "timer", "request_id" to "clock-1", "seconds" to 300)
    private fun invoke(args: Map<String, Any?>) = core.call("intent", args)
    private fun query(id: String) = invoke(mapOf("kind" to "operation_status", "request_id" to id))

    @After fun closeWorker() = core.worker.shutdown()

    @Test fun mcpTextAndStructuredReceiptsAgreeForAndroidSimSelection() {
        val server = McpServer(PhoneToolCatalog.listJson(), core::call)
        val args = mapOf("kind" to "call", "number" to "123", "request_id" to "call-1", "phone_account_id" to "")
        val line = server.runCall(1, "intent", args)
        val result = (Json.parse(line) as Map<*, *>)["result"] as Map<*, *>
        val structured = result["structuredContent"] as Map<*, *>
        val text = ((result["content"] as List<*>).single() as Map<*, *>)["text"] as String
        for (key in listOf("confirmation_mode", "confirmation_waived", "requires_user_action", "request_id")) {
            assertTrue(text.contains("$key=${structured[key]}"))
        }
        assertTrue(core.call("handoff", mapOf("reason" to "请选择卡", "purpose" to "unspecified")).isError)
        assertEquals(0, handoffs)
        assertTrue(prompts.isEmpty())
        assertEquals(1, writes)
    }

    @Test fun noSmsDefaultNeedsClarificationWithoutAnAuthorizationOrHandoff() {
        policy = policy.copy(confirmMode = ConfirmMode.ASK)
        val result = invoke(mapOf("kind" to "sms_send", "number" to "123", "request_id" to "no-default"))
        assertTrue(result.isError)
        assertEquals(true, result.structured!!["requires_clarification"])
        assertTrue(result.text.contains("requires_user_action=false"))
        assertTrue(prompts.isEmpty())
        assertEquals(0, writes)
    }

    @Test fun timerDoesNotPromptAgainEvenAfterStatusLookup() {
        val result = invoke(timer)
        assertFalse(result.isError)
        val receipt = result.structured!!
        assertEquals("dispatched", receipt["status"])
        assertEquals(false, receipt["verified"])
        assertEquals(true, receipt["confirmation_waived"])
        assertEquals(false, receipt["requires_user_action"])
        assertEquals(false, receipt["retry_allowed"])
        assertEquals("dispatch_only", receipt["verification_scope"])
        assertTrue(result.text.contains("request_id=clock-1"))
        assertEquals(true, query("clock-1").structured!!["supports_status_query"])
        assertTrue(core.call("handoff", mapOf("reason" to "请点击开始")).isError)
        assertEquals(0, handoffs)
        assertTrue(prompts.isEmpty())
        assertEquals(1, writes)
        assertFalse(core.call("handoff", mapOf("reason" to "本人要求接管", "purpose" to "user_requested")).isError)
        assertEquals(1, handoffs)
    }

    @Test fun repeatedWritesCheckLedgerBeforePromptAcrossModes() {
        policy = policy.copy(confirmMode = ConfirmMode.ASK)
        for (args in listOf(timer, mapOf("kind" to "alarm", "hour" to 8, "request_id" to "alarm"),
            mapOf("kind" to "navigate", "destination" to "公园", "request_id" to "place"),
            mapOf("kind" to "share", "text" to "分享内容", "request_id" to "share"),
            mapOf("kind" to "call", "number" to "123", "request_id" to "phone"),
            mapOf("kind" to "sms_send", "number" to "123", "text" to "短信", "request_id" to "sms"))) {
            assertFalse(invoke(args).isError)
            assertEquals(true, invoke(args).structured!!["deduplicated"])
        }
        val event = mapOf("action" to "create", "request_id" to "event", "title" to "活动")
        assertFalse(core.call("calendar", event).isError)
        assertEquals(true, core.call("calendar", event).structured!!["deduplicated"])
        assertEquals("REQUEST_ID_CONFLICT", invoke(timer + ("seconds" to 10)).structured!!["reason"])
        assertEquals(7, writes)
        assertEquals(7, prompts.size)
        assertTrue(prompts.first().contains("300"))
        assertTrue(prompts.any { "按系统设置" in it })
        assertFalse(store.values.any { it.contains("分享内容") || it.contains("公园") })
    }

    @Test fun livePolicySwitchesAndProtectedActionsStillApply() {
        val saved = Json.parse(Json.write(policy.toMap())) as Map<*, *>
        policy = PhonePolicies.fromMap(saved)
        assertFalse(invoke(timer).isError)
        assertTrue(prompts.isEmpty())
        policy = policy.copy(confirmMode = ConfirmMode.ASK)
        decision = Decision.DENY
        assertTrue(invoke(timer + ("request_id" to "denied")).isError)
        assertFalse(store.containsKey("denied"))
        policy = policy.copy(confirmMode = ConfirmMode.TASK)
        decision = Decision.ALLOW_ALL_FOR_TASK
        assertFalse(invoke(timer + ("request_id" to "task-a")).isError)
        assertFalse(invoke(timer + ("request_id" to "task-b")).isError)
        assertEquals(2, prompts.size)
        policy = policy.copy(confirmMode = ConfirmMode.ALWAYS, denyPackages = listOf("clock"))
        assertTrue(invoke(timer + ("request_id" to "blocked")).isError)
        locked = true
        assertTrue(invoke(timer).isError)
        assertEquals(3, writes)
    }

    @Test fun unknownResultCannotBeReplayedAndMissingReceiptDoesNotSuggestRetry() {
        interruptedDispatch = true
        assertEquals("unconfirmed", invoke(timer).structured!!["status"])
        assertEquals(true, invoke(timer).structured!!["deduplicated"])
        assertEquals(false, query("unknown").structured!!["supports_status_query"])
        storageAvailable = false
        assertTrue(invoke(timer + ("request_id" to "new")).isError)
        assertEquals(1, writes)
    }

    @Test fun olderClientReceivesQueryableIdAndDraftStaysUntracked() {
        val id = invoke(timer - "request_id").structured!!["request_id"] as String
        assertEquals("intent.timer", query(id).structured!!["action"])
        assertTrue(invoke(timer + ("request_id" to "bad id")).isError)
        val draft = invoke(mapOf("kind" to "dial", "number" to "123", "request_id" to "unused"))
        assertEquals(false, draft.structured!!["supports_status_query"])
        assertFalse(store.containsKey("unused"))
        assertEquals(2, writes)
    }

    override fun policies() = policy
    override fun enabled() = true
    override fun isLocked() = locked
    override fun system() = this
    override fun gate() = this
    override fun driver(screen: PhoneScreen): PhoneDriver? = null
    override fun a11yState() = A11yState.DISABLED
    override fun backgroundUnavailable() = "unused"
    override fun zone() = ZoneOffset.UTC
    override fun notifyFix(kind: String) = error("unexpected notification")
    override fun status(text: String?) = Unit
    override fun confirm(request: ConfirmRequest): Decision { prompts.add(request.sentence); return decision }
    override fun handoff(reason: String, timeoutMs: Long): HandoffResult { handoffs++; return HandoffResult.CONTINUE }
    override fun apps() = emptyList<AppEntry>()
    override fun isInstalled(pkg: String) = false
    override fun launch(app: AppEntry) = error("unexpected launch")
    override fun urlTarget(url: String) = error("unexpected URL")
    override fun openUrl(url: String, target: UrlTarget) = error("unexpected URL")
    override fun notify(title: String, text: String) = error("unexpected notification")
    override fun clipboardSet(text: String) = error("unexpected clipboard")
    override fun clipboardGet() = error("unexpected clipboard")
    override fun policyTargets(tool: String, args: Map<String, Any?>) = listOf(AppEntry("时钟", "clock"))
    override fun intent(spec: IntentSpec, shareTo: AppEntry?): SysResult {
        writes++
        if (interruptedDispatch) error("missing response")
        return intentReceipt(spec.requestDescription(), "clock", "时钟", false) { error("unexpected notification") }
    }
    override fun task(tool: String, args: Map<String, Any?>, authorize: () -> Boolean, canWrite: () -> Boolean): Map<String, Any?> {
        val id = args["request_id"] as String
        if (args["kind"] == "operation_status") return ledger.status(id)
        val action = "$tool.${args["kind"] ?: args["action"]}"
        val fingerprint = TaskNativeRules.fingerprint(tool, args)
        ledger.replay(id, fingerprint)?.let { return it }
        if (id == "no-default") return mapOf("status" to "denied", "reason" to "SUBSCRIPTION_REQUIRED")
        if (!authorize()) return mapOf("status" to "denied")
        return ledger.run(id, fingerprint, action, canWrite) {
            writes++
            mapOf("action" to action, "status" to "dispatched", "effect" to "possible")
        }
    }
}
