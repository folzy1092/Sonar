package com.folzy.sonar.playback

import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.library.ArtistPrefs
import com.folzy.sonar.core.model.*
import com.folzy.sonar.core.providers.TrackMatch
import com.folzy.sonar.playback.wave.WaveFilter
import java.text.Normalizer
import kotlin.math.abs
import kotlinx.coroutines.*

/** При неполном личном списке автоподбор не может вернуть за границей его закрытые строки. */
internal fun QueueOrigins.hasRestrictedSource(library: QueueLibrary?): Boolean {
    if (library == null || !library.limited) return false
    val sources = playlists.values.mapTo(hashSetOf()) { it.playlistId }
    tail?.let { sources.add(it.playlistId) }
    return sources.any { id ->
        val selected = library.playlist(id)?.selection ?: return@any true
        val ids = selected.access.ids
        ids.isNotEmpty() && !selected.access.allowsIndex(ids.lastIndex)
    }
}

/** Обычная очередь. Дописываем только строки с собственным признаком, никогда не запускаем плеер. */
internal object SimilarAutoplay {
    const val KEY = "general.similar_autoplay"

    fun allowed(
        repeat: RepeatMode, offline: Boolean, personal: Boolean, wave: Boolean, special: Boolean, restricted: Boolean,
    ) = personal && !offline && !wave && !special && !restricted && repeat == RepeatMode.Off

    fun <T> trim(queue: QueueModel<T>, hold: Boolean): QueueModel<T> {
        val marks = queue.origins
        if (marks.similar.isEmpty() || queue.pos !in queue.order.indices) return queue
        return queue.withoutUpcoming(queue.order.drop(queue.pos + if (hold) 2 else 1).filterTo(hashSetOf()) {
            it in marks.similar && it in marks.automatic && it !in marks.manual && it !in marks.pinned
        })
    }

    fun dropArtists(queue: QueueModel<Track>, keys: Set<String>, hold: Boolean): QueueModel<Track> {
        val filter = WaveFilter(neverArtists = keys)
        val held = if (hold) queue.order.getOrNull(queue.pos + 1) else null
        val gone = QueueDrop.upcomingIndices(queue, filter::isNever)
            .filterTo(hashSetOf()) { it in queue.origins.similar && it != held }
        return queue.withoutUpcoming(gone)
    }

    fun <T> append(queue: QueueModel<T>, fresh: List<T>): QueueModel<T> {
        val after = queue.appended(fresh)
        val similar = queue.origins.similar + (queue.items.size until after.items.size)
        return after.copy(origins = after.origins.copy(similar = similar))
    }

    fun seeds(queue: QueueModel<Track>): List<Track> {
        val tail = queue.order.lastOrNull()?.let(queue.items::get) ?: return emptyList()
        val own = queue.order.filter { it !in queue.origins.automatic && queue.items[it].ref != tail.ref }
        return listOfNotNull(tail, own.randomOrNull()?.let(queue.items::get)).filter {
            ServiceRegistry.parse(it.ref)?.info?.caps?.similar == true
        }
    }

    private val spaces = Regex("""\s+""")
    private val separator = Regex("""\s+[-–—]\s+""")
    private fun normalized(s: String) = Normalizer.normalize(s, Normalizer.Form.NFC).lowercase().trim().replace(spaces, " ")
    private data class Credit(val name: Pair<String, String>, val ms: Int, val service: ServiceID, val artist: String?) {
        fun matches(other: Credit) = abs(ms - other.ms) <= TrackMatch.MAX_DURATION_DIFF_MS &&
            (artist != null || other.artist != null) &&
            (artist == null || other.artist == null || service != other.service || artist == other.artist)
    }

