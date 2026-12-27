package com.folzy.sonar.core.history

import com.folzy.sonar.core.model.Track
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatterBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

internal data class ListeningEntry(val day: LocalDate, val start: Long, val row: PlayRow)
internal data class Credit(val name: String, val tracks: List<Track>)

internal data class ListeningPeriod(
    val first: LocalDate,
    val last: LocalDate,
    val zone: ZoneId,
    val entries: List<ListeningEntry>,
    val daily: Map<LocalDate, Long>,
) {
    val busiest = daily.maxByOrNull { it.value }
    val top = entries.groupingBy { it.row.ref }.eachCount().maxByOrNull { it.value }

    /** Только явные участники. Запятая и & могут быть частью имени. Повторы не дают дополнительных связей. */
    fun credits(tracks: Map<String, Track>, focus: Credit? = null): List<Credit> {
        val source = focus?.tracks?.asSequence()
            ?: entries.asSequence().map { it.row.ref }.distinct().mapNotNull(tracks::get)
        val byArtist = mutableMapOf<String, MutableList<Track>>()
        val labels = mutableMapOf<String, String>()
        for (track in source) {
            val names = track.artists.map { it.name.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }
            if (names.size < 2) continue
            for (name in names) {
                val key = name.lowercase()
                if (focus?.name?.lowercase() == key) continue
                labels.putIfAbsent(key, name)
                byArtist.getOrPut(key) { mutableListOf() }.add(track)
            }
        }
        return byArtist.map { (key, songs) -> Credit(labels.getValue(key), songs) }
            .sortedWith(compareByDescending<Credit> { it.tracks.size }.thenBy { it.name.lowercase() })
    }

    /** Дата начала определяет период. Не сериализуем объекты Track или PlayRow даже для предпросмотра. */
    fun export(
        tracks: Map<String, Track>, language: String, names: Boolean, times: Boolean, translate: (String) -> String,
    ): JsonObject = buildJsonObject {
        put("schema", "sonar.listening.v1")
        put("language", language)
        put("timeZone", zone.id)
        put("from", first.toString())
        put("through", last.toString())
        put("columns", buildJsonObject {
            put("day", translate("Календарь"))
            put("listened_ms", translate("Длительность") + " (ms)")
            if (names) {
                put("title", translate("Название трека"))
                put("artist", translate("Артист"))
            }
            if (times) put("started_at", translate("Точное время начала") + " (UTC)")
        })
        val utc = DateTimeFormatterBuilder().appendInstant(3).toFormatter()
        putJsonArray("rows") {
            for ((day, start, row) in entries) {
                add(buildJsonObject {
                    put("day", day.toString())
                    put("listened_ms", row.ms)
                    if (names) {
                        val track = tracks[row.ref]
                        put("title", track?.title.orEmpty())
                        put("artist", track?.artist?.takeIf { it.isNotBlank() }
                            ?: track?.artists?.joinToString(", ") { it.name }?.takeIf { it.isNotBlank() } ?: row.artist)
                    }
                    if (times) put("started_at", utc.format(Instant.ofEpochMilli(start)))
                })
            }
        }
    }
}

/** Открываем файл заново после закрытия потока. Даже испорченный провайдер не заставит прочесть больше объёма снимка. */
internal fun verifyListeningFile(expected: ByteArray, read: java.io.InputStream): Boolean = read.use { stream ->
    val buffer = ByteArray(8192)
    var offset = 0
    while (offset < expected.size) {
        val count = stream.read(buffer, 0, minOf(buffer.size, expected.size - offset))
        if (count <= 0) return false
        for (i in 0 until count) if (buffer[i] != expected[offset + i]) return false
        offset += count
    }
    stream.read() == -1 && Json.parseToJsonElement(expected.decodeToString()) is JsonObject
}
