package com.folzy.sonar.playback.wave

import com.folzy.sonar.core.share.LocalSettings

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class MixOptions(val discovery: String = "medium", val language: String = "any", val genre: String = "any") {
    val filtered: Boolean get() = language != "any" || genre != "any"
    fun resetFilters() = copy(language = "any", genre = "any")
}

class WaveOptionsStore(private val prefs: SharedPreferences) {
    private val lock = Any()
    private val flow = MutableStateFlow(read())
    private val revision = WavePickRevision().apply { observe(keyFor(flow.value)) }
    val choices = flow.asStateFlow()

    fun revision(): Long = synchronized(lock) { revision.value }

    private fun keyFor(c: MixOptions) = "${c.discovery}:${c.language}:${c.genre}"

    private fun publish(options: MixOptions = read()) {
        revision.observe(keyFor(options))
        flow.value = options
    }

    @Volatile
    var onChange: (() -> Unit)? = null

    internal fun reloadProfile() = synchronized(lock) { publish() }

    private fun read(): MixOptions {
        val values = prefs.all + LocalSettings.values.value
        return MixOptions(normalize(DISCOVERY, values[DISCOVERY] as? String), normalize(LANGUAGE, values[LANGUAGE] as? String),
            normalize(GENRE, values[GENRE] as? String))
    }

    /** Только действительно сохранённые значения: не отправляем умолчания при первом подключении. */
    fun snapshot(): Map<String, String> = synchronized(lock) {
        val values = prefs.all
        keys.mapNotNull { key -> (values[key] as? String)?.let { key to normalize(key, it) } }.toMap()
    }

    fun set(key: String, raw: String) {
        if (key !in keys) return
        val changed = synchronized(lock) {
            val value = normalize(key, raw)
            LocalSettings.drop(key)
            if (prefs.all[key] == value) { publish(); return@synchronized false }
            prefs.edit().putString(key, value).apply()
            publish()
            true
        }
        if (changed) onChange?.invoke()
    }

    fun resetFilters() {
        val changed = synchronized(lock) {
            if (!flow.value.filtered) return@synchronized false
            LocalSettings.drop(LANGUAGE, GENRE)
            prefs.edit().putString(LANGUAGE, "any").putString(GENRE, "any").apply()
            publish()
            true
        }
        if (changed) onChange?.invoke()
    }

    fun applySynced(key: String, raw: String?) {
        if (key !in keys) return
        synchronized(lock) {
            val editor = prefs.edit()
            if (raw == null) editor.remove(key) else editor.putString(key, normalize(key, raw))
            editor.apply()
            publish()
        }
    }

    fun clear() {
        synchronized(lock) {
            val editor = prefs.edit()
            for (key in keys) editor.remove(key)
            editor.apply()
            publish()
        }
    }

    companion object {
        const val DISCOVERY = "wave.discovery"
        const val LANGUAGE = "wave.track_language"
        const val GENRE = "wave.genre"
        const val NO_MATCH = "Мало совпадений. Попробуй другой язык или жанр"
        val keys = setOf(DISCOVERY, LANGUAGE, GENRE)

        fun normalize(key: String, raw: String?): String = when (key) {
            DISCOVERY -> if (raw == "low" || raw == "high") raw else "medium"
            LANGUAGE -> if (raw == "ru" || raw == "en") raw else "any"
            GENRE -> if (raw == "rap") raw else "any"
            else -> "any"
        }
    }
}
