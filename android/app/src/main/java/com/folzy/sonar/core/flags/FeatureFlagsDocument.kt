package com.folzy.sonar.core.flags

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

// Дистанционное отключение функций (docs/RELIABILITY_7.md п. 6, docs/API.md «Флаги функций»): документ `sonar-flags+jws`,
// подписанный ключом решений. Чистый разбор и правило «выключено» — без сети и файлов. Порт `windows/src-tauri/src/remote_flags.rs`
// ↔ iOS `Core/RemoteFlags`; общие векторы — `updates/flags-vectors.json`. **Менять во всех местах.**
// Флаг только ВЫКЛЮЧАЕТ функцию из [FeatureFlags.KNOWN] на срок `until`; настройка пользователя не меняется.

class FeatureFlagsException internal constructor(message: String) : IllegalArgumentException(message)

/** Платформа этого клиента в `platforms`. */
const val FLAGS_PLATFORM = "android"

/** `(revision, issued_at)`: порядок пар — ровно правило «новее или равна по ревизии и не старше по выпуску». */
internal data class FlagsStamp(val revision: Long, val issuedAt: Long) : Comparable<FlagsStamp> {
    override fun compareTo(other: FlagsStamp): Int =
        compareValuesBy(this, other, FlagsStamp::revision, FlagsStamp::issuedAt)
}

internal class FlagEntry(val platforms: List<String>, val until: Long)

/** Проверенный документ. */
internal class FeatureFlagsDocument(
    val revision: Long,
    val issuedAt: Long,
    val expiresAt: Long,
    val flags: Map<String, FlagEntry>,
) {
    val stamp: FlagsStamp get() = FlagsStamp(revision, issuedAt)

    /**
     * Функция выключена на этой платформе в момент [nowMs]: документ не просрочен, флаг есть, платформа в списке, `until`
     * не наступил. Имена вне [FeatureFlags.KNOWN] клиент пропускает.
     */
    fun isOff(name: String, nowMs: Long, platform: String = FLAGS_PLATFORM): Boolean {
        if (name !in FeatureFlags.KNOWN || nowMs >= expiresAt) return false
        val entry = flags[name] ?: return false
        return platform in entry.platforms && nowMs < entry.until
    }

    /** Ближайший момент после [nowMs], когда ответ [isOff] может измениться; `null` — ждать нечего. */
    fun nextChange(nowMs: Long): Long? =
        (listOf(expiresAt) + flags.filterKeys { it in FeatureFlags.KNOWN }.values.map { it.until }).filter { it > nowMs }.minOrNull()
}

object FeatureFlags {
    /** Флаги, которые этот клиент умеет применять. Остальные имена валидны, но пропускаются. */
    val KNOWN: Set<String> = setOf("blend")

    /** Сведение (`audio.blend`). */
    const val BLEND = "blend"

    internal const val TYPE = "sonar-flags+jws"
    private val PLATFORMS = listOf("android", "ios", "windows")
    private val NAME = Regex("[a-z][a-z0-9_]{0,31}")
    private const val MAX_FLAGS = 32
    private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L
    private const val MAX_DEPTH = 8
    private val TOP_FIELDS = setOf("revision", "issued_at", "expires_at", "flags")
    private val FLAG_FIELDS = setOf("platforms", "until")

    /** [body] — данные, уже проверенные по подписи; формат здесь строгий: лишнее, повторы и дробные числа — ошибка. */
    internal fun parse(body: String): FeatureFlagsDocument {
        val top = Reader(body).document() as? Map<*, *> ?: bad()
        ensure(top.keys == TOP_FIELDS)
        val revision = integer(top["revision"])
        val issuedAt = integer(top["issued_at"])
        val expiresAt = integer(top["expires_at"])
        ensure(expiresAt > issuedAt)
        val raw = top["flags"] as? Map<*, *> ?: bad()
        ensure(raw.size <= MAX_FLAGS)
        val flags = LinkedHashMap<String, FlagEntry>()
        for ((name, value) in raw) {
            val flagName = name as? String ?: bad()
            ensure(NAME.matches(flagName))
            val entry = value as? Map<*, *> ?: bad()
            ensure(entry.keys == FLAG_FIELDS)
            val platforms = (entry["platforms"] as? List<*> ?: bad()).map { it as? String ?: bad() }
            ensure(platforms.isNotEmpty() && platforms.all { it in PLATFORMS } && platforms.zipWithNext().all { (a, b) -> a < b })
            flags[flagName] = FlagEntry(platforms, integer(entry["until"]))
        }
        return FeatureFlagsDocument(revision, issuedAt, expiresAt, flags)
    }

    private fun bad(): Nothing = throw FeatureFlagsException("Неверный документ флагов функций")

    private fun ensure(ok: Boolean) {
        if (!ok) bad()
    }

    private fun integer(value: Any?): Long {
        val number = value as? Long ?: bad()
        ensure(number in 1..MAX_SAFE_INTEGER)
        return number
    }

    /** Только объекты, массивы, строки и целые; повтор имени в объекте — ошибка (в отличие от разбора по умолчанию). */
    private class Reader(private val raw: String) {
        private var offset = 0
        private val next: Char? get() = raw.getOrNull(offset)

        fun document(): Any {
            val value = value(0)
            skipSpace()
            ensure(next == null)
            return value
        }

        private fun value(depth: Int): Any {
            ensure(depth <= MAX_DEPTH)
            skipSpace()
            return when (next) {
                '{' -> obj(depth)
                '[' -> list(depth)
                '"' -> string()
                else -> integerToken()
            }
        }

        private fun obj(depth: Int): Map<String, Any> {
            offset++
            val fields = LinkedHashMap<String, Any>()
            skipSpace()
            if (consume('}')) return fields
            do {
                skipSpace()
                val name = string()
                ensure(name !in fields && consume(':'))
                fields[name] = value(depth + 1)
            } while (consume(','))
            ensure(consume('}'))
            return fields
        }

        private fun list(depth: Int): List<Any> {
            offset++
            val items = ArrayList<Any>()
            skipSpace()
            if (consume(']')) return items
            do {
                items += value(depth + 1)
            } while (consume(','))
            ensure(consume(']'))
            return items
        }

        /** Целое без знака, дроби, порядка и ведущих нулей; больше 2^53−1 — ошибка. */
        private fun integerToken(): Long {
            val from = offset
            while (next?.let { it in '0'..'9' } == true) offset++
            val text = raw.substring(from, offset)
            val number = text.toLongOrNull() ?: bad()
            ensure(number.toString() == text)
            return number
        }

        private fun string(): String {
            ensure(consume('"'))
            val from = offset - 1
            while (offset < raw.length) {
                when (raw[offset++]) {
                    '\\' -> if (offset < raw.length) offset++
                    '"' -> {
                        val decoded = runCatching { Json.parseToJsonElement(raw.substring(from, offset)) }.getOrNull()
                        if (decoded is JsonPrimitive && decoded.isString) return decoded.content
                        bad()
                    }
                }
            }
            bad()
        }

        private fun consume(char: Char): Boolean {
            skipSpace()
            if (next != char) return false
            offset++
            return true
        }

        private fun skipSpace() {
            while (next?.let { it == ' ' || it == '\n' || it == '\r' || it == '\t' } == true) offset++
        }
    }
}
