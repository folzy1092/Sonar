package com.folzy.sonar.core.downloads

import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.ui.format.tracksCount
import java.io.File
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

// Порт `ios/Sonar/Core/Storage/DownloadPlan.swift` — чистые правила «Скачать» (`docs/OFFLINE.md` §8, зеркало ПК
// `windows/src/lib/downloads-core.ts`): оценка размера пачки, когда спрашивать, что из Любимых влезает в лимит, свободное
// место, разбор плейлиста HLS. **Менять во всех местах: ПК, iOS, Android.**
// Отличия от iOS: адреса — строки (как `Track.coverUrl`); свободное место — `File.usableSpace` (на iOS «важное» место).

object DownloadPlan {
    /** Больше — спросить перед пачкой (§8.2), как на ПК. */
    const val CONFIRM_TRACKS = 50
    const val CONFIRM_BYTES: Long = 1L shl 30

    /** По скольку треков качать за раз. */
    const val PARALLEL = 2

    /** Лимит автоскачивания Любимых, ГБ (`storage.auto_download_limit_gb`). */
    val limitOptions = listOf(2, 5, 10, 20, 50)

    /** Битрейт Яндекса по `audio.quality`; lossless — FLAC, в среднем ~1000 кбит/с. */
    private val yandexKbps = mapOf("low" to 192, "medium" to 256, "high" to 320, "lossless" to 1000)

    /** Остальные сервисы отдают свой максимум — берём среднее. */
    private const val OTHER_KBPS = 160

    /** Длительность неизвестна — средняя песня. */
    private const val FALLBACK_MS = 210_000

    private const val BITS_IN_BYTE = 8L
    private const val MEGABYTE = 1L shl 20

    /** Примерный размер трека в байтах: длительность × битрейт. */
    fun trackBytes(track: Track, quality: String): Long {
        val kbps = if (track.ref.startsWith("ym:")) yandexKbps[quality] ?: 1000 else OTHER_KBPS
        val ms = if (track.durationMs > 0) track.durationMs else FALLBACK_MS
        return ms.toLong() * kbps / BITS_IN_BYTE
    }

    fun batchBytes(tracks: List<Track>, quality: String): Long = tracks.sumOf { trackBytes(it, quality) }

    fun needsConfirm(count: Int, bytes: Long): Boolean = count > CONFIRM_TRACKS || bytes > CONFIRM_BYTES

    /**
     * Автоскачивание Любимых: что по порядку (свежие лайки первыми) влезает в лимит поверх уже скачанного. Первый не
     * влезший останавливает подбор — иначе мелкие старые треки обгоняли бы свежие лайки.
     */
    fun fitToLimit(tracks: List<Track>, used: Long, limit: Long, quality: String): List<Track> {
        var total = used
        val out = ArrayList<Track>()
        for (track in tracks) {
            total += trackBytes(track, quality)
            if (total > limit) break
            out.add(track)
        }
        return out
    }

    /** Пачка для «Скачать всё» / Любимых: сколько займёт и сколько свободно. */
    class Batch(val tracks: List<Track>, quality: String, val free: Long?) {
        val bytes: Long = batchBytes(tracks, quality)

        /** Место не узнали — пробуем: упрёмся — трек вернёт ошибку. */
        val fits: Boolean get() = free?.let { bytes < it } ?: true
        val needsConfirm: Boolean get() = needsConfirm(tracks.size, bytes)

        /** «120 треков · ~1.4 ГБ · свободно 20.3 ГБ» — как на ПК. */
        val summary: String
            get() {
                val parts = mutableListOf(tracksCount(tracks.size), "~" + bytesText(bytes))
                free?.let { parts.add(t("свободно {n}", mapOf("n" to bytesText(it)))) }
                return parts.joinToString(" · ")
            }
    }

    /** Свободно на диске. Папки ещё нет (первое скачивание) — смотрим ближайшую существующую выше. Не узнали — null. */
    fun freeBytes(dir: File): Long? {
        var current: File? = dir
        while (current != null && !current.exists()) current = current.parentFile
        return current?.usableSpace?.takeIf { it > 0 }
    }

    /** «340 МБ» / «1.2 ГБ». */
    fun bytesText(bytes: Long): String {
        val gb = bytes.toDouble() / CONFIRM_BYTES
        if (gb >= 1) return t("{n} ГБ", mapOf("n" to String.format(Locale.ROOT, "%.1f", gb)))
        val mb = maxOf(1L, Math.round(bytes.toDouble() / MEGABYTE))
        return t("{n} МБ", mapOf("n" to "$mb"))
    }
}

/** Плейлист HLS SoundCloud → что склеить в один файл (как ПК `cache_hls`). Шифрованное и `.ts` — не склеиваем. */
sealed interface HLSPlaylist {
    /** Куски mp3 подряд. */
    data class Mp3(val segments: List<String>) : HLSPlaylist

    /** fMP4: инициализация + куски. */
    data class Fmp4(val initial: String, val segments: List<String>) : HLSPlaylist

    /** Мастер-плейлист — взять первый вариант. */
    data class Variant(val url: String) : HLSPlaylist

    companion object {
        /** Разбор текста плейлиста; ссылки внутри — относительно [base]. Не умеем склеить — null. */
        fun parse(text: String, base: String): HLSPlaylist? {
            val root = base.toHttpUrlOrNull() ?: return null
            val lines = text.lines().map { it.trim() }
            if (lines.firstOrNull()?.startsWith("#EXTM3U") != true) return null
            fun resolve(ref: String): String? = root.resolve(ref)?.toString()
            var initial: String? = null
            val segments = ArrayList<String>()
            var nextIsVariant = false
            for (line in lines) {
                if (line.isEmpty()) continue
                if (line.startsWith("#EXT-X-KEY") && !line.contains("METHOD=NONE")) return null
                if (line.startsWith("#EXT-X-MAP")) {
                    initial = attribute("URI", line)?.let(::resolve) ?: return null
                } else if (line.startsWith("#EXT-X-STREAM-INF")) {
                    nextIsVariant = true
                } else if (!line.startsWith("#")) {
                    val url = resolve(line) ?: return null
                    if (nextIsVariant) return Variant(url)
                    segments.add(url)
                }
            }
            if (segments.isEmpty()) return null
            initial?.let { return Fmp4(it, segments) }
            // MPEG-TS плеер из файла не сыграет
            if (segments.any { it.toHttpUrlOrNull()?.encodedPath?.lowercase()?.endsWith(".ts") == true }) return null
            return Mp3(segments)
        }

        /** `URI="…"` из строки тега. */
        private fun attribute(name: String, line: String): String? {
            val start = line.indexOf("$name=\"")
            if (start < 0) return null
            val rest = line.substring(start + name.length + 2)
            val end = rest.indexOf('"')
            return if (end < 0) null else rest.substring(0, end)
        }
    }
}
