package com.folzy.sonar.core.share

import java.io.InputStream

/** Public, platform-specific Sonar profile. Never serialize complete preferences or arbitrary strings.
 * Mirrors shared/settings-profile.ts. Whole record must validate before any preference is written. */
internal object SettingsProfile {
    const val SCHEME = "sonar://settings/"
    const val SITE = "https://try-sonar.ru/settings-share/#"
    private const val PREFIX = "v1.android."
    private const val MAX_RAW = 2048
    private val fields = linkedMapOf(
        "mode" to setOf("own", "fun", "calm", "sad", "hard", "night", "sleep", "popular", "focus", "fresh"),
        "discovery" to setOf("low", "medium", "high"),
        "language" to setOf("any", "en", "ru"),
        "genre" to setOf("any", "rap"),
        "pitchLinked" to setOf("on", "off"),
    )

    fun parse(raw: String): Map<String, String>? {
        if (raw.length !in 1..MAX_RAW || !raw.startsWith(PREFIX)) return null
        val out = linkedMapOf<String, String>()
        for (pair in raw.substring(PREFIX.length).split('~')) {
            val pos = pair.indexOf('=')
            if (pos < 1) return null
            val key = pair.substring(0, pos)
            val value = pair.substring(pos + 1)
            if (key in out || fields[key]?.contains(value) != true) return null
            out[key] = value
        }
        return out
    }

    fun encode(values: Map<String, String>): String {
        require(values.isNotEmpty() && values.all { (key, value) -> fields[key]?.contains(value) == true })
        return PREFIX + fields.keys.filter { it in values }.joinToString("~") { it + "=" + values.getValue(it) }
    }

    fun fromLink(link: String): Map<String, String>? =
        if (link.startsWith(SCHEME) && link.length <= SCHEME.length + MAX_RAW) parse(link.substring(SCHEME.length)) else null

    /** Уже при чтении сохраняем старую границу v1. Для JSON допускается до 64 КиБ. */
    fun readFile(input: InputStream): Map<String, String>? =
        readDocument(input)?.takeIf { it.portable == null }?.values

    fun readDocument(input: InputStream): SettingsProfileInbox.Preview? {
        val bytes = ByteArray(SettingsFileV2.LIMIT + 1)
        var limit = MAX_RAW + 3
        var used = 0
        while (used < limit) {
            val n = input.read(bytes, used, limit - used)
            if (n < 0) break
            if (n == 0) return null
            used += n
            if (bytes[0].toInt().toChar() in "[ \t\r\n") limit = bytes.size
        }
        if (used == limit) return null
        val text = runCatching { bytes.decodeToString(0, used, throwOnInvalidSequence = true) }.getOrNull() ?: return null
        if (limit == bytes.size) {
            val portable = SettingsFileV3.decode(text)
            val values = portable?.applied ?: SettingsFileV2.decode(text) ?: return null
            return SettingsProfileInbox.Preview(values.mapValues { it.value.toString() }, portable)
        }
        val raw = if (text.endsWith("\r\n")) text.dropLast(2) else text.removeSuffix("\n")
        return parse(raw)?.let { SettingsProfileInbox.Preview(it) }
    }
}
