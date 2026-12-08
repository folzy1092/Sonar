package com.folzy.sonar.features.search

import android.content.Context
import androidx.core.content.edit
import com.folzy.sonar.core.model.Service

// История запросов и выбранный сервис поиска в `SharedPreferences` — ключи те же, что на iPhone (`search.history`,
// `search.source`; в `@AppStorage` там то же самое).

class PrefsSearchStore(context: Context) : SearchStore {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    override var history: List<String>
        get() = SearchHistory.decode(prefs.getString(HISTORY_KEY, null))
        set(value) = prefs.edit { putString(HISTORY_KEY, SearchHistory.encode(value)) }

    override var source: Service?
        get() = prefs.getString(SOURCE_KEY, null)?.let { raw -> Service.entries.firstOrNull { it.raw == raw } }
        set(value) = prefs.edit { if (value == null) remove(SOURCE_KEY) else putString(SOURCE_KEY, value.raw) }

    private companion object {
        const val FILE = "sonar.search"
        const val HISTORY_KEY = "search.history"
        const val SOURCE_KEY = "search.source"
    }
}
