package com.folzy.sonar.core.export

import com.folzy.sonar.core.model.RefKind
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.Track
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.roundToLong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

// Экспорт плейлиста в файл — порт `ios/Sonar/Core/Export/PlaylistExport.swift`, те же правила, что на ПК
// (`windows/src/lib/export.ts`, имя файла — и `src-tauri/src/export.rs`): M3U8 (`#EXTINF:<сек>,<артист> - <название>` +
// ссылка на трек в сервисе), CSV (title, artist, album, duration, service, link, added) и JSON (массив `Track` как в
// docs/API.md + `added_at`). **Менять во всех местах: iOS, Windows, Android.** Здесь — только текст файла и имя; сам файл
// пишет лист «Экспорт» (`features/library/ExportSheet.kt`).

/** Формат файла; название формата не переводят. */
enum class ExportFormat(val fileExtension: String) {
    M3u8("m3u8"),
    Csv("csv"),
    Json("json"),
    ;

    val label: String get() = fileExtension.uppercase()
}

/** Трек списка и когда он добавлен (мс с 1970; у Любимых и плейлистов сервисов — неизвестно, `null`). */
data class ExportItem(val track: Track, val addedAt: Long? = null)

object PlaylistExport {
    /** Длинное имя файла обрезаем (то же число на ПК — `MAX_NAME_CHARS`). */
    const val MAX_NAME_CHARS = 100

    /** Имя, если от названия плейлиста ничего не осталось. */
    const val FALLBACK_NAME = "Sonar"
    val csvColumns = listOf("title", "artist", "album", "duration", "service", "link", "added")

    private val forbidden = "<>:\"/\\|?*".map { it.code }.toSet()
    private val reserved: Set<String> = setOf("con", "prn", "aux", "nul") + (1..9).flatMap { listOf("com$it", "lpt$it") }

    /** Начало ячейки, которое Excel и Таблицы считают формулой (первый Unicode scalar, как на iPhone и ПК). */
    private val formulaStart = "=+-@\t\r".map { it.code }.toSet()

