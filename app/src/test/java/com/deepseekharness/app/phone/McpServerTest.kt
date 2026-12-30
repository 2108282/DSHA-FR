package com.deepseekharness.app.phone

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class McpServerTest {
    private val server = McpServer(emptyList(), { _, _, _ -> ToolOutput("ok") })
    private fun call(id: Any) = server.dispatch(
        """{"jsonrpc":"2.0","id":${Json.write(id)},"method":"tools/call","params":{"name":"screen"}}"""
    ) as McpServer.Dispatch.Call

    @Test
    fun cancellationNotificationIsParsedWithoutAReply() {
        val current = """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":1}}"""
        val legacy = """{"jsonrpc":"2.0","method":"$/cancelRequest","params":{"id":"1"}}"""
        assertEquals(1L, (server.dispatch(current) as McpServer.Dispatch.Cancel).requestId)
        assertEquals("1", (server.dispatch(legacy) as McpServer.Dispatch.Cancel).requestId)
        assertNull(server.handle(current))
        assertNull(server.handle(legacy))
        for (params in listOf("{}", """{"id":1}""", """{"requestId":null}""", """{"requestId":true}""")) {
            assertSame(McpServer.Dispatch.None, server.dispatch(
                """{"jsonrpc":"2.0","method":"notifications/cancelled","params":$params}"""))
        }
        assertSame(McpServer.Dispatch.None, server.dispatch(
            """{"jsonrpc":"2.0","id":2,"method":"notifications/cancelled","params":{"requestId":1}}"""))
    }

    @Test
    fun cancelAndDisconnectOnlyAffectTheMatchingConnectionAndTypedId() {
        val first = PhoneBridge.PendingCalls()
        val second = PhoneBridge.PendingCalls()
        val number = call(1)
        val string = call("1")
        val other = call(1)
        assertTrue(first.register(number))
        assertTrue(first.register(string))
        assertTrue(second.register(other))
        assertFalse(first.register(call(1)))
        first.cancel(99L)
        assertFalse(number.cancellation.cancelled)
        first.cancel(1L)
        assertTrue(number.cancellation.cancelled)
        assertFalse(string.cancellation.cancelled)
        val replacement = call(1)
        assertTrue(first.register(replacement))
        assertFalse(first.complete(number))
        first.cancelAll()
        assertTrue(replacement.cancellation.cancelled)
        assertTrue(string.cancellation.cancelled)
        assertFalse(first.complete(string))
        assertTrue(second.complete(other))
        second.cancel(1L)
        assertFalse(other.cancellation.cancelled)
    }

    @Test
    fun cancellationInterruptsAUserWaitAndLeavesTheNextCallUsable() {
        val worker = SerialWorker("test-wait")
        val caller = Executors.newSingleThreadExecutor()
        val token = PhoneCancellation()
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val result = caller.submit<SerialWorker.Outcome<Unit>> {
                worker.run(2_000, 10_000, token) { scope ->
                    scope.userWait {
                        waiting.countDown()
                        try { release.await() } catch (_: InterruptedException) { /* gate returns STOP */ }
                    }
                    error("cancelled wait must not be treated as a user stop")
                }
            }
            assertTrue(waiting.await(3, TimeUnit.SECONDS))
            token.cancel()
            assertSame(SerialWorker.Outcome.Interrupted, result.get(3, TimeUnit.SECONDS))
            assertTrue(worker.run(2_000, 5_000) { it.checkActive() } is SerialWorker.Outcome.Done)
        } finally {
            release.countDown()
            caller.shutdownNow()
            worker.shutdown()
        }
    }

    @Test
    fun localWorkerTimeoutStillAllowsTheMcpReply() {
        val worker = SerialWorker("test-budget")
        val request = call(1)
        val pending = PhoneBridge.PendingCalls()
        try {
            assertTrue(pending.register(request))
            val result = worker.run(10, 5_000, request.cancellation) { CountDownLatch(1).await() }
            assertTrue(result is SerialWorker.Outcome.TimedOut && !result.queued)
            assertFalse(request.cancellation.cancelled)
            assertTrue(pending.complete(request))
        } finally {
            worker.shutdown()
        }
    }
}
