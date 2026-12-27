package com.folzy.sonar.core.dm

import com.folzy.sonar.core.model.SonarJson
import kotlin.random.Random
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

// Формы сервера для ЛС (docs/API.md «Личные сообщения», «Живые события») и чистые правила поверх них — без сети и сокета:
// разбор события сокета, слияние сообщений, непрочитанные. Порт `DMWireMessage`, `DMWire` и `DMStore.handle` из
// `ios/Sonar/Core/DM/DMLive.swift` и ПК `windows/src/lib/dm/dm-live.svelte.ts` — **менять во всех местах**; тесты — `DMWireTest`.

/** Сообщение в виде сервера (`Message` из API.md). */
@Serializable
data class DMWireMessage(
    val id: String,
    @SerialName("thread_id") val threadId: String,
    val from: String? = null,
    val text: String = "",
    val attachments: List<Attachment> = emptyList(),
    @SerialName("reply_to") val replyTo: String? = null,
    @SerialName("sent_at") val sentAt: Long,
    @SerialName("edited_at") val editedAt: Long? = null,
    val deleted: Boolean = false,
) {
    @Serializable
    data class Attachment(
        val kind: String,
        val ref: String? = null,
        val title: String? = null,
        val artist: String? = null,
        @SerialName("cover_url") val coverUrl: String? = null,
        val id: String? = null,
        val count: Int? = null,
        @SerialName("room_id") val roomId: String? = null,
        val host: String? = null,
    )

    fun toModel(): DMMessage = DMMessage(
        id = id,
        threadId = threadId,
        from = from.orEmpty(),
        text = text,
        attachments = attachments.mapNotNull(DMWire::attachment),
        replyTo = replyTo,
        sentAt = sentAt,
        editedAt = editedAt,
        deleted = deleted,
    )
}

/** Собеседник в списке тредов. */
@Serializable
data class DMWirePeer(
    val username: String,
    @SerialName("display_name") val displayName: String = "",
)

/** Тред в списке (`GET /dm/threads`): с последним сообщением и числом непрочитанных. */
@Serializable
data class DMWireThread(
    val id: String,
    @SerialName("room_id") val roomId: String? = null,
    val peer: DMWirePeer? = null,
    val last: DMWireMessage? = null,
    val unread: Int? = null,
    @SerialName("my_read_at") val myReadAt: Long = 0,
    @SerialName("peer_read_at") val peerReadAt: Long = 0,
)

@Serializable
internal data class DMThreadsBody(val threads: List<DMWireThread> = emptyList())

@Serializable
internal data class DMMessagesBody(
    val messages: List<DMWireMessage> = emptyList(),
    @SerialName("has_older") val hasOlder: Boolean? = null,
    @SerialName("unread_before") val unreadBefore: Boolean? = null,
)

@Serializable
internal data class DMOpenBody(val username: String)

@Serializable
internal data class DMOpenReply(val id: String)

@Serializable
internal data class DMSendBody(
    val id: String,
    val text: String,
    val attachments: List<DMWireMessage.Attachment>,
    @SerialName("reply_to") val replyTo: String? = null,
)

@Serializable
internal data class DMEditBody(val text: String)

@Serializable
internal data class DMReadBody(val at: Long)

@Serializable
internal data class DMReadReply(val at: Long = 0)

object DMWire {
    private const val CLIENT_ID_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"
    private const val CLIENT_ID_LENGTH = 20

    fun attachment(a: DMWireMessage.Attachment): DMAttachment? = when (a.kind) {
        "track" -> {
            val ref = a.ref
            val title = a.title
            if (ref == null || title == null) null else DMAttachment.Track(ref, title, a.artist.orEmpty(), a.coverUrl)
        }
        "playlist" -> {
            val id = a.id
            val title = a.title
            if (id == null || title == null) null else DMAttachment.Playlist(id, title, a.count ?: 0, a.coverUrl)
        }
        "room" -> a.roomId?.let { DMAttachment.Room(it, a.host.orEmpty(), a.title.orEmpty()) }
        else -> null
    }

    fun wire(a: DMAttachment): DMWireMessage.Attachment = when (a) {
        is DMAttachment.Track -> DMWireMessage.Attachment(kind = "track", ref = a.ref, title = a.title, artist = a.artist, coverUrl = a.coverUrl)
        is DMAttachment.Playlist -> DMWireMessage.Attachment(kind = "playlist", title = a.title, coverUrl = a.coverUrl, id = a.id, count = a.count)
        is DMAttachment.Room -> DMWireMessage.Attachment(kind = "room", title = a.title, roomId = a.roomId, host = a.host)
    }

    /** Клиентский id — формат сервера `m_[A-Za-z0-9_-]{6,40}`; повтор отправки с тем же id не задваивает сообщение. */
    fun clientId(random: Random = Random.Default): String =
        "m_" + String(CharArray(CLIENT_ID_LENGTH) { CLIENT_ID_ALPHABET[random.nextInt(CLIENT_ID_ALPHABET.length)] })

