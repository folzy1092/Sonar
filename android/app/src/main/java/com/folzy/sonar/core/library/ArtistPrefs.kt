package com.folzy.sonar.core.library

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.model.string
import java.text.Collator
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Вкус по артистам «Чаще · Реже · Никогда» (настройка `wave.artist_prefs`, docs/TASTE_ROOMS_PROMPT.md §1) — порт
// `ios/Sonar/Core/Library/ArtistPrefs.swift`; на ПК — `lib/artist-prefs-core.ts` и `wave.rs` `artist_prefs`. **Менять во всех
// местах: ПК, iPhone, Android.** Значение — тот же JSON, что на ПК: `{ "<имя в нижнем регистре>": { "name": "Имя", "level":
// "more" | "less" | "never" } }`. На телефоне он лежит строкой под ключом `wave.artist_prefs` (как iOS `SettingsStore`).
// `never` — артиста (и его соавторские треки) нет в волне и «Авто похожих», `more` / `less` — признак оценки ±1.
// Синк настроек на Android появится с A7 (`SettingsSyncAdapter`): там строка ⇄ объект, как на iPhone; пока — только локально.

/** Уровень артиста. [raw] — значение в JSON, [titleKey] — ключ перевода подписи на кнопке (общий с ПК). */
enum class ArtistLevel(val raw: String, val titleKey: String) {
    More("more", "вкус::Чаще"),
    Less("less", "вкус::Реже"),
    Never("never", "вкус::Никогда"),
    ;

    companion object {
        fun fromRaw(raw: String): ArtistLevel? = entries.firstOrNull { it.raw == raw }
    }
}

data class ArtistPref(val name: String, val level: ArtistLevel)

/** Строка экрана «Вкус»: ключ артиста и запись. */
data class ArtistPrefRow(val id: String, val pref: ArtistPref)

/** Для волны: «Чаще» / «Реже» — признак ±1, «Никогда» — набор для фильтра. */
data class ArtistPrefsSplit(val pref: Map<String, Double>, val never: Set<String>)

object ArtistPrefs {
    /** Ключ настройки (и ключ в `SharedPreferences`). */
    const val KEY = "wave.artist_prefs"

    /** Вес признака «Чаще» / «Реже» в оценке волны (`wave.rs` `PREF_WEIGHT`). */
    const val WEIGHT = 2.0

    /** Ключ артиста: нижний регистр без крайних пробелов (как `Track.artistKeys`). */
    fun key(name: String): String = name.trim().lowercase(Locale.ROOT)

    /** Разбор JSON: битые записи и чужие уровни пропускаются, ключ нормализуется. */
    fun parse(json: JsonElement?): Map<String, ArtistPref> {
        val map = json as? JsonObject ?: return emptyMap()
        val out = LinkedHashMap<String, ArtistPref>()
        for ((rawKey, entry) in map) {
            val fields = entry as? JsonObject ?: continue
            val level = fields["level"]?.string?.let(ArtistLevel::fromRaw) ?: continue
            val key = key(rawKey)
            if (key.isEmpty()) continue
            val name = fields["name"]?.string?.trim().orEmpty()
            out[key] = ArtistPref(name.ifEmpty { key }, level)
        }
        return out
    }

    /** Строка настройки → записи; пусто и не JSON — пусто. */
    fun decode(raw: String?): Map<String, ArtistPref> {
        if (raw.isNullOrBlank()) return emptyMap()
        val json = try {
            SonarJson.parseToJsonElement(raw)
        } catch (_: IllegalArgumentException) {
            return emptyMap()
        }
        return parse(json)
    }

    fun json(prefs: Map<String, ArtistPref>): JsonObject = JsonObject(
        prefs.toSortedMap().mapValues { (_, pref) ->
            // порядок ключей — как `.sortedKeys` на iPhone: level, name
            JsonObject(linkedMapOf("level" to JsonPrimitive(pref.level.raw), "name" to JsonPrimitive(pref.name)))
        },
    )

