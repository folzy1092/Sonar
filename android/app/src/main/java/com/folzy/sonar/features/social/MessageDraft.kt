package com.folzy.sonar.features.social

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.folzy.sonar.core.dm.DMAttachment
import com.folzy.sonar.core.dm.DMWire
import com.folzy.sonar.core.model.Track

/** Сохраняем выбранный трек даже при автопереходе. Повтор прежнего тела сохраняет id до подтверждения. */
internal class MessageDraft {
    data class Submission(val id: String, val text: String, val attachments: List<DMAttachment>)

    private var revision = 0L
    private var submitted = 0L
    private var body by mutableStateOf("")
    private var attachment by mutableStateOf<Track?>(null)
    var text: String
        get() = body
        set(value) { if (value != body) { body = value; revision++ } }
    var track: Track?
        get() = attachment
        set(value) { if (value != attachment) { attachment = value; revision++ } }
    var sending by mutableStateOf(false)
        private set
    private var attempt: Submission? = null

    private fun content(id: String): Submission? {
        val attachments = SocialLogic.attachments(track != null, track)
        return Submission(id, SocialLogic.textToSend(text, attachments) ?: return null, attachments)
    }

    fun begin(): Submission? {
        if (sending) return null
        val current = content(attempt?.id.orEmpty()) ?: return null
        val request = if (current == attempt) current else current.copy(id = DMWire.clientId())
        attempt = request
        submitted = revision
        sending = true
        return request
    }

    fun finish(request: Submission, sent: Boolean) {
        if (attempt != request) return
        sending = false
        if (!sent) return
        if (submitted == revision && content(request.id) == request) {
            text = ""
            track = null
        }
        attempt = null
    }

    companion object {
        fun saver(owner: String?, generation: Long, thread: String) = listSaver<MessageDraft, Any>(
            save = { draft ->
                val track = draft.track
                val id = draft.attempt?.takeIf { it == draft.content(it.id) }?.id
                listOf(owner.orEmpty(), generation, thread, draft.text, track?.ref.orEmpty(),
                    track?.title.orEmpty(), track?.artist.orEmpty(), track?.coverUrl.orEmpty(), id.orEmpty())
            },
            restore = { values ->
                if (values[0] != owner.orEmpty() || values[1] != generation || values[2] != thread) null
                else MessageDraft().apply {
                    text = values[3] as String
                    if (values[4] != "") track = Track(ref = values[4] as String, title = values[5] as String,
                        artist = values[6] as String, coverUrl = (values[7] as String).ifEmpty { null })
                    if (values[8] != "") attempt = content(values[8] as String)
                }
            },
        )
    }
}

/** В пределах одной сессии возврат с другого экрана получает тот же объект,
 * включая начатую отправку. Восстановленный снимок не затирает более свежий текст. */
internal class ConversationDrafts {
    private var session: Pair<String?, Long>? = null
    private val entries = mutableMapOf<String, MessageDraft>()

    fun forget(thread: String) { entries.remove(thread) }

    fun open(owner: String?, generation: Long, thread: String, restored: MessageDraft = MessageDraft()): MessageDraft {
        val current = owner to generation
        if (session != current) {
            entries.clear()
            session = current
        }
        return entries.getOrPut(thread) { restored }
    }
}

private val activeDrafts = ConversationDrafts()

internal fun forgetMessageDraft(thread: String) = activeDrafts.forget(thread)

@Composable
internal fun rememberMessageDraft(owner: String?, generation: Long, thread: String): MessageDraft {
    val draft = rememberSaveable(owner, generation, thread, saver = MessageDraft.saver(owner, generation, thread)) {
        activeDrafts.open(owner, generation, thread)
    }
    return remember(owner, generation, thread, draft) { activeDrafts.open(owner, generation, thread, draft) }
}
