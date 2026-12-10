package com.folzy.sonar.features.social

import com.folzy.sonar.core.dm.DMAttachment
import com.folzy.sonar.core.dm.DMCore
import com.folzy.sonar.core.dm.DMMessage
import com.folzy.sonar.core.dm.DMThread
import com.folzy.sonar.core.dm.DraftCheck
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Чистые решения экранов сообщений и групповых чатов — то, что на iPhone зашито прямо во `View`
 * (`ios/Sonar/Features/Social/MessagesScreens.swift`, `Community/GroupChatScreen.swift`). Без Compose, плеера и сети.
 */
object SocialLogic {
    /** Подпись под полем ввода и в конце списка: сервер читает и хранит текст (DM.md, решение владельца 2026-11-25). */
    const val PLAINTEXT_NOTE = "Сообщения не защищены сквозным шифрованием: сервер видит текст и хранит его 30 дней."

    /** Сколько строк занимает поле ввода, пока набирают (потом — прокрутка внутри). */
    const val DRAFT_MAX_LINES = 5

    /** Последнее сообщение в строке списка: удалено, только трек или текст. */
    fun lastLine(last: DMMessage?): String = when {
        last == null -> ""
        last.deleted -> t("Сообщение удалено")
        last.text.isEmpty() -> t("Трек")
        else -> last.text
    }

    /** Как назвать тред: имя собеседника, иначе его ник, иначе «Чат комнаты». */
    fun threadName(thread: DMThread, names: Map<String, String>): String =
        thread.peer?.let { names[it] ?: it } ?: t("Чат комнаты")

    /** Что прикрепить к сообщению: играющий трек — только когда человек нажал скрепку. */
    fun attachments(attachCurrent: Boolean, current: Track?): List<DMAttachment> =
        if (attachCurrent && current != null) listOf(attachmentOf(current)) else emptyList()

    fun attachmentOf(track: Track): DMAttachment.Track = DMAttachment.Track(track.ref, track.title, track.artist, track.coverUrl)

    /** Трек из вложения — для плеера и меню трека (длительность неизвестна, как на iPhone). */
    fun trackOf(attachment: DMAttachment.Track): Track =
        Track(ref = attachment.ref, title = attachment.title, artist = attachment.artist, coverUrl = attachment.coverUrl)

    /** Текст к отправке; `null` — черновик не годится (пустой, длинный), поле остаётся как есть. */
    fun textToSend(draft: String, attachments: List<DMAttachment>): String? = (DMCore.checkDraft(draft, attachments) as? DraftCheck.Ok)?.text

    /** Своё сообщение справа и цветом акцента, чужое слева. */
    fun isMine(message: DMMessage, me: String): Boolean = message.from == me

    /**
     * Цитата ответа над пузырём: текст или вложение исходного сообщения; исходного нет в ленте — `null` (цитату не рисуем),
     * удалили — «Сообщение удалено».
     */
    fun quoteOf(message: DMMessage, feed: List<DMMessage>): String? {
        val id = message.replyTo ?: return null
        val original = feed.firstOrNull { it.id == id } ?: return null
        return DMCore.replyPreview(original) ?: if (original.deleted) t("Сообщение удалено") else null
    }

    /** Удалить можно своё неудалённое сообщение (iPhone: единственный пункт меню пузыря). */
    fun canDelete(message: DMMessage, me: String): Boolean = DMCore.canDelete(message, me)

    /** «Ты в муте в чатах до …»: дата словами на языке интерфейса. */
    fun muteDate(untilMs: Long, locale: Locale, zone: ZoneId = ZoneId.systemDefault()): String =
        DateTimeFormatter.ofPattern("d MMMM yyyy, HH:mm", locale).withZone(zone).format(Instant.ofEpochMilli(untilMs))
}