    /** Записи → строка настройки: ключи по алфавиту, чтобы одно и то же значение не гуляло между записями. */
    fun encode(prefs: Map<String, ArtistPref>): String = SonarJson.encodeToString(JsonElement.serializer(), json(prefs))

    /** Уровень трека по всем соавторам: `never` любого — `never`, иначе `more` перебивает `less` (`pref_of`). */
    fun level(prefs: Map<String, ArtistPref>, track: Track): ArtistLevel? {
        var best: ArtistLevel? = null
        for (key in track.artistKeys) {
            val level = prefs[key]?.level ?: continue
            if (level == ArtistLevel.Never) return ArtistLevel.Never
            if (level == ArtistLevel.More) best = ArtistLevel.More else if (best == null) best = ArtistLevel.Less
        }
        return best
    }

    fun level(prefs: Map<String, ArtistPref>, name: String): ArtistLevel? = prefs[key(name)]?.level

    /** Вопрос «артиста нет в волне?» — `never` для любого из соавторов трека. */
    fun isNever(prefs: Map<String, ArtistPref>, track: Track): Boolean = level(prefs, track) == ArtistLevel.Never

    /** С уровнем артиста; `null` — снять запись. Пустое имя — без изменений. */
    fun with(prefs: Map<String, ArtistPref>, name: String, level: ArtistLevel?): Map<String, ArtistPref> {
        val key = key(name)
        if (key.isEmpty()) return prefs
        val out = LinkedHashMap(prefs)
        if (level == null) out.remove(key) else out[key] = ArtistPref(name.trim(), level)
        return out
    }

    fun split(prefs: Map<String, ArtistPref>): ArtistPrefsSplit {
        val pref = LinkedHashMap<String, Double>()
        val never = LinkedHashSet<String>()
        for ((key, p) in prefs) {
            when (p.level) {
                ArtistLevel.More -> pref[key] = 1.0
                ArtistLevel.Less -> pref[key] = -1.0
                ArtistLevel.Never -> never.add(key)
            }
        }
        return ArtistPrefsSplit(pref, never)
    }

    /** Список для экрана «Вкус»: по имени без учёта регистра, с поиском по подстроке. */
    fun list(prefs: Map<String, ArtistPref>, query: String = ""): List<ArtistPrefRow> {
        val q = key(query)
        val collator = Collator.getInstance().apply { strength = Collator.SECONDARY }
        return prefs.map { ArtistPrefRow(it.key, it.value) }
            .filter { q.isEmpty() || it.pref.name.lowercase(Locale.ROOT).contains(q) }
            .sortedWith { a, b -> collator.compare(a.pref.name, b.pref.name) }
    }
}

/**
 * Вкус по артистам на устройстве (iOS — `SettingsStore.artistPrefs` / `setArtistPrefs`). [initial] — строка из хранилища
 * (`SharedPreferences`, ключ [ArtistPrefs.KEY]), [persist] получает новую строку на каждое изменение (правки редкие).
 */
class ArtistPrefsStore(initial: String?, private val persist: (String) -> Unit) {
    private val lock = Any()
    private val state = MutableStateFlow(ArtistPrefs.decode(initial))

    /** Текущие записи: ключ артиста → запись. */
    val prefs: StateFlow<Map<String, ArtistPref>> = state.asStateFlow()

    /** Поставить уровень артисту; `null` — снять. Пустое имя — ничего. */
    fun set(name: String, level: ArtistLevel?) {
        synchronized(lock) { replaceLocked(ArtistPrefs.with(state.value, name, level)) }
    }

    /** Заменить всё (так придёт значение из синка, A7). */
    fun replace(prefs: Map<String, ArtistPref>) {
        synchronized(lock) { replaceLocked(prefs) }
    }

    private fun replaceLocked(next: Map<String, ArtistPref>) {
        if (next == state.value) return
        state.value = next
        persist(ArtistPrefs.encode(next))
    }
}
