package dev.codexgo.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import kotlin.random.Random

internal class RpcFailure(val code: Int, message: String) : Exception(message)
internal class ConnectionLost : Exception("Connection lost")
private data class Reply(val value: JsonObject, val sequence: Long)
private data class BufferedEvent(val value: JsonObject, val sequence: Long)

/** Confine calls and the supplied scope to one dispatcher (Main on mobile). */
class CodexClient(
    private val transport: RpcTransport,
    private val store: SessionStore,
    private val scope: CoroutineScope,
    private val requestTimeoutMillis: Long = 30_000,
    private val reconnectDelayMillis: Long = 500,
) {
    private val mutableState = MutableStateFlow(load())
    val state: StateFlow<ClientState> = mutableState.asStateFlow()
    private val operations = Mutex()
    private val pending = mutableMapOf<String, CompletableDeferred<Reply>>()
    private var socket: RpcSocket? = null
    private var connectionJob: Job? = null
    private var persistenceJob: Job? = null
    private var config: ConnectionConfig? = null
    private var requestCounter = 0L
    private var sequence = 0L
    private var bufferedEvents: MutableList<BufferedEvent>? = null
    private val approvalIds = mutableMapOf<String, JsonElement>()

    private fun load(): ClientState = runCatching {
        store.read()?.let { wireJson.decodeFromString<ClientState>(it) }
    }.getOrNull()?.copy(connection = "disconnected", approvals = emptyList(), busy = false, historyReady = false, error = null)
        ?: ClientState()

    private fun update(transform: (ClientState) -> ClientState) {
        mutableState.update { before ->
            val next = transform(before)
            next.copy(approvals = next.approvals.map { approval ->
                val item = next.turns.firstOrNull { it.id == approval.turnId }?.items
                    ?.firstOrNull { it.id == approval.itemId && it.type == "fileChange" }
                if (item == null || approval.threadId != next.activeThreadId) approval else approval.copy(
                    detail = listOf(item.text, item.detail).filter { it.isNotBlank() }.distinct().joinToString("\n"))
            })
        }
        persistenceJob?.cancel()
        persistenceJob = scope.launch {
            delay(250)
            runCatching { persist() }.onFailure {
                mutableState.update { it.copy(error = "Local history could not be saved. Check device storage.") }
            }
        }
    }

    private fun persist() {
        // Tokens are never part of ClientState. Approval IDs belong to a connection, not the cache.
        val snapshot = state.value.copy(connection = "disconnected", approvals = emptyList(), busy = false, error = null)
        store.write(wireJson.encodeToString(snapshot))
    }

    suspend fun connect(newConfig: ConnectionConfig) {
        try { newConfig.validate() } catch (e: IllegalArgumentException) {
            update { it.copy(error = e.message) }; return
        }
        stop()
        if (state.value.endpoint != newConfig.endpoint) {
            update { ClientState(endpoint = newConfig.endpoint) }
        }
        config = newConfig
        connectionJob = scope.launch { connectionLoop(newConfig) }
    }

    /** Disconnecting never interrupts the server-side turn. */
    suspend fun stop() {
        connectionJob?.cancelAndJoin()
        connectionJob = null
        clearConnection()
        update { it.copy(connection = "disconnected", busy = false, approvals = emptyList()) }
        runCatching { persist() }
    }

    suspend fun reconnect() { config?.let { connect(it) } }

    private suspend fun connectionLoop(connection: ConnectionConfig) {
        var failures = 0
        while (currentCoroutineContext().isActive) {
            update { it.copy(connection = if (failures == 0) "connecting" else "reconnecting", error = null, historyReady = false) }
            var reader: Job? = null
            var failure: Throwable? = null
            try {
                socket = withTimeout(15_000) { transport.open(connection) }
                reader = scope.launch {
                    try {
                        while (isActive) {
                            val raw = socket?.receive() ?: break
                            receive(wireJson.parseToJsonElement(raw).jsonObject)
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* The connection loop handles recovery. */ }
                    finally { failPending() }
                }
                call("initialize", buildJsonObject {
                    putJsonObject("clientInfo") {
                        put("name", "codex_go"); put("title", "Codex Go"); put("version", "0.1.0")
                    }
                })
                notify("initialized", buildJsonObject {})
                update { it.copy(connection = "recovering") }
                operations.withLock {
                    refreshThreadsInternal(false)
                    state.value.activeThreadId?.let { id ->
                        try { hydrate(id) } catch (e: RpcFailure) {
                            update { it.copy(activeThreadId = null, turns = emptyList(), historyReady = false,
                                error = "Could not restore the selected conversation: ${e.message}. Select another thread.") }
                        }
                    }
                }
                update { it.copy(connection = "connected", notice = if (failures > 0) "Reconnected. History refreshed from the host." else null) }
                failures = 0
                reader.join()
                throw ConnectionLost()
            } catch (e: CancellationException) {
                if (e !is TimeoutCancellationException) throw e
                failure = e
            } catch (e: Exception) {
                failure = e
            } finally {
                reader?.cancelAndJoin()
                clearConnection()
            }
            failures++
            if (failure is RpcFailure || failures >= 6) {
                update { it.copy(connection = "disconnected", busy = false,
                    error = if (failure is RpcFailure) "Server rejected setup: ${failure.message}"
                        else "Unable to connect. Check the address, token, and host, then reconnect.") }
                return
            }
            update { it.copy(connection = "reconnecting", busy = false,
                notice = "Connection lost. Reconnecting; submitted prompts will not be resent.") }
            val base = (reconnectDelayMillis * (1L shl (failures - 1))).coerceAtMost(15_000)
            delay(base + Random.nextLong((base / 4).coerceAtLeast(1)))
        }
    }

    private suspend fun clearConnection() {
        val old = socket
        socket = null
        withContext(NonCancellable) { runCatching { withTimeout(1_000) { old?.close() } } }
        failPending()
        bufferedEvents = null
        approvalIds.clear()
        update { it.copy(approvals = emptyList()) }
    }

    private fun failPending() {
        pending.values.toList().forEach { it.completeExceptionally(ConnectionLost()) }
        pending.clear()
    }

    private suspend fun call(method: String, params: JsonObject): Reply {
        val id = "codex-go-${++requestCounter}"
        val deferred = CompletableDeferred<Reply>()
        pending[id] = deferred
        try {
            val current = socket ?: throw ConnectionLost()
            current.send(buildJsonObject { put("id", id); put("method", method); put("params", params) }.toString())
            return withTimeout(requestTimeoutMillis) { deferred.await() }
        } catch (e: TimeoutCancellationException) {
            // A fresh connection forces authoritative reconciliation after an ambiguous timeout.
            runCatching { socket?.close() }
            throw ConnectionLost()
        } finally { pending.remove(id) }
    }

    private suspend fun notify(method: String, params: JsonObject) {
        (socket ?: throw ConnectionLost()).send(buildJsonObject { put("method", method); put("params", params) }.toString())
    }

    private suspend fun receive(message: JsonObject) {
        sequence++
        val method = message.string("method")
        val id = message["id"]
        if (method == null && id != null) {
            val waiter = pending[(id as? JsonPrimitive)?.content] ?: return
            val error = message.obj("error")
            if (error != null) waiter.completeExceptionally(RpcFailure(
                error["code"]?.jsonPrimitive?.intOrNull ?: -1, error.string("message") ?: "Request failed"))
            else waiter.complete(Reply(message.obj("result") ?: buildJsonObject {}, sequence))
        } else if (id != null) {
            val params = message.obj("params") ?: buildJsonObject {}
            if (method in listOf("item/commandExecution/requestApproval", "item/fileChange/requestApproval")) {
                val key = id.toString()
                approvalIds[key] = id
                val itemId = params.string("itemId").orEmpty()
                val existingItem = state.value.turns.flatMap { it.items }.firstOrNull { it.id == itemId }
                val approval = PendingApproval(key, params.string("threadId").orEmpty(), params.string("turnId").orEmpty(),
                    itemId, if (method?.contains("commandExecution") == true) "Run command?" else "Apply file changes?",
                    listOfNotNull(params.string("command"), params.string("cwd"), existingItem?.text, existingItem?.detail)
                        .distinct().filter { it.isNotBlank() }.joinToString("\n"),
                    params.string("reason") ?: "Codex needs your approval to continue.")
                update { it.copy(approvals = it.approvals.filterNot { a -> a.requestKey == key } + approval) }
            } else {
                // Fail explicitly instead of leaving an unsupported tool/auth request hanging.
                socket?.send(buildJsonObject {
                    put("id", id)
                    putJsonObject("error") { put("code", -32601); put("message", "Codex Go does not support this request: $method") }
                }.toString())
                update { it.copy(error = "The host requested an unsupported interaction: $method") }
            }
        } else if (method != null) {
            val event = BufferedEvent(message, sequence)
            if (bufferedEvents != null) bufferedEvents!!.add(event) else reduce(event.value)
        }
    }

    suspend fun refreshThreads(loadMore: Boolean = false) = action { refreshThreadsInternal(loadMore) }

    private suspend fun refreshThreadsInternal(loadMore: Boolean) {
        if (loadMore && state.value.nextCursor == null) return
        val result = call("thread/list", buildJsonObject {
            put("limit", 50); put("sortKey", "updated_at")
            if (loadMore) put("cursor", state.value.nextCursor)
        }).value
        val page = result.array("data").map { it.jsonObject.toSummary() }
        update { it.copy(threads = ((if (loadMore) it.threads else emptyList()) + page).distinctBy { t -> t.id },
            nextCursor = result.string("nextCursor")) }
    }

    suspend fun openThread(threadId: String) = action {
        update { it.copy(historyReady = false) }
        if (state.value.activeThreadId != threadId) {
            update { it.copy(activeThreadId = threadId, turns = emptyList()) }
        }
        hydrate(threadId)
    }

    suspend fun newThread(cwd: String) = action {
        require(cwd.startsWith("/") || Regex("^[A-Za-z]:[\\\\/].*").matches(cwd)) {
            "Enter an absolute repository path on the host."
        }
        val thread = call("thread/start", buildJsonObject { put("cwd", cwd) }).value.obj("thread")
            ?: error("Missing thread")
        update { it.copy(activeThreadId = thread.string("id"), turns = emptyList(), historyReady = true,
            threads = listOf(thread.toSummary()) + it.threads.filterNot { t -> t.id == thread.string("id") }) }
    }

    private suspend fun hydrate(threadId: String) {
        bufferedEvents = mutableListOf()
        val turnBoundaries = mutableMapOf<String, Long>()
        val itemBoundaries = mutableMapOf<String, Long>()
        try {
            val resumed = call("thread/resume", buildJsonObject { put("threadId", threadId); put("excludeTurns", true) })
            val turns = mutableListOf<ConversationTurn>()
            var cursor: String? = null
            do {
                val page = call("thread/turns/list", buildJsonObject {
                    put("threadId", threadId); put("limit", 50); put("sortDirection", "asc"); put("itemsView", "full")
                    cursor?.let { put("cursor", it) }
                })
                for (raw in page.value.array("data")) {
                    val rawTurn = raw.jsonObject
                    var turn = rawTurn.toTurn()
                    turnBoundaries[turn.id] = page.sequence
                    turn.items.forEach { itemBoundaries[it.id] = page.sequence }
                    if (rawTurn.string("itemsView") in listOf("summary", "notLoaded")) {
                        val items = mutableListOf<ConversationItem>()
                        var itemCursor: String? = null
                        do {
                            val itemsPage = call("thread/items/list", buildJsonObject {
                                put("threadId", threadId); put("turnId", turn.id); put("limit", 100)
                                itemCursor?.let { put("cursor", it) }
                            })
                            itemsPage.value.array("data").forEach { entry ->
                                val item = entry.jsonObject.obj("item")!!.toItem()
                                items += item; itemBoundaries[item.id] = itemsPage.sequence
                            }
                            itemCursor = itemsPage.value.string("nextCursor")
                        } while (itemCursor != null)
                        turn = turn.copy(items = items.distinctBy { it.id })
                    }
                    turns += turn
                }
                cursor = page.value.string("nextCursor")
            } while (cursor != null)
            update { current ->
                val summary = resumed.value.obj("thread")?.toSummary()
                current.copy(turns = turns.distinctBy { it.id }, historyReady = true, threads = if (summary == null) current.threads else
                    current.threads.map { if (it.id == threadId) summary else it })
            }
            // Each snapshot has a receive-order boundary. Do not apply deltas already captured in it.
            val events = bufferedEvents.orEmpty().toList()
            bufferedEvents = null
            for (event in events) {
                val p = event.value.obj("params") ?: continue
                val method = event.value.string("method").orEmpty()
                val itemId = p.string("itemId") ?: p.obj("item")?.string("id")
                val turnId = p.string("turnId") ?: p.obj("turn")?.string("id")
                val boundary = when {
                    p.string("threadId") != threadId -> 0L
                    method.startsWith("item/") -> itemBoundaries[itemId] ?: 0L
                    method.startsWith("turn/") -> turnBoundaries[turnId] ?: 0L
                    else -> 0L
                }
                if (event.sequence > boundary) reduce(event.value)
            }
        } finally { bufferedEvents = null }
    }

    suspend fun sendPrompt(text: String) = action {
        require(text.isNotBlank()) { "Enter a message." }
        val s = state.value
        require(s.historyReady) { "Refresh this conversation before sending a message." }
        require(s.uncertainPrompt == null && s.activeTurnId == null && s.approvals.isEmpty()) { "Resolve the current turn before sending another message." }
        val threadId = s.activeThreadId ?: error("Create or select a conversation first.")
        update { it.copy(uncertainPrompt = text, uncertainThreadId = threadId) }
        persist() // Survives process death between sending and receiving the acknowledgement.
        try {
            val reply = call("turn/start", buildJsonObject {
                put("threadId", threadId)
                putJsonArray("input") { add(buildJsonObject { put("type", "text"); put("text", text) }) }
            })
            reply.value.obj("turn")?.toTurn()?.let { turn ->
                update { current ->
                    val already = current.turns.firstOrNull { it.id == turn.id }
                    current.copy(turns = if (already == null) current.turns + turn else current.turns)
                }
            }
            update { it.copy(uncertainPrompt = null, uncertainThreadId = null) }; persist()
        } catch (e: RpcFailure) {
            update { it.copy(uncertainPrompt = null, uncertainThreadId = null) }; persist(); throw e
        } catch (e: Exception) {
            update { it.copy(notice = "Delivery is unknown. Check the recovered conversation before sending again.") }
            throw e
        }
    }

    fun acknowledgeUncertainPrompt() {
        val s = state.value
        if (s.connection != "connected" || !s.historyReady || s.activeThreadId != s.uncertainThreadId) return
        update { it.copy(uncertainPrompt = null, uncertainThreadId = null, notice = "Delivery warning dismissed. No prompt was resent.") }
        runCatching { persist() }
    }

    suspend fun interrupt() = action {
        val s = state.value
        val thread = s.activeThreadId ?: return@action
        val turn = s.activeTurnId ?: return@action
        call("turn/interrupt", buildJsonObject { put("threadId", thread); put("turnId", turn) })
    }

    suspend fun answerApproval(key: String, decision: String) = action {
        require(decision in listOf("accept", "decline", "cancel")) { "Invalid approval decision" }
        val id = approvalIds[key] ?: error("This approval expired. Refresh the conversation.")
        (socket ?: throw ConnectionLost()).send(buildJsonObject {
            put("id", id); putJsonObject("result") { put("decision", decision) }
        }.toString())
        approvalIds.remove(key)
        update { it.copy(approvals = it.approvals.filterNot { a -> a.requestKey == key }) }
    }

    private suspend fun action(block: suspend () -> Unit) {
        if (state.value.connection != "connected" || !operations.tryLock()) return
        update { it.copy(busy = true, error = null) }
        try { block() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { update { it.copy(error = when (e) {
            is ConnectionLost -> "Connection lost. Reconnect to recover the host's current state."
            is RpcFailure, is IllegalArgumentException -> e.message
            else -> "The operation failed. Refresh the conversation and try again."
        }) } }
        finally { update { it.copy(busy = false) }; operations.unlock() }
    }

    private fun reduce(message: JsonObject) {
        val method = message.string("method") ?: return
        val p = message.obj("params") ?: return
        if (method == "serverRequest/resolved") {
            val key = p["requestId"].toString()
            approvalIds.remove(key)
            update { it.copy(approvals = it.approvals.filterNot { a -> a.requestKey == key }) }
            return
        }
        if (method == "thread/started") {
            p.obj("thread")?.toSummary()?.let { t -> update { it.copy(threads = listOf(t) + it.threads.filterNot { old -> old.id == t.id }) } }
            return
        }
        if (method == "thread/status/changed") {
            update { s -> s.copy(threads = s.threads.map { if (it.id == p.string("threadId"))
                it.copy(status = p.obj("status")?.string("type") ?: it.status) else it }) }
            return
        }
        if (p.string("threadId") != state.value.activeThreadId) return
        when (method) {
            "turn/started", "turn/completed" -> {
                val turn = p.obj("turn")?.toTurn() ?: return
                if (method == "turn/completed") state.value.approvals.filter { it.turnId == turn.id }
                    .forEach { approvalIds.remove(it.requestKey) }
                update { s ->
                    val old = s.turns.firstOrNull { it.id == turn.id }
                    val merged = turn.copy(items = if (turn.items.isEmpty()) old?.items ?: emptyList() else turn.items)
                    s.copy(turns = if (old == null) s.turns + merged else s.turns.map { if (it.id == turn.id) merged else it },
                        approvals = if (method == "turn/completed") s.approvals.filterNot { it.turnId == turn.id } else s.approvals,
                        error = turn.error ?: s.error)
                }
            }
            "item/started", "item/completed" -> {
                val item = p.obj("item")?.toItem() ?: return
                updateItem(p.string("turnId") ?: return, item.id) { item }
            }
            "item/agentMessage/delta", "item/commandExecution/outputDelta", "item/plan/delta" -> {
                val itemId = p.string("itemId") ?: return
                val turnId = p.string("turnId") ?: return
                val delta = p.string("delta").orEmpty()
                updateItem(turnId, itemId) { existing ->
                    val item = existing ?: ConversationItem(itemId,
                        if (method.contains("commandExecution")) "commandExecution" else "agentMessage")
                    if (method.contains("outputDelta")) item.copy(detail = item.detail + delta) else item.copy(text = item.text + delta)
                }
            }
            "error" -> update { it.copy(error = p.obj("error")?.string("message") ?: "The host reported an error.") }
        }
    }

    private fun updateItem(turnId: String, itemId: String, transform: (ConversationItem?) -> ConversationItem) {
        update { s ->
            val oldTurn = s.turns.firstOrNull { it.id == turnId } ?: ConversationTurn(turnId)
            val item = transform(oldTurn.items.firstOrNull { it.id == itemId })
            val turn = oldTurn.copy(items = if (oldTurn.items.none { it.id == itemId }) oldTurn.items + item else
                oldTurn.items.map { if (it.id == itemId) item else it })
            s.copy(turns = if (s.turns.none { it.id == turnId }) s.turns + turn else s.turns.map { if (it.id == turnId) turn else it })
        }
    }

    fun close() {
        runCatching { persist() }
        connectionJob?.cancel(); persistenceJob?.cancel()
        transport.close()
    }
}
