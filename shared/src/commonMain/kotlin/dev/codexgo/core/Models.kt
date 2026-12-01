package dev.codexgo.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

internal val wireJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

@Serializable
data class ThreadSummary(
    val id: String,
    val title: String = "New conversation",
    val cwd: String = "",
    val status: String = "idle",
)

@Serializable
data class ConversationItem(
    val id: String,
    val type: String,
    val text: String = "",
    val status: String = "",
    val detail: String = "",
)

@Serializable
data class ConversationTurn(
    val id: String,
    val status: String = "inProgress",
    val items: List<ConversationItem> = emptyList(),
    val error: String? = null,
)

@Serializable
data class PendingApproval(
    val requestKey: String,
    val threadId: String,
    val turnId: String,
    val itemId: String,
    val title: String,
    val detail: String,
    val reason: String,
)

@Serializable
data class ClientState(
    val connection: String = "disconnected",
    val endpoint: String = "",
    val threads: List<ThreadSummary> = emptyList(),
    val nextCursor: String? = null,
    val activeThreadId: String? = null,
    val turns: List<ConversationTurn> = emptyList(),
    val approvals: List<PendingApproval> = emptyList(),
    val busy: Boolean = false,
    val historyReady: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
    val uncertainPrompt: String? = null,
    val uncertainThreadId: String? = null,
) {
    val canSend: Boolean get() = connection == "connected" && historyReady && activeThreadId != null && !busy && uncertainPrompt == null &&
        turns.none { it.status == "inProgress" } && approvals.isEmpty()
    val activeTurnId: String? get() = turns.lastOrNull { it.status == "inProgress" }?.id
}

interface SessionStore {
    fun read(): String?
    fun write(value: String)
}

class MemorySessionStore : SessionStore {
    private var value: String? = null
    override fun read(): String? = value
    override fun write(value: String) { this.value = value }
}

internal fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.obj(key: String): JsonObject? = get(key) as? JsonObject
internal fun JsonObject.array(key: String): JsonArray = get(key) as? JsonArray ?: JsonArray(emptyList())

internal fun JsonObject.toSummary() = ThreadSummary(
    id = string("id") ?: error("Thread has no id"),
    title = string("name")?.takeIf { it.isNotBlank() }
        ?: string("preview")?.takeIf { it.isNotBlank() } ?: "New conversation",
    cwd = string("cwd").orEmpty(),
    status = obj("status")?.string("type") ?: "idle",
)

internal fun JsonObject.toItem(): ConversationItem {
    val type = string("type") ?: "unknown"
    return ConversationItem(
        id = string("id") ?: error("Item has no id"), type = type,
        text = when (type) {
            "userMessage" -> array("content").mapNotNull { (it as? JsonObject)?.string("text") }.joinToString("\n")
            "agentMessage", "plan" -> string("text").orEmpty()
            "commandExecution" -> string("command").orEmpty()
            "fileChange" -> array("changes").mapNotNull { (it as? JsonObject)?.string("path") }.joinToString("\n")
            "reasoning" -> array("summary").mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString("\n")
            else -> string("tool") ?: type
        },
        status = string("status").orEmpty(),
        detail = when (type) {
            "commandExecution" -> string("aggregatedOutput").orEmpty()
            "fileChange" -> array("changes").joinToString("\n") { change ->
                val c = change as? JsonObject
                listOfNotNull(c?.string("path"), c?.string("diff")).joinToString("\n")
            }
            else -> ""
        },
    )
}

internal fun JsonObject.toTurn() = ConversationTurn(
    id = string("id") ?: error("Turn has no id"),
    status = string("status") ?: "inProgress",
    items = array("items").mapNotNull { (it as? JsonObject)?.toItem() },
    error = obj("error")?.string("message"),
)
