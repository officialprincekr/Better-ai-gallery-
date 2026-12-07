package com.localmind.app.history

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** A history message. Private (incognito) content is never passed in here. */
data class ChatMessage(
    val role: String,
    val content: String,
    val createdAt: Long = System.currentTimeMillis(),
)

data class ChatSession(
    val id: String = UUID.randomUUID().toString(),
    val title: String = "New chat",
    val messages: List<ChatMessage> = emptyList(),
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
)

/**
 * Small dependency-free chat store.
 *
 * Sessions live in app-private storage, are written atomically, and can be
 * searched or deleted independently. Keeping this outside MainActivity means a
 * future Room or encrypted store can replace it without touching the engine or
 * the renderer.
 */
class ChatRepository(context: Context) {
    private val file = File(context.filesDir, "chat_history.json")
    private val temp = File(context.filesDir, "chat_history.json.tmp")

    @Synchronized
    fun all(): List<ChatSession> = read().sortedByDescending { it.updatedAt }

    @Synchronized
    fun find(id: String): ChatSession? = read().firstOrNull { it.id == id }

    @Synchronized
    fun search(query: String): List<ChatSession> {
        val needle = query.trim()
        if (needle.isEmpty()) return all()
        return read().filter { chat ->
            chat.title.contains(needle, ignoreCase = true) ||
                chat.messages.any { it.content.contains(needle, ignoreCase = true) }
        }.sortedByDescending { it.updatedAt }
    }

    @Synchronized
    fun save(session: ChatSession) {
        val sessions = read().toMutableList()
        val clean = session.copy(
            title = session.title.cleanTitle(session.messages),
            messages = session.messages.filter { it.content.isNotBlank() },
            updatedAt = System.currentTimeMillis(),
        )
        if (clean.messages.isEmpty()) return
        val index = sessions.indexOfFirst { it.id == clean.id }
        if (index >= 0) sessions[index] = clean else sessions += clean
        write(sessions.sortedByDescending { it.updatedAt }.take(MAX_CHATS))
    }

    @Synchronized
    fun delete(id: String) {
        write(read().filterNot { it.id == id })
    }

    @Synchronized
    fun clear() {
        if (file.exists()) file.delete()
        if (temp.exists()) temp.delete()
    }

    private fun read(): List<ChatSession> {
        if (!file.isFile) return emptyList()
        return runCatching {
            val root = JSONArray(file.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until root.length()) {
                    val item = root.optJSONObject(i) ?: continue
                    val messagesJson = item.optJSONArray("messages") ?: JSONArray()
                    val messages = buildList {
                        for (j in 0 until messagesJson.length()) {
                            val message = messagesJson.optJSONObject(j) ?: continue
                            val role = message.optString("role")
                            val content = message.optString("content")
                            if (role.isNotBlank() && content.isNotBlank()) {
                                add(ChatMessage(role, content, message.optLong("createdAt")))
                            }
                        }
                    }
                    add(
                        ChatSession(
                            id = item.optString("id").ifBlank { UUID.randomUUID().toString() },
                            title = item.optString("title", "New chat"),
                            messages = messages,
                            createdAt = item.optLong("createdAt", System.currentTimeMillis()),
                            updatedAt = item.optLong("updatedAt", System.currentTimeMillis()),
                        ),
                    )
                }
            }
        }.getOrElse { emptyList() }
    }

    private fun write(sessions: List<ChatSession>) {
        val root = JSONArray()
        sessions.forEach { chat ->
            root.put(JSONObject().apply {
                put("id", chat.id)
                put("title", chat.title)
                put("createdAt", chat.createdAt)
                put("updatedAt", chat.updatedAt)
                put("messages", JSONArray().apply {
                    chat.messages.forEach { message ->
                        put(JSONObject().apply {
                            put("role", message.role)
                            put("content", message.content)
                            put("createdAt", message.createdAt)
                        })
                    }
                })
            })
        }
        temp.writeText(root.toString(), Charsets.UTF_8)
        if (file.exists() && !file.delete()) {
            temp.delete()
            return
        }
        if (!temp.renameTo(file)) {
            file.writeText(root.toString(), Charsets.UTF_8)
            temp.delete()
        }
    }

    private fun String.cleanTitle(messages: List<ChatMessage>): String {
        if (isNotBlank() && this != "New chat") return trim().take(MAX_TITLE_CHARS)
        return messages.firstOrNull { it.role == "user" }
            ?.content
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.take(MAX_TITLE_CHARS)
            ?.ifBlank { "New chat" }
            ?: "New chat"
    }

    private companion object {
        const val MAX_CHATS = 100
        const val MAX_TITLE_CHARS = 60
    }
}
