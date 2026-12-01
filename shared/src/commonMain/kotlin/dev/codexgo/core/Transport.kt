package dev.codexgo.core

import io.ktor.client.*
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.websocket.*

data class ConnectionConfig(val endpoint: String, val token: String, val allowInsecure: Boolean = false) {
    fun validate() {
        val url = runCatching { Url(endpoint) }.getOrElse {
            throw IllegalArgumentException("Enter a valid ws:// or wss:// server address.")
        }
        require(url.protocol.name in listOf("ws", "wss")) { "Use a ws:// or wss:// address." }
        require(url.host.isNotBlank() && url.user.isNullOrEmpty() && url.password.isNullOrEmpty()) {
            "Use a server address without embedded credentials."
        }
        require(url.host.none { it.isWhitespace() } &&
            url.host.count { it == '[' } == url.host.count { it == ']' }) { "Enter a valid server hostname." }
        require(url.parameters.isEmpty() && url.fragment.isEmpty()) { "Do not put credentials in the server URL." }
        require(url.protocol.name == "wss" || allowInsecure) { "Use wss://, or explicitly enable insecure development access." }
        require(token.isNotBlank()) { "Enter the app-server bearer token." }
        require(!token.contains('\n') && !token.contains('\r')) { "Invalid bearer token." }
    }
    override fun toString(): String = "ConnectionConfig(endpoint=$endpoint, token=<redacted>, allowInsecure=$allowInsecure)"
}

interface RpcSocket {
    suspend fun send(text: String)
    suspend fun receive(): String?
    suspend fun close()
}

interface RpcTransport {
    suspend fun open(config: ConnectionConfig): RpcSocket
    fun close()
}

class KtorRpcTransport : RpcTransport {
    private val client = HttpClient { install(WebSockets) }
    override suspend fun open(config: ConnectionConfig): RpcSocket {
        config.validate()
        val session = client.webSocketSession {
            url(config.endpoint)
            header(HttpHeaders.Authorization, "Bearer ${config.token}")
        }
        return object : RpcSocket {
            override suspend fun send(text: String) { session.send(Frame.Text(text)) }
            override suspend fun receive(): String? {
                for (frame in session.incoming) if (frame is Frame.Text) return frame.readText()
                return null
            }
            override suspend fun close() { session.close() }
        }
    }
    override fun close() { client.close() }
}