    /** Полное имя и версия трека, как в Autoplay.swift. Два неподтверждённых перезалива не объединяем. */
    private fun credits(track: Track): List<Credit> {
        val service = ServiceRegistry.parse(track.ref)?.takeIf { it.kind == RefKind.Track && it.info.implemented }?.info?.id
            ?: return emptyList()
        val artist = track.artists.firstOrNull() ?: return emptyList()
        val source = ServiceRegistry.parse(artist.ref)
        if (source?.kind != RefKind.Artist || source.info.id != service || track.durationMs <= 0 ||
            artist.ref.endsWith(":0") || artist.ref.endsWith(":")) return emptyList()
        val name = normalized(artist.name)
        val title = normalized(track.title)
        if (name.isBlank() || title.isBlank()) return emptyList()
        val credit = Credit(name to title, track.durationMs, service, artist.ref)
        if (service != ServiceID.Sc) return listOf(credit)
        val parts = title.split(separator)
        return if (parts.size == 2) listOf(credit, credit.copy(name = parts[0] to parts[1], artist = null)) else listOf(credit)
    }

    fun fresh(queue: List<Track>, lists: List<List<Track>>, blocked: (Track) -> Boolean): List<Track> {
        val seen = queue.mapTo(hashSetOf()) { it.ref }
        val known = mutableMapOf<Pair<String, String>, MutableList<Credit>>()
        fun add(row: Credit) { known.getOrPut(row.name) { mutableListOf() }.add(row) }
        queue.forEach { if (it.available) credits(it).forEach(::add) }
        val out = mutableListOf<Track>()
        for (i in 0 until (lists.maxOfOrNull { it.size } ?: 0)) for (list in lists) {
            val track = list.getOrNull(i) ?: continue
            if (!track.available || track.ref in seen || blocked(track)) continue
            val rows = credits(track)
            if (rows.any { known[it.name]?.any(it::matches) == true }) continue
            seen.add(track.ref)
            rows.forEach(::add)
            out.add(track)
            if (out.size == 10) return out
        }
        return out
    }
}

internal class SimilarQueueDriver(
    private val scope: CoroutineScope,
    private val fetch: suspend (String) -> List<Track> = { SonarApp.music.similar(it) },
    private val blocked: () -> (Track) -> Boolean = {
        val filter = WaveFilter(neverArtists = ArtistPrefs.split(SonarApp.artistPrefs.prefs.value).never)
        val skip: (Track) -> Boolean = {
            SonarApp.library.isDisliked(it.ref) || SonarApp.removedTracks.isMarked(it.ref) || filter.isNever(it)
        }
        skip
    },
) {
    private var running: Job? = null
    private var epoch: Long? = null
    private var failedAt: Int? = null
    private var retryAt = 0L

    fun cancel() {
        running?.cancel()
        running = null
        epoch = null
    }

    fun request(
        queue: QueueModel<Track>, revision: Long, now: Long, remainingMs: Long,
        valid: () -> Boolean, append: (List<Track>) -> Unit,
    ) {
        if (queue.order.size - queue.pos - 1 !in 0..2 || queue.current == null) return
        if (revision != epoch) {
            cancel()
            epoch = revision
            failedAt = null
            retryAt = 0L
        }
        if (running?.isActive == true || now < retryAt || !valid()) return
        // На той же строке после сетевой ошибки повторяем только в последнюю минуту последнего трека.
        if (failedAt == queue.pos && (queue.pos != queue.order.lastIndex || remainingMs !in 1L..60_000L)) return
        retryAt = now + 15_000
        running = scope.launch {
            val lists = mutableListOf<List<Track>>()
            for (seed in SimilarAutoplay.seeds(queue)) {
                if (!valid()) return@launch
                try {
                    lists.add(fetch(seed.ref))
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* Второй источник может ответить. */ }
            }
            if (!valid()) return@launch
            if (lists.isEmpty()) {
                failedAt = queue.pos
                return@launch
            }
            val skip = blocked()
            val fresh = withContext(Dispatchers.Default) { SimilarAutoplay.fresh(queue.items, lists, skip) }
            if (!valid()) return@launch
            val accepted = fresh.filterNot(blocked())
            if (accepted.isEmpty()) retryAt = Long.MAX_VALUE
            else append(accepted)
        }
    }
}
