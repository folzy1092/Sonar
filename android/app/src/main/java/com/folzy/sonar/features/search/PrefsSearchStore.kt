package com.folzy.sonar.features.search

import android.content.Context
import androidx.core.content.edit
import com.folzy.sonar.core.model.Service

// История запросов и выбранный сервис поиска в `SharedPreferences` — ключи те же, что на iPhone (`search.history`,
// `search.source`; в `@AppStorage` там то же самое).

// История прежних версий была общей. Без доказанного владельца её не подмешиваем ни в один профиль.
class PrefsSearchStore(context: Context, private val owner: String) : SearchStore {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    override var history: List<String>
        get() = SearchHistory.decode(prefs.getString("$owner.$HISTORY_KEY", null))
        set(value) = prefs.edit { putString("$owner.$HISTORY_KEY", SearchHistory.encode(value)) }

    override var saved: List<SavedSearch>
        get() = SavedSearch.decode(prefs.getString("$owner.search.saved", null))
        set(value) = prefs.edit { putString("$owner.search.saved", SavedSearch.encode(value)) }

    override var source: Service?
        get() = prefs.getString("$owner.$SOURCE_KEY", null)?.let { raw -> Service.entries.firstOrNull { it.raw == raw } }
        set(value) = prefs.edit { if (value == null) remove("$owner.$SOURCE_KEY") else putString("$owner.$SOURCE_KEY", value.raw) }

    private companion object {
        const val FILE = "sonar.search"
        const val HISTORY_KEY = "search.history"
        const val SOURCE_KEY = "search.source"
    }
}
