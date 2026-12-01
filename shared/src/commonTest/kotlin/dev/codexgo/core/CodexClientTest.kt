package dev.codexgo.core

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class CodexClientTest {
    private val config = ConnectionConfig("ws://127.0.0.1:4500", "test-token", true)

    @Test fun initializationPrecedesAllOtherRequests() = runTest {
        val h = Harness(backgroundScope)
        h.client.connect(config); runCurrent()
        assertEquals(listOf("initialize", "initialized", "thread/list"), h.transport.requests.map { it.string("method") })
        assertEquals("connected", h.client.state.value.connection)
        assertTrue(h.transport.requests.none { "jsonrpc" in it })
        assertFalse(h.client.state.value.canSend)
        h.client.stop()
    }

    @Test fun validatesTransportAndNeverAcceptsTokensInUrls() {
        assertFailsWith<IllegalArgumentException> { config.copy(allowInsecure = false).validate() }
        assertFailsWith<IllegalArgumentException> { config.copy(endpoint = "https://host").validate() }
        assertFailsWith<IllegalArgumentException> { config.copy(endpoint = "wss://user:secret@host").validate() }
        assertFailsWith<IllegalArgumentException> { config.copy(endpoint = "wss://host?token=secret").validate() }
        assertFailsWith<IllegalArgumentException> { config.copy(token = "x\r\ny").validate() }
        assertFailsWith<IllegalArgumentException> { config.copy(endpoint = "ws://[broken").validate() }
        assertFalse(config.toString().contains("test-token"))
        config.copy(endpoint = "wss://host", allowInsecure = false).validate()
    }

    @Test fun streamsItemsAndUsesAuthoritativeFinalText() = runTest {
        val h = Harness(backgroundScope)
        h.client.connect(config); runCurrent()
        h.client.newThread("/repo"); runCurrent()
        assertTrue(h.client.state.value.canSend)
        h.client.sendPrompt("hello"); runCurrent()
        val socket = h.transport.sockets.last()
        socket.event("item/agentMessage/delta", """{"threadId":"thread-1","turnId":"turn-1","itemId":"a","delta":"hel"}""")
        socket.event("item/agentMessage/delta", """{"threadId":"thread-1","turnId":"turn-1","itemId":"a","delta":"lo"}""")
        runCurrent()
        assertEquals("hello", h.client.state.value.turns.single().items.single().text)
        socket.event("item/completed", """{"threadId":"thread-1","turnId":"turn-1","item":{"id":"a","type":"agentMessage","text":"Hello!"}}""")
        socket.event("turn/completed", """{"threadId":"thread-1","turn":{"id":"turn-1","status":"completed","items":[]}}""")
        runCurrent()
        assertEquals("Hello!", h.client.state.value.turns.single().items.single().text)
        assertTrue(h.client.state.value.canSend)
        assertFalse(h.store.read().orEmpty().contains("test-token"))
        h.client.stop()
    }

    @Test fun paginatesAndDeduplicatesThreadList() = runTest {
        val h = Harness(backgroundScope)
        h.transport.handler = { req, sock ->
            if (req.string("method") == "thread/list") {
                val second = req.obj("params")?.string("cursor") != null
                sock.reply(req, if (second) """{"data":[{"id":"thread-1","preview":"one"},{"id":"thread-2","preview":"two"}]}"""
                    else """{"data":[{"id":"thread-1","preview":"one"}],"nextCursor":"next"}""")
                true
            } else false
        }
        h.client.connect(config); runCurrent()
        h.client.refreshThreads(true); runCurrent()
        assertEquals(listOf("thread-1", "thread-2"), h.client.state.value.threads.map { it.id })
        assertNull(h.client.state.value.nextCursor)
        h.client.stop()
    }

    @Test fun approvalsPreserveNumericIdsAndUnknownRequestsFailExplicitly() = runTest {
        val h = Harness(backgroundScope)
        h.client.connect(config); runCurrent()
        val sock = h.transport.sockets.last()
        sock.push("""{"id":42,"method":"item/commandExecution/requestApproval","params":{"threadId":"thread-1","turnId":"turn-1","itemId":"cmd","command":"git status","cwd":"/repo"}}""")
        runCurrent()
        val approval = h.client.state.value.approvals.single()
        assertTrue(approval.detail.contains("git status"))
        h.client.answerApproval(approval.requestKey, "accept"); runCurrent()
        val response = h.transport.requests.last()
        assertEquals(JsonPrimitive(42), response["id"])
        assertEquals("accept", response.obj("result")?.string("decision"))
        assertTrue(h.client.state.value.approvals.isEmpty())
        sock.push("""{"id":"unknown","method":"future/tool","params":{}}"""); runCurrent()
        assertEquals(-32601, h.transport.requests.last().obj("error")?.get("code")?.jsonPrimitive?.int)
        h.client.stop()
    }

    @Test fun resolvedApprovalCannotBeAnsweredAndDisconnectClearsPrompts() = runTest {
        val h = Harness(backgroundScope)
        h.client.connect(config); runCurrent()
        val sock = h.transport.sockets.last()
        sock.push("""{"id":"approve","method":"item/fileChange/requestApproval","params":{"threadId":"thread-1","turnId":"turn-1","itemId":"file"}}""")
        runCurrent()
        sock.event("serverRequest/resolved", """{"threadId":"thread-1","requestId":"approve"}"""); runCurrent()
        assertTrue(h.client.state.value.approvals.isEmpty())
        val count = h.transport.requests.size
        h.client.answerApproval("\"approve\"", "accept")
        assertEquals(count, h.transport.requests.size)
        sock.push("""{"id":2,"method":"item/fileChange/requestApproval","params":{"threadId":"thread-1","turnId":"turn-1","itemId":"file"}}"""); runCurrent()
        h.client.stop()
        assertTrue(h.client.state.value.approvals.isEmpty())
        assertFalse(h.store.read().orEmpty().contains("approve"))
    }

    @Test fun interruptionUsesTheActiveTurnAndWaitsForServerCompletion() = runTest {
        val h = Harness(backgroundScope)
        h.client.connect(config); runCurrent(); h.client.newThread("/repo"); h.client.sendPrompt("work")
        h.client.interrupt(); runCurrent()
        val req = h.transport.requests.last { it.string("method") == "turn/interrupt" }
        assertEquals("turn-1", req.obj("params")?.string("turnId"))
        assertEquals("turn-1", h.client.state.value.activeTurnId)
        h.transport.sockets.last().event("turn/completed", """{"threadId":"thread-1","turn":{"id":"turn-1","status":"interrupted","items":[]}}"""); runCurrent()
        assertNull(h.client.state.value.activeTurnId)
        h.client.stop()
    }

    @Test fun reconnectRecoversHistoryAndNeverReplaysUnacknowledgedPrompt() = runTest {
        val h = Harness(backgroundScope)
        h.client.connect(config); runCurrent(); h.client.newThread("/repo")
        h.transport.handler = { req, sock ->
            if (req.string("method") == "turn/start") { sock.close(); true } else false
        }
        h.client.sendPrompt("may have arrived"); runCurrent()
        assertEquals("may have arrived", h.client.state.value.uncertainPrompt)
        advanceTimeBy(100); runCurrent()
        assertEquals("connected", h.client.state.value.connection)
        assertTrue(h.transport.requests.any { it.string("method") == "thread/resume" })
        assertEquals(1, h.transport.requests.count { it.string("method") == "turn/start" })
        assertFalse(h.client.state.value.canSend)
        h.client.stop()
        val restored = CodexClient(FakeTransport(), h.store, backgroundScope)
        assertEquals("may have arrived", restored.state.value.uncertainPrompt)
        assertEquals("thread-1", restored.state.value.uncertainThreadId)
        assertFalse(restored.state.value.historyReady)
    }

    @Test fun requestTimeoutIsAmbiguousAndAlsoNeverReplayed() = runTest {
        val h = Harness(backgroundScope, timeout = 50)
        h.client.connect(config); runCurrent(); h.client.newThread("/repo")
        h.transport.handler = { req, _ -> req.string("method") == "turn/start" }
        val send = launch { h.client.sendPrompt("slow acknowledgement") }
        runCurrent(); advanceTimeBy(60); runCurrent(); send.join()
        advanceTimeBy(100); runCurrent()
        assertEquals("slow acknowledgement", h.client.state.value.uncertainPrompt)
        assertEquals(1, h.transport.requests.count { it.string("method") == "turn/start" })
        h.client.stop()
    }

    @Test fun hydrationHandlesPaginationAndDropsDeltasAlreadyInSnapshot() = runTest {
        val h = Harness(backgroundScope)
        h.transport.handler = { req, sock ->
            when (req.string("method")) {
                "thread/turns/list" -> {
                    val second = req.obj("params")?.string("cursor") != null
                    if (!second) {
                        sock.event("item/agentMessage/delta", """{"threadId":"thread-1","turnId":"t1","itemId":"a","delta":"captured"}""")
                        sock.reply(req, """{"data":[{"id":"t1","status":"completed","items":[{"id":"a","type":"agentMessage","text":"captured"}]}],"nextCursor":"page2"}""")
                        sock.event("item/agentMessage/delta", """{"threadId":"thread-1","turnId":"t1","itemId":"a","delta":" later"}""")
                    } else sock.reply(req, """{"data":[{"id":"t2","status":"inProgress","itemsView":"summary","items":[]}]}""")
                    true
                }
                "thread/items/list" -> {
                    val second = req.obj("params")?.string("cursor") != null
                    sock.reply(req, if (!second) """{"data":[{"turnId":"t2","item":{"id":"b","type":"agentMessage","text":"second"}}],"nextCursor":"items2"}"""
                        else """{"data":[{"turnId":"t2","item":{"id":"c","type":"agentMessage","text":"third"}}]}""")
                    true
                }
                else -> false
            }
        }
        h.client.connect(config); runCurrent(); h.client.openThread("thread-1"); runCurrent()
        assertEquals(listOf("t1", "t2"), h.client.state.value.turns.map { it.id })
        assertEquals("captured later", h.client.state.value.turns[0].items.single().text)
        assertEquals(listOf("b", "c"), h.client.state.value.turns[1].items.map { it.id })
        assertTrue(h.client.state.value.historyReady)
        h.client.stop()
    }

    @Test fun failedHistoryLoadCannotEnableSending() = runTest {
        val h = Harness(backgroundScope)
        h.transport.handler = { req, sock ->
            if (req.string("method") == "thread/resume") {
                sock.push(buildJsonObject { put("id", req["id"]!!); putJsonObject("error") { put("code", -1); put("message", "Missing thread") } }.toString())
                true
            } else false
        }
        h.client.connect(config); runCurrent(); h.client.openThread("missing"); runCurrent()
        assertFalse(h.client.state.value.historyReady)
        assertFalse(h.client.state.value.canSend)
        h.client.sendPrompt("no")
        assertTrue(h.transport.requests.none { it.string("method") == "turn/start" })
        h.client.stop()
    }

    @Test fun reconnectWithMissingSelectedThreadStillLetsUserChooseAnother() = runTest {
        val h = Harness(backgroundScope)
        h.client.connect(config); runCurrent(); h.client.newThread("/repo")
        h.transport.handler = { req, sock ->
            if (req.string("method") == "thread/resume") {
                sock.push(buildJsonObject { put("id", req["id"]!!); putJsonObject("error") { put("code", -1); put("message", "Thread not found") } }.toString())
                true
            } else false
        }
        h.client.reconnect(); runCurrent()
        assertEquals("connected", h.client.state.value.connection)
        assertNull(h.client.state.value.activeThreadId)
        assertNotNull(h.client.state.value.error)
        h.client.newThread("/another")
        assertTrue(h.client.state.value.canSend)
        h.client.stop()
    }

    @Test fun fileApprovalIsEnrichedByRecoveredPatchAndReplayedWithNewId() = runTest {
        val h = Harness(backgroundScope)
        h.client.connect(config); runCurrent(); h.client.newThread("/repo")
        h.transport.sockets.last().push("""{"id":"old","method":"item/fileChange/requestApproval","params":{"threadId":"thread-1","turnId":"t","itemId":"patch"}}""")
        runCurrent()
        h.transport.handler = { req, sock ->
            if (req.string("method") == "thread/resume") {
                sock.push("""{"id":"new","method":"item/fileChange/requestApproval","params":{"threadId":"thread-1","turnId":"t","itemId":"patch"}}""")
                false
            } else if (req.string("method") == "thread/turns/list") {
                sock.reply(req, """{"data":[{"id":"t","status":"inProgress","items":[{"id":"patch","type":"fileChange","status":"inProgress","changes":[{"path":"/repo/a.kt","diff":"+new line"}]}]}]}""")
                true
            } else false
        }
        h.client.reconnect(); runCurrent()
        val approval = h.client.state.value.approvals.single()
        assertEquals("\"new\"", approval.requestKey)
        assertTrue(approval.detail.contains("+new line"))
        h.client.answerApproval(approval.requestKey, "decline")
        assertEquals(JsonPrimitive("new"), h.transport.requests.last()["id"])
        assertEquals("decline", h.transport.requests.last().obj("result")?.string("decision"))
        h.client.stop()
    }

    @Test fun switchingHostsClearsCachedConversationAndApprovals() = runTest {
        val h = Harness(backgroundScope)
        h.client.connect(config); runCurrent(); h.client.newThread("/repo")
        h.client.connect(config.copy(endpoint = "ws://localhost:5500")); runCurrent()
        assertNull(h.client.state.value.activeThreadId)
        assertTrue(h.client.state.value.turns.isEmpty())
        h.client.stop()
    }

    @Test fun invalidCacheIsIgnoredAndRejectedPromptIsNotMarkedUncertain() = runTest {
        val store = MemorySessionStore().also { it.write("broken-json") }
        val h = Harness(backgroundScope, store = store)
        assertEquals(ClientState(), h.client.state.value)
        h.client.connect(config); runCurrent(); h.client.newThread("/repo")
        h.transport.handler = { req, sock ->
            if (req.string("method") == "turn/start") {
                sock.push(buildJsonObject { put("id", req["id"]!!); putJsonObject("error") { put("code", -32001); put("message", "Overloaded") } }.toString())
                true
            } else false
        }
        h.client.sendPrompt("hello")
        assertNull(h.client.state.value.uncertainPrompt)
        assertEquals("Overloaded", h.client.state.value.error)
        h.client.stop()
    }
}

