package com.folzy.sonar.core.rooms

import com.folzy.sonar.core.model.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class RoomSelectionOwner(
    val username: String,
    val generation: Long,
    val privacy: Long,
    val listening: Long,
    val server: String,
)

internal class RoomSelection(
    private val access: () -> RoomSelectionOwner?,
    private val removed: () -> Set<String>,
    private val cached: () -> List<Track>,
    private val save: (RoomSelectionOwner, String, List<Track>) -> Boolean,
) {
    class Preview(val tracks: List<Track>, val changed: Boolean)
    private val shown = MutableStateFlow<Preview?>(null)
    val preview = shown.asStateFlow()
    private var roomId: String? = null
    private var owner: RoomSelectionOwner? = null

    fun clear() {
        owner = null
        roomId = null
        shown.value = null
    }

    fun enter(id: String) {
        clear()
        owner = access() ?: return
        roomId = id
    }

    fun allowed(): Boolean = owner != null && owner == access()

    private fun eligible(track: Track, blocked: Set<String>) =
        track.title.isNotBlank() && RoomSeedPreview.shareable(track, blocked)

    /** Не переносим историю, адреса, имена участников или время добавления. */
    private fun song(track: Track) = Track(track.ref, track.title, track.artist,
        durationMs = track.durationMs, explicit = track.explicit)

    fun finish(before: Room?, final: Room, cards: Map<String, Track>, requested: Boolean) {
        val me = owner?.username ?: return clear()
        if (!allowed() || before == null || before.closed || before.id != roomId || final.id != before.id ||
            final.rev <= before.rev || !before.isMember(me)) return clear()
        val leftVoluntarily = requested && !final.isMember(me)
        val closedTogether = final.closed && final.isMember(me)
        if (!leftVoluntarily && !closedTogether) return clear()
        val prior = before.queue.mapNotNull { item -> item.entryId?.let { it to item.ref } }.toMap()
        val blocked = removed()
        val kept = linkedMapOf<String, Track>()
        for (item in final.queue) {
            val id = item.entryId?.takeIf { it.isNotBlank() } ?: continue
            if (prior[id] != item.ref || item.ref in kept) continue
            val card = cards[item.ref] ?: continue
            if (card.ref == item.ref && eligible(card, blocked)) kept[item.ref] = song(card)
        }
        if (kept.isEmpty() || !allowed()) return clear()
        roomId = null
        shown.value = Preview(kept.values.toList(), false)
    }

    enum class Outcome { Saved, Changed, Expired, Failed }

    fun store(expected: Preview, name: String): Outcome {
        if (shown.value !== expected) return Outcome.Expired
        val stamp = owner
        if (stamp == null || !allowed()) {
            clear()
            return Outcome.Expired
        }
        val known = cached().associateBy { it.ref }
        val blocked = removed()
        val tracks = expected.tracks.mapNotNull { row ->
            (known[row.ref] ?: row).takeIf { eligible(it, blocked) }?.let(::song)
        }
        if (shown.value !== expected) return Outcome.Expired
        if (tracks.isEmpty() || !allowed()) {
            clear()
            return Outcome.Expired
        }
        if (tracks != expected.tracks) {
            shown.value = Preview(tracks, true)
            return Outcome.Changed
        }
        if (!save(stamp, name, tracks)) return Outcome.Failed
        clear()
        return Outcome.Saved
    }
}