    /** Тот же id — замена (повтор, правка), новый — в конец. Как ПК `upsert`. */
    fun upsert(list: List<DMMessage>, m: DMMessage): List<DMMessage> {
        val i = list.indexOfFirst { it.id == m.id }
        return if (i < 0) list + m else list.toMutableList().also { it[i] = m }
    }

    /** Id в пути запроса: только знаки клиентского и серверного id (`[A-Za-z0-9_-]`). */
    fun pathId(id: String): String = id.filter { (it in 'a'..'z') || (it in 'A'..'Z') || (it in '0'..'9') || it == '_' || it == '-' }
}

/** Событие `WS /api/live`, как его видит ядро ЛС. */
sealed interface LiveEvent {
    /** `dm.message`, `dm.edit`, `dm.delete`. */
    data class Message(val type: String, val message: DMMessage) : LiveEvent

    /** `dm.read`: собеседник (`user`) прочитал тред до `at`. */
    data class Read(val threadId: String, val user: String?, val at: Long) : LiveEvent

    /** `group.*` — групповые чаты: целиком уходят их хранилищу (у группового сообщения нет `thread_id`). */
    data class Group(val raw: JsonObject) : LiveEvent

    /** `inbox.item` — реакция или предложение трека. */
    data class Inbox(val item: JsonObject) : LiveEvent

    /** `hello`, `pong`, `friend.request`, `room.*` и прочее, чем ЛС не занимаются. */
    data class Other(val type: String, val raw: JsonObject) : LiveEvent

    /** Не JSON, нет `type` или у события не та форма — теряем, как на iPhone. */
    data object Ignored : LiveEvent

    companion object {
        private val DM_MESSAGE_TYPES = setOf("dm.message", "dm.edit", "dm.delete")

        /** Кадр сокета → событие. Групповые разбираются раньше ЛС: иначе их сообщение без `thread_id` пропало бы целиком. */
        fun parse(text: String): LiveEvent {
            val raw = try {
                SonarJson.parseToJsonElement(text).jsonObject
            } catch (_: IllegalArgumentException) {
                return Ignored
            }
            val type = (raw["type"] as? JsonPrimitive)?.contentOrNull ?: return Ignored
            return when {
                type.startsWith("group.") -> Group(raw)
                type in DM_MESSAGE_TYPES -> message(type, raw)
                type == "dm.read" -> read(raw)
                type == "inbox.item" -> (raw["item"] as? JsonObject)?.let(::Inbox) ?: Ignored
                else -> Other(type, raw)
            }
        }

        private fun message(type: String, raw: JsonObject): LiveEvent {
            val element = raw["message"] as? JsonObject ?: return Ignored
            val wire = try {
                SonarJson.decodeFromJsonElement(DMWireMessage.serializer(), element)
            } catch (_: IllegalArgumentException) {
                return Ignored
            }
            return Message(type, wire.toModel())
        }

        private fun read(raw: JsonObject): LiveEvent {
            val thread = (raw["thread_id"] as? JsonPrimitive)?.contentOrNull ?: return Ignored
            val at = (raw["at"] as? JsonPrimitive)?.longOrNull ?: return Ignored
            return Read(thread, (raw["user"] as? JsonPrimitive)?.contentOrNull, at)
        }
    }
}

data class DMHistory(val first: DMMessage, val last: DMMessage, val more: Boolean, val unreadBefore: Boolean)

/** Всё, что ядро ЛС знает: треды, ленты, имена, непрочитанные. Неизменяемое — меняют чистые функции ниже. */
data class DMState(
    /** Чьё это состояние (ник вошедшего): ленты прошлого аккаунта чужому не показываем. */
    val me: String = "",
    val threads: List<DMThread> = emptyList(),
    val messages: List<DMMessage> = emptyList(),
    /** Ник → как показывать (отображаемое имя или сам ник). */
    val names: Map<String, String> = emptyMap(),
    /** Непрочитанные по треду с сервера: ленты остальных тредов мы не тянем. */
    val serverUnread: Map<String, Int> = emptyMap(),
    val loaded: Boolean = false,
    /** Загрузка списка завершилась ошибкой; причины (HTTP или сеть) в этом флаге нет. */
    val loadFailed: Boolean = false,
    val history: Map<String, DMHistory> = emptyMap(),
    /** Временно недоступные личные треды. Вернуть их может только свежий список сервера. */
    val hiddenThreads: Set<String> = emptySet(),
    val contactRevision: Long = 0,
) {
    fun unread(thread: DMThread): Int = DMCore.unread(thread, messages, me, serverUnread)

    /** Непрочитанные по всем тредам — для значка. */
    val totalUnread: Int get() = threads.sumOf(::unread)

    fun timeline(threadId: String): List<DMMessage> = DMCore.timeline(messages, threadId)

    fun nameOf(username: String): String = names[username] ?: username
}