private class Harness(scope: CoroutineScope, timeout: Long = 1_000, val store: MemorySessionStore = MemorySessionStore()) {
    val transport = FakeTransport()
    val client = CodexClient(transport, store, scope, requestTimeoutMillis = timeout, reconnectDelayMillis = 10)
}

internal class FakeTransport : RpcTransport {
    val requests = mutableListOf<JsonObject>()
    val sockets = mutableListOf<FakeSocket>()
    var handler: suspend (JsonObject, FakeSocket) -> Boolean = { _, _ -> false }
    override suspend fun open(config: ConnectionConfig): RpcSocket = FakeSocket(this).also { sockets += it }
    override fun close() { sockets.forEach { it.messages.close() } }
}

internal class FakeSocket(private val transport: FakeTransport) : RpcSocket {
    val messages = Channel<String>(Channel.UNLIMITED)
    suspend fun push(json: String) { messages.send(json) }
    suspend fun event(method: String, params: String) { push("""{"method":"$method","params":$params}""") }
    suspend fun reply(req: JsonObject, result: String) { push("""{"id":${req["id"]},"result":$result}""") }
    override suspend fun send(text: String) {
        val req = wireJson.parseToJsonElement(text).jsonObject
        transport.requests += req
        if (transport.handler(req, this)) return
        if (req["id"] == null || req.string("method") == null) return
        reply(req, when (req.string("method")) {
            "initialize" -> """{"userAgent":"test","platformFamily":"unix","platformOs":"linux"}"""
            "thread/list" -> """{"data":[]}"""
            "thread/start", "thread/resume" -> """{"thread":{"id":"thread-1","preview":"Test","cwd":"/repo","status":{"type":"idle"},"turns":[]}}"""
            "thread/turns/list", "thread/items/list" -> """{"data":[]}"""
            "turn/start" -> """{"turn":{"id":"turn-1","status":"inProgress","items":[]}}"""
            else -> "{}"
        })
    }
    override suspend fun receive(): String? = messages.receiveCatching().getOrNull()
    override suspend fun close() { messages.close() }
}
