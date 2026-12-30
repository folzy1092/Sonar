package com.folzy.sonar.features.search

import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.ServiceLink
import com.folzy.sonar.core.providers.CatalogLink
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Отсутствующее значение не приравниваем ни к 0 BPM, ни к до мажору. */
data class SearchFacts(
    val downloaded: Boolean = false,
    val year: Int? = null,
    val bpm: Double? = null,
    val key: Int? = null,
    val analyzed: Boolean = bpm != null || key != null,
)

@Serializable
data class SearchFilters(
    val downloaded: Boolean = false,
    val localService: String? = null,
    val year: Int? = null,
    val secondsFrom: Int? = null,
    val secondsTo: Int? = null,
    val bpmFrom: Int? = null,
    val bpmTo: Int? = null,
    val key: Int? = null,
    val unanalyzed: Boolean = false,
) {
    val active: Boolean get() = this != SearchFilters()
    val needsAnalysis: Boolean get() = unanalyzed || bpmFrom != null || bpmTo != null || key != null
    val valid: Boolean get() =
        (year == null || year in 1000..9999) && (key == null || key in 0..23) &&
            (localService == null || ServiceRegistry.all.any { it.implemented && it.id.raw == localService }) &&
            (!unanalyzed || bpmFrom == null && bpmTo == null && key == null) &&
            bounds(secondsFrom, secondsTo, 999999) && bounds(bpmFrom, bpmTo, 999)

    private fun bounds(from: Int?, to: Int?, max: Int) = (from ?: 0) in 0..max && (to ?: max) in (from ?: 0)..max

    fun accepts(track: Track, facts: SearchFacts): Boolean {
        if (!valid || downloaded && !facts.downloaded) return false
        if (localService != null && ServiceRegistry.serviceOf(track.ref)?.raw != localService) return false
        if (year != null && year != (track.releaseYear ?: facts.year)) return false
        if (secondsFrom != null || secondsTo != null) {
            val ms = track.durationMs
            if (ms <= 0 || secondsFrom != null && ms < secondsFrom * 1000 || secondsTo != null && ms > secondsTo * 1000) return false
        }
        if (unanalyzed) return !facts.analyzed
        if (key != null && key != facts.key) return false
        if (bpmFrom != null || bpmTo != null) {
            val bpm = facts.bpm?.takeIf { it.isFinite() && it > 0 } ?: return false
            if (bpmFrom != null && bpm < bpmFrom || bpmTo != null && bpm > bpmTo) return false
        }
        return true
    }
}

/** Сохранённая выдача хранит параметры, без треков, адресов и данных входа. */
@Serializable
data class SavedSearch(
    val query: String, val service: Service, val kind: SearchKind,
    val offline: Boolean, val filters: SearchFilters,
) {
    val valid get() = query.isNotBlank() && query.length <= 512 && !query.contains('\n') && !query.contains('\r') &&
        !ServiceLink.looksLikeLink(query) && !CatalogLink.onCatalogHost(query) && !LINK.containsMatchIn(query) && filters.valid &&
        (offline || filters.localService == null) && (!offline || kind == SearchKind.Tracks)

    fun available(state: SearchState): Boolean = valid && offline == state.offline &&
        (offline || service in state.available || state.available.isEmpty() && service == Service.Soundcloud)

    companion object {
        private val LINK = Regex("""(?i)(?:[a-z][a-z0-9+.-]*://|www\.)""")
        private val json = Json { ignoreUnknownKeys = true }
        fun encode(list: List<SavedSearch>) = json.encodeToString(list.filter { it.valid }.distinct())
        fun decode(text: String?): List<SavedSearch> = try {
            if (text.isNullOrBlank()) emptyList() else json.decodeFromString<List<SavedSearch>>(text).filter { it.valid }.distinct()
        } catch (_: IllegalArgumentException) {
            emptyList()
        }
    }
}

internal fun SearchState.viewKey() = SavedSearch(query, service, kind, offline, filters)

internal data class SearchPosition(val index: Int = 0, val offset: Int = 0, val selected: Int? = null)

internal enum class SearchShortcut { Menu, Next }

internal fun searchShortcut(code: Int, shift: Boolean, ctrl: Boolean): SearchShortcut? = when {
    code == android.view.KeyEvent.KEYCODE_MENU || shift && code == android.view.KeyEvent.KEYCODE_F10 -> SearchShortcut.Menu
    ctrl && (code == android.view.KeyEvent.KEYCODE_ENTER || code == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER) -> SearchShortcut.Next
    else -> null
}
