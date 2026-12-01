package dev.codexgo.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect

class StateSubscription(private val job: Job) { fun cancel() { job.cancel() } }

/** Small callback API for SwiftUI; Android may also observe the StateFlow directly. */
class MobileClient(store: SessionStore) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val client = CodexClient(KtorRpcTransport(), store, scope)
    val currentState: ClientState get() = client.state.value
    fun observe(callback: (ClientState) -> Unit): StateSubscription =
        StateSubscription(scope.launch { client.state.collect(callback) })
    fun connect(endpoint: String, token: String, allowInsecure: Boolean) {
        scope.launch { client.connect(ConnectionConfig(endpoint.trim(), token.trim(), allowInsecure)) }
    }
    fun reconnect() { scope.launch { client.reconnect() } }
    fun disconnect() { scope.launch { client.stop() } }
    fun refreshThreads() { scope.launch { client.refreshThreads() } }
    fun loadMoreThreads() { scope.launch { client.refreshThreads(true) } }
    fun openThread(id: String) { scope.launch { client.openThread(id) } }
    fun newThread(cwd: String) { scope.launch { client.newThread(cwd.trim()) } }
    fun sendPrompt(text: String) { scope.launch { client.sendPrompt(text.trim()) } }
    fun interrupt() { scope.launch { client.interrupt() } }
    fun answerApproval(key: String, decision: String) { scope.launch { client.answerApproval(key, decision) } }
    fun acknowledgeUncertainPrompt() { client.acknowledgeUncertainPrompt() }
    fun close() { client.close(); scope.cancel() }
}
