package com.folzy.sonar.core.dm

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

// Личные сообщения (docs/DM.md) — порт `ios/Sonar/Core/DM/DMCore.swift` и ПК `windows/src/lib/dm/dm-core.ts`: вложения,
// ссылки `sonar://` в тексте, правка, удаление, прочитанность, ленты. Без сети и сокета; **правила менять в обоих
// местах (iOS, Windows, Android) и в тестах** (`DMCoreTest`). Время везде — мс Unix, `Long`.

sealed interface DMAttachment {
    data class Track(val ref: String, val title: String, val artist: String, val coverUrl: String?) : DMAttachment

    data class Playlist(val id: String, val title: String, val count: Int, val coverUrl: String?) : DMAttachment

    data class Room(val roomId: String, val host: String, val title: String) : DMAttachment

    /** Куда ведёт: та же ссылка `sonar://`, что понимает разбор ссылок приложения. */
    val link: String
        get() = when (this) {
            is Track -> DMCore.link(SonarLink.Kind.TRACK, ref)
            is Playlist -> DMCore.link(SonarLink.Kind.PLAYLIST, id)
            is Room -> DMCore.link(SonarLink.Kind.ROOM, roomId)
        }
}

data class DMMessage(
    val id: String,
    val threadId: String,
    val from: String,
    val text: String,
    val attachments: List<DMAttachment> = emptyList(),
    val replyTo: String? = null,
    val sentAt: Long,
    val editedAt: Long? = null,
    val deleted: Boolean = false,
)

data class DMThread(
    val id: String,
    /** Собеседник; `null` — чат комнаты. */
    val peer: String?,
    val roomId: String?,
    /** До какого сообщения (`sentAt`) собеседник прочитал наши. */
    val peerReadAt: Long,
    /** До какого мы прочитали его. */
    val myReadAt: Long,
)

data class SonarLink(val kind: Kind, val value: String) {
    enum class Kind(val raw: String) {
        TRACK("track"),
        ALBUM("album"),
        PLAYLIST("playlist"),
        ROOM("room"),
        USER("user");

        companion object {
            fun of(raw: String): Kind? = entries.firstOrNull { it.raw == raw }
        }
    }
}

enum class DraftError { EMPTY, TOO_LONG, TOO_MANY }

/** Итог проверки черновика: очищенный текст или причина отказа (`Result<String, DraftError>` на iPhone). */
sealed interface DraftCheck {
    data class Ok(val text: String) : DraftCheck

    data class Failed(val error: DraftError) : DraftCheck
}

object DMCore {
    const val MAX_TEXT = 2000
    const val MAX_ATTACHMENTS = 4

    /** Сколько сервер хранит сообщения (решение владельца 2026-11-25). */
    const val RETENTION_MS = 30L * 24 * 3_600_000

    /** Своё можно править 48 часов. */
    const val EDIT_WINDOW_MS = 48L * 3_600_000

    /** Разрыв между сообщениями одного автора, при котором они остаются одной группой. */
    const val RUN_GAP_MS = 5L * 60_000

    private const val REPLY_PREVIEW_MAX = 80
    private const val TRAILING_PUNCTUATION = ".,;:!?)]"

    /** Как `encodeURI` на ПК: буквы, цифры и `;,/?:@&=+$-_.!~*'()#` остаются как есть. */
    private const val URI_KEPT = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789;,/?:@&=+$-_.!~*'()#"

    private val linkPattern = Regex("""(?iU)sonar://(track|album|playlist|room|user)/([^\s<>"'`]+)""")

    /** Убрать сообщения старше срока хранения — так же их стирает сервер. */
    fun dropExpired(messages: List<DMMessage>, now: Long): List<DMMessage> =
        messages.filter { now - it.sentAt <= RETENTION_MS }

    fun link(kind: SonarLink.Kind, value: String): String = "sonar://${kind.raw}/${encodeUri(value)}"

    /** Все ссылки `sonar://…` по порядку, без повторов; хвостовая пунктуация отрезается. */
    fun parseLinks(text: String): List<SonarLink> {
        val out = mutableListOf<SonarLink>()
        val seen = mutableSetOf<String>()
        for (match in linkPattern.findAll(text)) {
            val kind = SonarLink.Kind.of(match.groupValues[1].lowercase()) ?: continue
            val raw = match.groupValues[2].trimEnd { it in TRAILING_PUNCTUATION }
            if (raw.isEmpty()) continue
            val value = decodeUri(raw)?.takeIf { it.isNotEmpty() } ?: continue
            if (seen.add("${kind.raw}/$value")) out += SonarLink(kind, value)
        }
        return out
    }

    /** Проверить черновик: текст обрезается по краям, пустое без вложений не уходит, длина — в символах (кодовых точках). */
    fun checkDraft(text: String, attachments: List<DMAttachment>): DraftCheck {
        val clean = text.trim(::isTrimmable)
        if (clean.isEmpty() && attachments.isEmpty()) return DraftCheck.Failed(DraftError.EMPTY)
        if (clean.codePointCount(0, clean.length) > MAX_TEXT) return DraftCheck.Failed(DraftError.TOO_LONG)
        if (attachments.size > MAX_ATTACHMENTS) return DraftCheck.Failed(DraftError.TOO_MANY)
        return DraftCheck.Ok(clean)
    }

