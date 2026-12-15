package com.folzy.sonar.core.community

import com.folzy.sonar.core.dm.DMAttachment
import com.folzy.sonar.core.dm.DMMessage
import com.folzy.sonar.core.dm.DMThread
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Групповые чаты «Общий», «Deep» (COMMUNITY Э4/Э6, docs/API.md «Групповые чаты») — порт iPhone
// `ios/Sonar/Core/Community/GroupsCore.swift` и ПК `windows/src/lib/groups/groups-core.ts`: сообщения переводятся в вид ЛС
// ([DMMessage], тред `g:<чат>`), чтобы их показывала та же лента. **Правила менять во всех местах: ПК, iPhone, Android**
// (тесты `GroupsCoreTest` / `CommunityCoreTests` / `groups-core.test.ts`). Без сети — чистая логика.

enum class GroupId(val raw: String, val title: String) {
    Public("public", "Общий"),
    Deep("deep", "Deep");

    companion object {
        fun of(raw: String): GroupId? = entries.firstOrNull { it.raw == raw }

        /** Неизвестный id (старый кэш, настройки или навигация с убранным чатом) → «Общий». */
        fun safe(raw: String): GroupId = of(raw) ?: Public
    }
}

data class GroupChat(
    val id: GroupId,
    val last: DMMessage?,
    val unread: Int,
    val myReadAt: Long,
    val canWrite: Boolean,
)

data class GroupsState(
    val chats: List<GroupChat>,
    val muted: Boolean,
    /** Мут до (мс Unix); `null` при [muted] — навсегда. */
    val mutedUntil: Long?,
)

/** Почему писать нельзя: мут. */
sealed interface GroupLock {
    data class Muted(val until: Long?) : GroupLock
}

/** Сообщение группы в виде ЛС и его автор (имя и аватар для подписи в ленте). */
data class GroupMessage(val message: DMMessage, val author: ListenerUser?)

object GroupsCore {
    const val PREFIX = "g:"

    fun thread(chat: GroupId): String = PREFIX + chat.raw

    fun isGroup(thread: String): Boolean = thread.startsWith(PREFIX)

    fun chat(thread: String): GroupId? = if (isGroup(thread)) GroupId.of(thread.removePrefix(PREFIX)) else null

    /** Сообщение группы (JSON-объект) → вид ЛС + автор. Без `id` или `chat_id` — `null`. */
    internal fun message(v: JsonElement?): GroupMessage? = with(CommunityJson) {
        val o = v as? JsonObject ?: return null
        val id = str(o["id"])
        val chat = str(o["chat_id"])
        if (id.isEmpty() || chat.isEmpty()) return null
        val author = CommunityCore.user(o["author"])
        val from = str(o["from"]).ifEmpty { author?.username.orEmpty() }
        val attachments = objects(o["attachments"])
            .filter { str(it["kind"]) == "track" && str(it["ref"]).isNotEmpty() }
            .map {
                DMAttachment.Track(str(it["ref"]), str(it["title"]), str(it["artist"]), str(it["cover_url"]).ifEmpty { null })
            }
        val edited = o["edited_at"]?.takeIf { it is JsonPrimitive && it !is JsonNull && !it.isString }
        val message = DMMessage(
            id = id,
            threadId = PREFIX + chat,
            from = from,
            text = str(o["text"]),
            attachments = attachments,
            replyTo = str(o["reply_to"]).ifEmpty { null },
            sentAt = long(o["sent_at"]),
            editedAt = edited?.let { long(it) },
            deleted = flag(o["deleted"]),
        )
        GroupMessage(message, author)
    }

    /** Ответ `GET /groups`. Неизвестные чаты пропускаем, порядок — Общий, Deep. */
    fun parse(raw: String): GroupsState? = with(CommunityJson) {
        val r = CommunityJson.parse(raw) as? JsonObject ?: return null
        val chats = objects(r["chats"]).mapNotNull { o ->
            val id = GroupId.of(str(o["id"])) ?: return@mapNotNull null
            GroupChat(id, message(o["last"])?.message, int(o["unread"]), long(o["my_read_at"]), flag(o["can_write"]))
        }.sortedBy { it.id.ordinal }
        val until = r["muted_until"]?.takeIf { it is JsonPrimitive && it !is JsonNull && !it.isString }
        GroupsState(chats, flag(r["muted"]), until?.let { long(it) })
    }

    /** Авторы последних сообщений в ответе `GET /groups` (имя и аватар для списка чатов). */
    fun lastAuthors(raw: String): List<ListenerUser> = with(CommunityJson) {
        val r = CommunityJson.parse(raw) as? JsonObject ?: return emptyList()
        objects(r["chats"]).mapNotNull { message(it["last"])?.author }
    }

    /** Тред для ленты: у групп нет собеседника и «прочитано» собеседником. */
    fun thread(chat: GroupChat): DMThread = DMThread(id = thread(chat.id), peer = null, roomId = null, peerReadAt = 0, myReadAt = chat.myReadAt)

    /** Тред чата с неизвестным id (старый кэш, настройки, убранный чат) → «Общий»; ЛС и известные чаты — как есть. */
    fun safeThread(thread: String): String = if (isGroup(thread) && chat(thread) == null) thread(GroupId.Public) else thread

    /** Почему писать нельзя: мут (истёк — можно). */
    fun lock(chat: GroupChat?, state: GroupsState, now: Long): GroupLock? {
        if (chat == null) return null
        val until = state.mutedUntil
        return if (state.muted && (until == null || until > now)) GroupLock.Muted(until) else null
    }

    /** Сообщения только доступных чатов: кончилась подписка — «Deep» пропал из списка вместе с историей. */
    fun visible(messages: List<DMMessage>, chats: List<GroupChat>): List<DMMessage> {
        val open = chats.mapTo(HashSet()) { thread(it.id) }
        return messages.filter { it.threadId in open }
    }

    /** Непрочитанные: счёт сервера или живые после «прочитано», своё и удалённое не считаем. */
    fun unread(chat: GroupChat, messages: List<DMMessage>, me: String): Int {
        val thread = thread(chat.id)
        val live = messages.count { it.threadId == thread && it.from != me && !it.deleted && it.sentAt > chat.myReadAt }
        return maxOf(chat.unread, live)
    }

    /** «Прочитано до» — не раньше последнего сообщения ленты (часы телефона могут отставать от сервера). */
    fun readAt(messages: List<DMMessage>, thread: String, now: Long): Long =
        maxOf(now, messages.filter { it.threadId == thread }.maxOfOrNull { it.sentAt } ?: 0L)
}
