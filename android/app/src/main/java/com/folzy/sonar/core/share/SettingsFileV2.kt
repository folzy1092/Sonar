package com.folzy.sonar.core.share

import com.folzy.sonar.ui.theme.MobileLook
import com.folzy.sonar.playback.fx.EqMath
import com.folzy.sonar.features.home.HomeLayout
import com.folzy.sonar.features.player.EqualizerUserPresets
import com.folzy.sonar.features.player.LyricsOption
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*

/** Плоские, проверенные значения. Передача по ссылке остаётся на v1. */
internal object SettingsFileV2 {
    const val LIMIT = 65536
    private val choices = MobileLook.choices + mapOf(
        "audio.on_interruption" to "duck pause none",
        "audio.quality" to "lossless high medium low", "audio.yt_quality" to "high normal",
        "appearance.glass_type" to "ultra balance no_blur",
        "player.surface_material" to "matte glass", "look.library_density" to "normal compact roomy",
        "gestures.library.left" to "play_next enqueue like delete off", "gestures.library.right" to "play_next enqueue like delete off",
        "gestures.queue.left" to "delete play_next enqueue like off", "gestures.queue.right" to "delete play_next enqueue like off",
        "gestures.mini.left" to "next previous like off", "gestures.mini.right" to "previous next like off",
        "gestures.cover.double_tap" to "off like next previous", "gestures.cover.triple_tap" to "off like next previous",
        "gestures.player.left" to "next previous like off", "gestures.player.right" to "previous next like off",
        "queue.view" to "extended normal",
        "general.restore" to "queue none track",
        "wave.mode" to "own fun calm sad hard night sleep popular focus fresh",
        "wave.discovery" to "medium low high", "wave.track_language" to "any en ru", "wave.genre" to "any rap",
        "audio.blend_type" to "auto bass filter echo smooth drop",
        "audio.blend_timing" to "auto cutLimit startBefore",
    ) + LyricsOption.entries.associate { it.key to it.profileValues() }
    private val ranges = MobileLook.ranges + mapOf(
        "player.surface_opacity" to 5..100, "audio.crossfade" to 0..12,
        "audio.blend_length" to 6..16, "audio.blend_start_before" to 1..45, "audio.blend_cut" to 0..45,
        "audio.blend_tempo" to 0..12,
    )
    val defaults: Map<String, Any> = MobileLook.numbers + MobileLook.bools + choices.mapValues { it.value.substringBefore(' ') } + mapOf(
        "queue.add_following" to true, "player.wave_why" to false, "general.haptics" to true,
        "queue.preview" to true, "tabs.collapse" to true, "android.mini.line" to true, "android.gestures.cover_tap" to true,
        "audio.eq_presets" to "", "audio.eq_enabled" to true, "audio.eq" to EqMath.encode(EqMath.flat), "player.pitch" to 0.0,
        "look.type_grid" to false, "player.waveform" to false, "audio.eq_headroom" to false,
        "home.sections" to HomeLayout().encode(),
        "player.pitch_linked" to false, "player.surface_opacity" to 35, "player.sleep_button" to false,
        "audio.gapless" to true, "general.similar_autoplay" to true,
        "audio.blend" to false, "audio.blend_key" to true, "audio.crossfade" to 0,
        "audio.blend_length" to 10, "audio.blend_cut" to 16, "audio.blend_start_before" to 16, "audio.blend_tempo" to 8,
    )

    // JsonPrimitive.double допускает и записи, которых в JSON нет (например, +2).
    private val number = Regex("""-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?""")
    private fun JsonPrimitive.checkedNumber(): JsonPrimitive {
        require(!isString && number.matches(content))
        return this
    }

