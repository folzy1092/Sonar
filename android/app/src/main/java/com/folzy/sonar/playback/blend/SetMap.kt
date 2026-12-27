package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendBars
import com.folzy.sonar.core.blend.BlendCurves
import com.folzy.sonar.core.blend.BlendDone
import com.folzy.sonar.core.blend.TransitionPlan
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.PlaylistOrigin
import com.folzy.sonar.playback.PrivateListening
import com.folzy.sonar.playback.QueueOrigins
import com.folzy.sonar.playback.eqLocalId
import com.folzy.sonar.playback.privateListening
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Номера в исходном плейлисте и в собранном сете могут различаться даже при одинаковом ref. */
data class SetOccurrence(
    val session: String, val visibility: Long, val position: Int, val slot: Int, val playlist: String?, val itemId: String?,
)

internal fun setQueueOrigins(
    source: SetList?, slots: List<Int>, replaced: Int?, mark: Long? = privateListening.mark(), personal: Boolean = true,
): QueueOrigins {
    val session = UUID.randomUUID().toString()
    val playlist = source?.id?.takeIf { source.kind == "playlist" && personal }
    val rows = slots.mapIndexedNotNull { position, slot ->
        val item = source?.itemIds?.getOrNull(slot)?.takeUnless { slot == replaced }
        if (mark == null) null else position to SetOccurrence(session, mark, position, slot, playlist, item)
    }.toMap()
    val origins = if (playlist == null) emptyMap() else slots.mapIndexedNotNull { position, slot ->
        val item = requireNotNull(source).itemIds.getOrNull(slot)?.takeUnless { slot == replaced }
        item?.let { position to PlaylistOrigin(playlist, it, 0, "$session:$position") }
    }.toMap()
    return QueueOrigins(playlists = origins, setRows = rows)
}

@Serializable
internal data class PairSide(
    val position: Int, val slot: Int, val itemId: String?, val ref: String, val title: String, val artist: String,
    val durationMs: Int, val available: Boolean, val explicit: Boolean, val analysis: BlendAnalysis,
) {
    fun valid() = position >= 0 && slot >= 0 && durationMs >= 0 && analysis.validFor(ref) &&
        analysis.durationMs > 0 && analysis.bpm in 60.0..200.0 &&
        analysis.beatMs in 300.0..1000.0 && ref.matches(Regex("[a-z]+:[a-zA-Z0-9_-]{1,256}"))

    fun track() = Track(ref, title, artist, durationMs = durationMs, available = available, explicit = explicit)
}

@Serializable
internal data class SetPair(
    val id: String, val playlist: String?, val from: PairSide, val to: PairSide, val plan: TransitionPlan, val curves: BlendCurves, val created: Long,
) {
    fun valid() = UUID.fromString(id).toString() == id && created > 0 && from.valid() && to.valid() &&
        from.position != to.position && plan.bars in 1..128 && plan.inAtBar in 0..128 &&
        plan.outMs >= 0 && plan.endAMs >= plan.outMs && plan.inMs >= 0 && plan.tempoA > 0 && plan.tempoB > 0 &&
        curves.endBar in 0.0..128.0 && curves.promoteBar in 0.0..curves.endBar &&
        plan.inAtBar <= curves.endBar && plan.beatRatio in 0.5..2.0 && plan.gainDb in -9.0..9.0
}

private fun SetOccurrence.side(track: Track, analysis: BlendAnalysis) = PairSide(
    position, slot, itemId, track.ref, track.title, track.artist, track.durationMs, track.available, track.explicit,
    // Рендеру нужны исходная сетка и длительность. Не сохраняем карту всех тактов целого файла.
    analysis.copy(bars = BlendBars(emptyList(), emptyList(), emptyList(), emptyList(),
        kicks = analysis.bars.kicks?.let { emptyList() },
        highAttack = analysis.bars.highAttack?.let { emptyList() }), phrases = emptyList(), sections = null),
)

internal class SetMap(private val privacy: PrivateListening) {
    private var run: SetOccurrence? = null
    private val rows = MutableStateFlow<List<SetPair>>(emptyList())
    val pairs = rows.asStateFlow()
    private val finishedSession = MutableStateFlow<String?>(null)
    val finished = finishedSession.asStateFlow()
    fun visible() = privacy.publicSince(run?.visibility)
    fun dismiss() { finishedSession.value = null }

    fun ended(last: SetOccurrence?) {
        if (last != null && visible() && last.session == run?.session && rows.value.isNotEmpty()) {
            finishedSession.value = last.session
        }
    }

    fun begin(occurrence: SetOccurrence) {
        dismiss()
        run = occurrence
        rows.value = emptyList()
    }

    /** Зовём только при передаче основного выхода подтверждённой B в Blend. */
    fun accept(
        slots: Map<Int, SetOccurrence>, tracks: List<Track>, first: Int, second: Int, done: BlendDone,
        plan: TransitionPlan, a: BlendAnalysis, b: BlendAnalysis, curves: BlendCurves,
    ) {
        val left = slots[first] ?: return
        val right = slots[second] ?: return
        if (!visible() || left.session != run?.session || left.session != right.session || left.position == right.position ||
            done.kind != plan.kind || done.from != a.ref || done.to != b.ref) return
        val source = tracks.getOrNull(first)?.takeIf { it.ref == a.ref } ?: return
        val target = tracks.getOrNull(second)?.takeIf { it.ref == b.ref } ?: return
        val pair = SetPair(UUID.randomUUID().toString(), left.playlist, left.side(source, a), right.side(target, b),
            plan, curves, System.currentTimeMillis())
        if (!pair.valid()) return
        // Повтор всего сета не раздувает карту. Разные вхождения одного ref остаются отдельными.
        rows.value = rows.value.filterNot {
            it.from.position == left.position && it.to.position == right.position
        } + pair
    }
}

internal val playedSet = SetMap(privateListening)

internal class SetPairFiles(base: File, server: String?, user: String?) {
    private val owner = eqLocalId(server.orEmpty() + "\u0000" + (user?.let { "u:$it" } ?: "guest"))
    private val dir = File(base, "set-pairs-v1/$owner")

    fun list(): List<SetPair> = synchronized(lock) {
        dir.listFiles().orEmpty().filter { it.extension == "pair" }.mapNotNull { file ->
            runCatching {
                require(file.length() in 1..MAX_BYTES)
                Json.decodeFromString(SetPair.serializer(), file.readText()).takeIf { it.valid() && file.name == it.id + ".pair" }
            }.getOrNull()
        }.sortedByDescending { it.created }
    }

    fun toggle(pair: SetPair, save: Boolean, current: () -> Boolean) = synchronized(lock) {
        require(pair.valid() && current())
        val target = File(dir, pair.id + ".pair")
        if (save) {
            require(dir.isDirectory || dir.mkdirs())
            val body = Json.encodeToString(SetPair.serializer(), pair)
            require(body.toByteArray().size <= MAX_BYTES)
            val tmp = File.createTempFile("pair", ".tmp", dir)
            try {
                tmp.writeText(body)
                require(current())
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } finally {
                tmp.delete()
            }
        } else {
            require(current() && target.delete())
        }
    }

    private companion object {
        const val MAX_BYTES = 128L * 1024
        val lock = Any()
    }
}