/** Что после события надо сделать вызывающему. */
data class DMReduced(val state: DMState, val reloadThreads: Boolean = false)

/** Чистые переходы `DMState` (то, что на iPhone делают методы `DMStore`). */
object DMReducer {
    /** Убираем только личную переписку. Серверную историю и чаты общих комнат не трогаем. */
    fun forgetPeer(state: DMState, peer: String): DMState {
        val ids = state.threads.filter { it.peer == peer && it.roomId == null }.mapTo(mutableSetOf()) { it.id }
        // Первое сообщение могло опередить список. Не оставляем его в кеше без известного треда.
        val known = state.threads.mapTo(mutableSetOf()) { it.id }
        state.messages.filter { it.from == peer && it.threadId !in known }.mapTo(ids) { it.threadId }
        return forgetThreads(state, ids).let {
            it.copy(names = it.names - peer, contactRevision = state.contactRevision + 1)
        }
    }

    fun forgetThreads(state: DMState, ids: Set<String>): DMState {
        if (ids.isEmpty()) return state
        val names = state.threads.filter { it.id in ids }.mapNotNull { it.peer }.toSet()
        return state.copy(
            threads = state.threads.filterNot { it.id in ids },
            names = state.names - names,
            messages = state.messages.filterNot { it.threadId in ids },
            history = state.history - ids,
            serverUnread = state.serverUnread - ids,
            hiddenThreads = state.hiddenThreads + ids,
            contactRevision = state.contactRevision + 1,
        )
    }

    /** Список тредов с сервера: имена, треды, непрочитанные; последнее сообщение каждого — в ленту. Лента остальных — как была. */
    fun threadsLoaded(state: DMState, threads: List<DMWireThread>): DMState {
        val current = threads.mapTo(mutableSetOf()) { it.id }
        val disappeared = state.threads.filter { it.roomId == null && it.id !in current }.mapTo(mutableSetOf()) { it.id }
        val visible = forgetThreads(state, disappeared)
        val names = visible.names.toMutableMap()
        for (th in threads) {
            val peer = th.peer ?: continue
            names[peer.username] = peer.displayName.ifEmpty { peer.username }
        }
        var messages = visible.messages
        for (th in threads) th.last?.let { messages = DMWire.upsert(messages, it.toModel()) }
        return visible.copy(
            hiddenThreads = visible.hiddenThreads - current,
            threads = threads.map { DMThread(it.id, it.peer?.username, it.roomId, it.peerReadAt, it.myReadAt) },
            names = names,
            serverUnread = threads.associate { it.id to (it.unread ?: 0) },
            messages = messages,
        )
    }

    /** Лента одного треда (страница с сервера) вливается в общую по id. */
    fun pageLoaded(state: DMState, page: List<DMWireMessage>): DMState =
        state.copy(messages = page.fold(state.messages) { all, m -> DMWire.upsert(all, m.toModel()) })

    fun upsert(state: DMState, m: DMMessage): DMState = state.copy(messages = DMWire.upsert(state.messages, m))

    fun remove(state: DMState, id: String): DMState = state.copy(messages = state.messages.filter { it.id != id })

    /** Мы прочитали тред до `at`: свой курсор вперёд, число с сервера — в ноль. */
    fun markRead(state: DMState, thread: String, at: Long): DMState = state.copy(
        threads = state.threads.map { if (it.id == thread) it.copy(myReadAt = maxOf(at, it.myReadAt)) else it },
        serverUnread = state.serverUnread + (thread to 0),
    )

    /**
     * Живое событие. Новое чужое сообщение в треде, который сейчас не открыт, — плюс к непрочитанным; тред, которого нет в
     * списке, — просьба перечитать список (`reloadThreads`). Прочтение собеседником двигает его курсор вперёд, свои `dm.read`
     * (с другого устройства) не трогают.
     */
    fun applyLive(state: DMState, event: LiveEvent, openThread: String?): DMReduced {
        if (event is LiveEvent.Message && event.message.threadId in state.hiddenThreads) return DMReduced(state)
        return reduce(state, event, openThread)
    }

    private fun reduce(state: DMState, event: LiveEvent, openThread: String?): DMReduced = when (event) {
        is LiveEvent.Message -> {
            val m = event.message
            val known = state.threads.any { it.id == m.threadId }
            var next = upsert(state, m)
            if (event.type == "dm.message" && m.from != state.me && openThread != m.threadId) {
                next = next.copy(serverUnread = next.serverUnread + (m.threadId to (next.serverUnread[m.threadId] ?: 0) + 1))
            }
            DMReduced(next, reloadThreads = !known)
        }
        is LiveEvent.Read ->
            if (event.user == state.me) {
                DMReduced(state)
            } else {
                DMReduced(
                    state.copy(
                        threads = state.threads.map {
                            if (it.id == event.threadId) it.copy(peerReadAt = maxOf(it.peerReadAt, event.at)) else it
                        },
                    ),
                )
            }
        else -> DMReduced(state)
    }
}