    internal fun native(key: String, el: JsonElement): Any {
        if (key == EqualizerUserPresets.KEY) {
            val seen = mutableSetOf<String>()
            require(el.jsonArray.size <= 128)
            return EqualizerUserPresets.encode(el.jsonArray.map { row ->
                val pair = row.jsonArray
                require(pair.size == 2 && pair[0].jsonPrimitive.isString)
                val name = pair[0].jsonPrimitive.content
                require(name.length in 1..EqualizerUserPresets.MAX_NAME && name == name.trim() && seen.add(name))
                require(name.none { it.isISOControl() || it in "/\\:@" })
                name.encodeToByteArray(throwOnInvalidSequence = true)
                EqMath.Preset(name, EqMath.parse(native("audio.eq", pair[1]) as String))
            })
        }
        if (key == "audio.eq") {
            val values = el.jsonArray.map { it.jsonPrimitive.checkedNumber().double }
            require(values.size == 12 && values.all { it in -12.0..12.0 } && EqMath.normalize(values) == values)
            return EqMath.encode(values)
        }
        val v = el.jsonPrimitive
        if (key == "home.sections") {
            require(v.isString && v.content.length <= 256 && HomeLayout.read(v.content).encode() == v.content)
            return v.content
        }
        if (key in choices) {
            require(v.isString && v.content in choices.getValue(key).split(' '))
            return v.content
        }
        require(!v.isString && v !== JsonNull)
        if (key in ranges) {
            val n = v.checkedNumber().int
            require(n in ranges.getValue(key) && (key != "audio.blend_length" || n in listOf(6, 10, 16)))
            return n
        }
        if (key == "player.pitch") return v.checkedNumber().double.also { require(it in -12.0..12.0) }
        require(defaults[key] is Boolean)
        return v.content.toBooleanStrict()
    }

    fun parseValues(values: Map<String, String>): Map<String, Any> = values.mapValues { (key, raw) ->
        when (key) {
            "audio.eq", EqualizerUserPresets.KEY, "home.sections" -> raw
            "player.pitch" -> raw.toDouble()
            in choices -> raw
            in ranges -> raw.toInt()
            else -> raw.toBooleanStrict()
        }
    }

    internal fun rows(values: Map<String, Any>): List<JsonArray> =
        values.toSortedMap().map { (key, value) ->
            val el = when (value) {
                is Boolean -> JsonPrimitive(value)
                is Number -> JsonPrimitive(value)
                is String -> when (key) {
                    EqualizerUserPresets.KEY -> JsonArray(EqualizerUserPresets.parse(value).map { preset ->
                        JsonArray(listOf(JsonPrimitive(preset.name), JsonArray(preset.gains.map { JsonPrimitive(it) })))
                    })
                    "audio.eq" -> JsonArray(EqMath.parse(value).map { JsonPrimitive(it) })
                    else -> JsonPrimitive(value)
                }
                else -> error("type")
            }
            require(native(key, el) == value)
            JsonArray(listOf(JsonPrimitive(key), el))
        }

    fun encode(values: Map<String, Any>): String {
        require(values.isNotEmpty())
        return JsonArray(listOf(JsonPrimitive("sonarprefs"), JsonPrimitive(2), JsonPrimitive("android"), JsonArray(rows(values))))
            .toString().also { require(it.toByteArray().size <= LIMIT) }
    }

    fun fileBytes(raw: String): ByteArray = raw.encodeToByteArray().also { require(it.size <= LIMIT) }

    internal fun document(raw: String): JsonArray {
        require(raw.length <= LIMIT && raw.toByteArray().size <= LIMIT)
        // Ограничиваем вложенность до разбора. Скобки в названии пресета — часть строки.
        var depth = 0
        var quoted = false
        var escaped = false
        for (c in raw) when {
            escaped -> escaped = false
            quoted && c == '\\' -> escaped = true
            c == '"' -> quoted = !quoted
            quoted -> require(c >= ' ')
            c == '{' || c == '}' -> error("object")
            c == '[' -> require(++depth <= 6)
            c == ']' -> require(--depth >= 0)
        }
        require(!quoted && depth == 0)
        return Json.parseToJsonElement(raw).jsonArray
    }

    fun decode(raw: String): Map<String, Any>? = runCatching {
        val a = document(raw)
        require(a.size == 4 && a[0] == JsonPrimitive("sonarprefs") && a[1] == JsonPrimitive(2) &&
            a[2] == JsonPrimitive("android") && a[3].jsonArray.isNotEmpty())
        val out = linkedMapOf<String, Any>()
        for (entry in a[3].jsonArray) {
            val pair = entry.jsonArray
            require(pair.size == 2 && pair[0].jsonPrimitive.isString)
            val key = pair[0].jsonPrimitive.content
            require(key !in out)
            out[key] = native(key, pair[1])
        }
        out
    }.getOrNull()
}

/** Отдельный файл SharedPreferences. Для синка по-прежнему читается только базовое значение. */
internal class ProfileLayer(private val read: (String) -> String?, private val save: (Map<String, String?>) -> Unit) {
    constructor(read: (String) -> String?, write: (String, String?) -> Unit) :
        this(read, { entries: Map<String, String?> -> entries.forEach { (key, value) -> write(key, value) } })