    fun canEdit(msg: DMMessage, me: String, now: Long): Boolean =
        msg.from == me && !msg.deleted && now - msg.sentAt <= EDIT_WINDOW_MS

    fun canDelete(msg: DMMessage, me: String): Boolean = msg.from == me && !msg.deleted

    /** Сообщение после правки; `null` — править нельзя, текст не годится или не изменился. */
    fun edit(msg: DMMessage, me: String, text: String, now: Long): DMMessage? {
        if (!canEdit(msg, me, now)) return null
        val clean = (checkDraft(text, msg.attachments) as? DraftCheck.Ok)?.text ?: return null
        if (clean == msg.text) return null
        return msg.copy(text = clean, editedAt = now)
    }

    /** Сообщение после удаления: текст и вложения стёрты; `null` — чужое или уже удалённое. */
    fun delete(msg: DMMessage, me: String): DMMessage? {
        if (!canDelete(msg, me)) return null
        return msg.copy(text = "", attachments = emptyList(), deleted = true)
    }

    fun unreadCount(thread: DMThread, messages: List<DMMessage>, me: String): Int =
        messages.count { it.threadId == thread.id && it.from != me && !it.deleted && it.sentAt > thread.myReadAt }

    /** Непрочитанные треда: большее из подсчёта по ленте и числа с сервера (ленты остальных тредов мы не тянем). */
    fun unread(thread: DMThread, messages: List<DMMessage>, me: String, serverUnread: Map<String, Int>): Int =
        maxOf(unreadCount(thread, messages, me), serverUnread[thread.id] ?: 0)

    fun seenByPeer(thread: DMThread, msg: DMMessage, me: String): Boolean = msg.from == me && msg.sentAt <= thread.peerReadAt

    /** Цитата ответа: первая строка до `max` символов; без текста — вложение; удалённое — `null`. */
    fun replyPreview(msg: DMMessage?, max: Int = REPLY_PREVIEW_MAX): String? {
        if (msg == null || msg.deleted) return null
        val line = msg.text.substringBefore('\n').trim { it.isWhitespace() && it != '\n' && it != '\r' }
        if (line.isNotEmpty()) {
            if (line.codePointCount(0, line.length) <= max) return line
            return line.substring(0, line.offsetByCodePoints(0, max - 1)) + "…"
        }
        return when (val first = msg.attachments.firstOrNull()) {
            is DMAttachment.Track -> "${first.artist} — ${first.title}"
            is DMAttachment.Playlist -> first.title
            is DMAttachment.Room -> first.title
            null -> null
        }
    }

    /** Лента треда по времени; повтор id — берём последний (сервер может прислать заново после обрыва). */
    fun timeline(messages: List<DMMessage>, thread: String): List<DMMessage> {
        val byId = LinkedHashMap<String, DMMessage>()
        for (m in messages) if (m.threadId == thread) byId[m.id] = m
        return byId.values.sortedWith(compareBy<DMMessage>({ it.sentAt }, { it.id }))
    }

    /** Группы «один автор подряд» с разрывом не больше `gap`. */
    fun groupRuns(messages: List<DMMessage>, gap: Long = RUN_GAP_MS): List<List<DMMessage>> {
        val runs = mutableListOf<MutableList<DMMessage>>()
        for (m in messages) {
            val prev = runs.lastOrNull()?.last()
            if (prev != null && prev.from == m.from && m.sentAt - prev.sentAt <= gap) {
                runs.last() += m
            } else {
                runs += mutableListOf(m)
            }
        }
        return runs
    }

    /** Ник как его вводят: без пробелов по краям и без «@», строчными (`FriendsCore.cleanNick` на iPhone). */
    fun cleanNick(raw: String): String = raw.trim(::isTrimmable).removePrefix("@").lowercase()

    private fun isTrimmable(c: Char): Boolean = c.isWhitespace() || c == '\u0085'

    internal fun encodeUri(value: String): String {
        val out = StringBuilder()
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val c = (byte.toInt() and 0xFF).toChar()
            if (byte >= 0 && c in URI_KEPT) out.append(c) else out.append('%').append("%02X".format(byte.toInt() and 0xFF))
        }
        return out.toString()
    }

    /** `%XX` → байты → UTF-8; битая последовательность — `null` (как `removingPercentEncoding` на iPhone). */
    internal fun decodeUri(raw: String): String? {
        val bytes = ByteArrayOutputStream()
        var i = 0
        while (i < raw.length) {
            if (raw[i] == '%') {
                val hex = raw.drop(i + 1).take(2)
                if (hex.length < 2 || !hex.all { it.digitToIntOrNull(16) != null }) return null
                bytes.write(hex.toInt(16))
                i += 3
            } else {
                val point = raw.codePointAt(i)
                bytes.write(String(Character.toChars(point)).toByteArray(Charsets.UTF_8))
                i += Character.charCount(point)
            }
        }
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }
}
