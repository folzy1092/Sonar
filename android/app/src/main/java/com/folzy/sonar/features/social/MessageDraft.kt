package com.folzy.sonar.features.social

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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

    var text by mutableStateOf("")
    var track by mutableStateOf<Track?>(null)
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
        sending = true
        return request
    }

    fun finish(request: Submission, sent: Boolean) {
        if (attempt != request) return
        sending = false
        if (!sent) return
        if (content(request.id) == request) {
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

@Composable
internal fun rememberMessageDraft(owner: String?, generation: Long, thread: String): MessageDraft =
    rememberSaveable(owner, generation, thread, saver = MessageDraft.saver(owner, generation, thread)) { MessageDraft() }
