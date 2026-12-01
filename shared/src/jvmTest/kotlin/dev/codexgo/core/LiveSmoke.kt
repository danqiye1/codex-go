package dev.codexgo.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** No model calls and no changes to existing threads. Values and thread contents are never printed. */
fun main() = runBlocking {
    val url = System.getenv("CODEX_SMOKE_URL") ?: error("Set CODEX_SMOKE_URL")
    val token = System.getenv("CODEX_SMOKE_TOKEN") ?: error("Set CODEX_SMOKE_TOKEN")
    val scope = CoroutineScope(coroutineContext + SupervisorJob())
    val client = CodexClient(KtorRpcTransport(), MemorySessionStore(), scope)
    try {
        client.connect(ConnectionConfig(url, token, allowInsecure = url.startsWith("ws://127.0.0.1:")))
        withTimeout(30_000) { client.state.first { it.connection == "connected" || it.error != null } }
        check(client.state.value.connection == "connected") { "Handshake failed" }
        client.refreshThreads()
        client.stop()
        client.reconnect()
        withTimeout(30_000) { client.state.first { it.connection == "connected" || it.error != null } }
        check(client.state.value.connection == "connected") { "Reconnect failed" }
        println("PASS: authenticated WebSocket, initialize, thread/list, disconnect, reconnect")
    } finally { client.stop(); client.close(); scope.cancel() }
}
