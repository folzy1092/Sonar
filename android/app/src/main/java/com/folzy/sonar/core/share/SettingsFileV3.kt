package com.folzy.sonar.core.share

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/** Параметры других клиентов видны при подтверждении, но никогда не подмешиваются в настройки проигрывателя. */
internal data class PortableProfile(
    val platform: String,
    val applied: Map<String, Any>,
    val preserved: Map<String, JsonPrimitive>,
)

internal object SettingsFileV3 {
    const val MAX_FIELDS = 64
    const val STYLE = "x.appearance_style"
    const val SURFACE = "x.appearance_surface"
    val appearance = setOf(STYLE, SURFACE)
    val supported = setOf("audio.eq", "audio.eq_enabled", "audio.eq_presets")
    private val platforms = setOf("windows", "ios", "android")
    private val keyPattern = Regex("""(x|windows|ios|android)\.[a-z][a-z0-9_.]{0,62}""")
    private val blocked = listOf("token", "secret", "pass", "path", "auth", "email", "login", "user", "url", "key", "cookie")
    private val option = Regex("[a-z][a-z0-9_-]{0,23}")
    private val integer = Regex("-?(0|[1-9][0-9]*)")

    private fun validateExtra(key: String, value: JsonPrimitive) {
        require(value !== JsonNull)
        val flag = !value.isString && value.content in setOf("true", "false")
        if (key == "appearance.animations") {
            require(flag)
            return
        }
        require(keyPattern.matches(key) && blocked.none { it in key })
        if (key in appearance) require(value.isString && value.content != "custom")
        if (value.isString) require(option.matches(value.content))
        else if (!flag) require(integer.matches(value.content) && value.content.toInt() in -1_000_000..1_000_000)
    }

    fun decode(raw: String): PortableProfile? = runCatching {
        val document = SettingsFileV2.document(raw)
        require(document.size == 4 && document[0] == JsonPrimitive("sonarprefs") && document[1] == JsonPrimitive(3))
        val origin = document[2].jsonPrimitive
        require(origin.isString && origin.content in platforms)
        val rows = document[3].jsonArray
        require(rows.size in 1..MAX_FIELDS)
        val applied = linkedMapOf<String, Any>()
        val preserved = linkedMapOf<String, JsonPrimitive>()
        for (row in rows) {
            val pair = row.jsonArray
            require(pair.size == 2 && pair[0].jsonPrimitive.isString)
            val key = pair[0].jsonPrimitive.content
            require(key !in applied && key !in preserved)
            if (key in supported) applied[key] = SettingsFileV2.native(key, pair[1])
            else {
                val value = pair[1].jsonPrimitive
                validateExtra(key, value)
                preserved[key] = value
            }
        }
        PortableProfile(origin.content, applied, preserved)
    }.getOrNull()

    fun encode(applied: Map<String, Any>, preserved: Map<String, JsonPrimitive>): String {
        require(applied.keys.all { it in supported } && (applied.size + preserved.size) in 1..MAX_FIELDS)
        val rows = SettingsFileV2.rows(applied) + preserved.toSortedMap().map { (key, value) ->
            validateExtra(key, value)
            JsonArray(listOf(JsonPrimitive(key), value))
        }
        return JsonArray(listOf(JsonPrimitive("sonarprefs"), JsonPrimitive(3), JsonPrimitive("android"), JsonArray(rows)))
            .toString().also { require(it.toByteArray().size <= SettingsFileV2.LIMIT) }
    }
}