    private var scope = ""
    val values = MutableStateFlow<Map<String, Any>>(emptyMap())
    val preserved = MutableStateFlow<Map<String, JsonPrimitive>>(emptyMap())
    class Undo(val local: Map<String, Any>, val extras: Map<String, JsonPrimitive>)
    val previous = MutableStateFlow<Undo?>(null)
    private val portableKey get() = "portable.$scope"
    private val undoKey get() = "undo.$scope"
    private val undoExtras get() = "undo.$portableKey"

    @Synchronized fun select(id: String?) {
        scope = id?.let { "account.$it" } ?: "guest"
        values.value = read(scope)?.let(SettingsFileV2::decode).orEmpty()
        preserved.value = read(portableKey)?.let(SettingsFileV3::decode)?.preserved.orEmpty()
        previous.value = read(undoKey)?.let { raw ->
            val extras = read(undoExtras)
            Undo(if (raw.isEmpty()) emptyMap() else SettingsFileV2.decode(raw) ?: return@let null,
                if (extras == null) emptyMap() else SettingsFileV3.decode(extras)?.preserved ?: return@let null)
        }
    }

    private fun install(local: Map<String, Any>, extras: Map<String, JsonPrimitive>, backup: Undo?) {
        check(scope.isNotEmpty())
        fun portable(fields: Map<String, JsonPrimitive>) =
            if (fields.isEmpty()) null else SettingsFileV3.encode(emptyMap(), fields)
        // Проверяем весь документ до записи. Пустая строка означает откат к настройкам аккаунта.
        save(mapOf(
            scope to if (local.isEmpty()) null else SettingsFileV2.encode(local),
            portableKey to portable(extras),
            undoKey to backup?.local?.let { if (it.isEmpty()) "" else SettingsFileV2.encode(it) },
            undoExtras to backup?.extras?.let(::portable),
        ))
        values.value = local
        preserved.value = extras
        previous.value = backup
    }

    @Synchronized fun applyPortable(profile: PortableProfile) {
        // Не соединять один параметр нового стиля со второй половиной старого.
        val old = if (profile.preserved.keys.any { it in SettingsFileV3.appearance })
            preserved.value - SettingsFileV3.appearance else preserved.value
        val extras = old + profile.preserved
        SettingsFileV3.encode(profile.applied, extras)
        install(values.value + profile.applied, extras, Undo(values.value, preserved.value))
    }

    @Synchronized fun exportPortable(current: Map<String, Any>): String {
        check(scope.isNotEmpty())
        // В Android одна встроенная поверхность. При пересылке старого документа сохраняем его состав.
        val extras = preserved.value.ifEmpty { SettingsFileV3.appearance.associateWith { JsonPrimitive("classic") } }
        val keys = SettingsFileV3.supported.sortedByDescending { it in values.value }
            .take(SettingsFileV3.MAX_FIELDS - extras.size)
        return SettingsFileV3.encode(current.filterKeys { it in keys }, extras)
    }

    @Synchronized fun undo(saved: Undo): Boolean {
        if (previous.value !== saved) return false
        install(saved.local, saved.extras, null)
        return true
    }

    @Synchronized fun clear() = install(emptyMap(), emptyMap(), null)
    @Synchronized fun replace(next: Map<String, Any>) =
        install(next.toMap(), preserved.value, if (next.isEmpty()) null else Undo(values.value, preserved.value))
    @Synchronized fun drop(vararg keys: String) {
        if (keys.any { it in values.value }) install(values.value - keys.toSet(), preserved.value, null)
    }
}

internal object LocalSettings {
    private var prefs: android.content.SharedPreferences? = null
    val layer = ProfileLayer({ prefs?.getString(it, null) }, { entries: Map<String, String?> ->
        val editor = checkNotNull(prefs).edit()
        entries.forEach { (key, raw) -> editor.putString(key, raw) }
        editor.apply()
    })
    val values get() = layer.values
    operator fun get(key: String) = values.value[key]
    fun drop(vararg keys: String) = layer.drop(*keys)
    fun select(context: android.content.Context, id: String?) {
        prefs = context.getSharedPreferences("settings.profile.v2", android.content.Context.MODE_PRIVATE)
        layer.select(id)
    }
}