    /** Что `encodeURIComponent` оставляет как есть. */
    private const val URI_COMPONENT_SAFE = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.!~*'()"
    private const val NEXT_LINE = 0x85
    private const val MS_IN_SECOND = 1000.0
    private val isoFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC)
    private val prettyJson = Json {
        prettyPrint = true
        prettyPrintIndent = "  "
    }

    // region Имя файла

    /**
     * Название плейлиста → имя файла без расширения: запрещённые знаки и управляющие символы — пробел, пробелы
     * схлопываются, точки и пробелы по краям убираются, до [MAX_NAME_CHARS] символов (Unicode scalar, как на ПК), имя
     * устройства Windows (CON, NUL…) — с `_` в начале, пустое — [FALLBACK_NAME].
     */
    fun safeFileName(name: String): String {
        val replaced = StringBuilder()
        name.codePoints().forEach { point ->
            val bad = point in forbidden || Character.getType(point) == Character.CONTROL.toInt()
            replaced.appendCodePoint(if (bad) ' '.code else point)
        }
        val words = splitWhitespace(replaced.toString())
        val cut = StringBuilder()
        words.joinToString(" ").codePoints().limit(MAX_NAME_CHARS.toLong()).forEach { cut.appendCodePoint(it) }
        val trimmed = cut.toString().trim { it == '.' || isWhitespace(it.code) }
        if (trimmed.isEmpty()) return FALLBACK_NAME
        val stem = trimmed.substringBefore('.').trim { isInlineSpace(it) }
        return if (stem.lowercase() in reserved) "_$trimmed" else trimmed
    }

    // endregion

    // region Ссылки

    /**
     * Ссылка на трек на сайте сервиса: своя ссылка трека (если http/https), иначе — по ref из реестра. У SoundCloud
     * без ссылки и у локальных файлов — `null`.
     */
    fun trackWebUrl(track: Track): String? {
        track.url?.let { url ->
            val lower = url.lowercase()
            if (lower.startsWith("http://") || lower.startsWith("https://")) return url
        }
        val parsed = ServiceRegistry.parse(track.ref)
        if (parsed == null || parsed.kind != RefKind.Track) return null
        val raw = track.ref.substringAfter(':')
        if (raw.isEmpty()) return null
        val id = percentEncode(raw)
        return when (parsed.info.id) {
            ServiceID.Ym -> "https://music.yandex.ru/track/$id"
            ServiceID.Yt -> "https://music.youtube.com/watch?v=$id"
            ServiceID.Sp -> "https://open.spotify.com/track/$id"
            // VK убран, но старые треки в плейлистах остались — ссылка на них в выгрузке пусть живёт
            ServiceID.Vk -> "https://vk.com/audio$id"
            ServiceID.Sc, ServiceID.Local -> null
        }
    }

    /** Название сервиса трека по реестру (как есть, без перевода). */
    fun serviceName(ref: String): String = ServiceRegistry.parse(ref)?.info?.name.orEmpty()

    // endregion

    // region Форматы

    /**
     * M3U8 (UTF-8): заголовок, `#EXTINF:<сек>,<артист> - <название>`, следующей строкой — ссылка (нет ссылки — ref).
     * Неизвестная длительность — `-1`.
     */
    fun m3u8(name: String, items: List<ExportItem>): String {
        val lines = mutableListOf("#EXTM3U", "#PLAYLIST:${oneLine(name)}")
        for (item in items) {
            val sec = seconds(item.track.durationMs)
            val label = listOf(oneLine(item.track.artist), oneLine(item.track.title)).filter { it.isNotEmpty() }.joinToString(" - ")
            lines += "#EXTINF:${if (sec > 0) sec else -1},$label"
            lines += oneLine(trackWebUrl(item.track) ?: item.track.ref)
        }
        return lines.joinToString("\n") + "\n"
    }

    /**
     * Ячейка CSV по RFC 4180: в кавычках, если есть запятая, кавычка или перенос строки; кавычки удваиваются. [text] —
     * пользовательский текст: начало-формулу гасим апострофом.
     */
    fun csvCell(value: String, text: Boolean = false): String {
        val first = value.codePoints().findFirst()
        val safe = if (text && first.isPresent && first.asInt in formulaStart) "'$value" else value
        val needsQuotes = safe.any { it == ',' || it == '"' || it == '\r' || it == '\n' }
        return if (needsQuotes) "\"" + safe.replace("\"", "\"\"") + "\"" else safe
    }

    /**
     * CSV: BOM (чтобы Excel узнал UTF-8), строки через CRLF. `duration` — секунды, `added` — дата ISO 8601 в UTC (пусто,
     * если неизвестна), `service` — название сервиса ([label]).
     */
    fun csv(items: List<ExportItem>, label: (String) -> String = ::serviceName): String {
        val rows = mutableListOf(csvColumns.joinToString(","))
        for (item in items) {
            val track = item.track
            rows += listOf(
                csvCell(track.title, text = true),
                csvCell(track.artist, text = true),
                csvCell(track.album?.title.orEmpty(), text = true),
                seconds(track.durationMs).toString(),
                csvCell(label(track.ref), text = true),
                csvCell(trackWebUrl(track).orEmpty()),
                isoDate(item.addedAt),
            ).joinToString(",")
        }
        return "﻿" + rows.joinToString("\r\n") + "\r\n"
    }

    /**
     * JSON: массив `Track` в форме API.md + `added_at` (мс или null). Поля клиента (`plays`, `tags`, `loudness`) в файл
     * не идут; ключи по алфавиту — как на iPhone.
     */
    fun json(items: List<ExportItem>): String = prettyJson.encodeToString(JsonArray.serializer(), JsonArray(items.map(::jsonRow))) + "\n"

    /** Текст файла в нужном формате. */
    fun text(format: ExportFormat, name: String, items: List<ExportItem>, label: (String) -> String = ::serviceName): String =
        when (format) {
            ExportFormat.M3u8 -> m3u8(name, items)
            ExportFormat.Csv -> csv(items, label)
            ExportFormat.Json -> json(items)
        }

    /** Имя файла: `<имя плейлиста>.<формат>`. */
    fun fileName(format: ExportFormat, name: String): String = safeFileName(name) + "." + format.fileExtension

    // endregion

    // region Помощники

    private fun oneLine(s: String): String =
        s.split('\r', '\n').filter { it.isNotEmpty() }.joinToString(" ").trim { isInlineSpace(it) }

    private fun seconds(ms: Int): Long = if (ms > 0) (ms / MS_IN_SECOND).roundToLong() else 0

    private fun isoDate(ms: Long?): String = if (ms == null) "" else isoFormat.format(Instant.ofEpochMilli(ms))

    /** Строка JSON: поля `Track` из API.md (null пишется явно) + `added_at`; ключи по алфавиту. */
    private fun jsonRow(item: ExportItem): JsonObject {
        val track = item.track
        val artists = track.artists.map { artist ->
            buildJsonObject {
                put("avatar_url", artist.avatarUrl.asJson())
                put("name", JsonPrimitive(artist.name))
                put("ref", JsonPrimitive(artist.ref))
            }
        }
        val album = track.album?.let { ref ->
            buildJsonObject {
                put("ref", JsonPrimitive(ref.ref))
                put("title", JsonPrimitive(ref.title))
            }
        }
        return buildJsonObject {
            put("added_at", item.addedAt?.let { JsonPrimitive(it) } ?: JsonNull)
            put("album", album ?: JsonNull)
            put("artist", JsonPrimitive(track.artist))
            put("artists", JsonArray(artists))
            put("available", JsonPrimitive(track.available))
            put("cover_url", track.coverUrl.asJson())
            put("duration_ms", JsonPrimitive(track.durationMs))
            put("explicit", JsonPrimitive(track.explicit))
            put("ref", JsonPrimitive(track.ref))
            put("title", JsonPrimitive(track.title))
            put("url", track.url.asJson())
        }
    }

    private fun String?.asJson() = if (this == null) JsonNull else JsonPrimitive(this)

    /** Белый пробел Unicode (свойство White_Space), как `properties.isWhitespace` в Swift. */
    private fun isWhitespace(point: Int): Boolean =
        point in 9..13 || point == NEXT_LINE || Character.isSpaceChar(point)

    /** Пробел внутри строки: Zs и табуляция (`CharacterSet.whitespaces` в Swift). */
    private fun isInlineSpace(c: Char): Boolean = c == '\t' || Character.getType(c) == Character.SPACE_SEPARATOR.toInt()

    private fun splitWhitespace(text: String): List<String> {
        val words = mutableListOf<String>()
        val current = StringBuilder()
        text.codePoints().forEach { point ->
            if (isWhitespace(point)) {
                if (current.isNotEmpty()) words += current.toString()
                current.setLength(0)
            } else {
                current.appendCodePoint(point)
            }
        }
        if (current.isNotEmpty()) words += current.toString()
        return words
    }

    private fun percentEncode(raw: String): String {
        val out = StringBuilder()
        for (byte in raw.toByteArray(Charsets.UTF_8)) {
            val c = (byte.toInt() and 0xFF).toChar()
            if (c in URI_COMPONENT_SAFE) out.append(c) else out.append('%').append("%02X".format(byte.toInt() and 0xFF))
        }
        return out.toString()
    }

    // endregion
}
