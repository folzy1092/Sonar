package com.folzy.sonar.playback.wave

import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.text.TitleSplit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Фильтр каталога действует в памяти до смены профиля. Ревизия различает даже A → B → A. */
data class WaveSourceChoice(val service: ServiceID? = null, val revision: Long = 0) {
    fun accepts(ref: String) = service == null || ServiceRegistry.serviceOf(ref) == service
}

internal object WaveSources {
    const val EMPTY = "Мало совпадений. Попробуй другой сервис или сбрось фильтры"
    const val PLATFORM_KEY = "general.platform"
    private val home = MutableStateFlow<ServiceID?>(null)
    val platform = home.asStateFlow()

    fun decodePlatform(raw: String?) = when (raw) {
        "soundcloud" -> ServiceID.Sc
        "yandex" -> ServiceID.Ym
        else -> null
    }

    /** Настройка Главной задаёт начальный каталог. Временный фильтр Mix не меняет её. */
    @Synchronized
    fun configure(raw: String?) {
        home.value = decodePlatform(raw)
        select(home.value)
    }

    private val choice = MutableStateFlow(WaveSourceChoice())
    val state = choice.asStateFlow()

    @Synchronized
    fun select(service: ServiceID?, ownerChanged: Boolean = false) {
        val previous = choice.value
        val selected = if (ownerChanged) home.value else service
        if (ownerChanged || previous.service != selected) choice.value = WaveSourceChoice(selected, previous.revision + 1)
    }
}

enum class WaveReason(val text: String) {
    Similar("Похож на то, что ты слушаешь"),
    Popular("Популярное у знакомого исполнителя"),
    Favourite("Из Любимых — давно не играл"),
    Selected("По выбранным артистам"),
    Release("Свежий релиз"),
}

internal class WaveFeedback {
    private val less = linkedMapOf<String, String>()
    private val reasons = linkedMapOf<String, WaveReason>()
    val excluded: Set<String> get() = less.keys.toSet()
    val last: String? get() = less.values.lastOrNull()
    val explanation get() = reasons.toMap()

    fun reduce(track: Track): Boolean {
        val key = TitleSplit.fold(track.mainArtistName)
        if (key.isBlank() || track.ref !in reasons || key in less) return false
        less[key] = track.mainArtistName
        return true
    }

    fun undo(name: String) = last?.let(TitleSplit::fold) == TitleSplit.fold(name) && less.remove(TitleSplit.fold(name)) != null

    fun accountFor(tracks: List<Track>, origin: WaveOrigin, fresh: Set<String>, forgotten: Set<String>, selected: Set<String>) {
        for (track in tracks) {
            val ref = track.ref
            val reason = when {
                ref in fresh -> WaveReason.Release
                ref in forgotten -> WaveReason.Favourite
                ref in selected -> WaveReason.Selected
                ref in origin.votes -> WaveReason.Similar
                ref in origin.seedOf -> WaveReason.Popular
                else -> continue
            }
            reasons[ref] = reason
            if (reasons.size > MAX_EXPLANATIONS) reasons.remove(reasons.keys.first())
        }
    }

    fun discard(tracks: List<Track>) { for (track in tracks) reasons.remove(track.ref) }

    private companion object { const val MAX_EXPLANATIONS = 128 }
}
