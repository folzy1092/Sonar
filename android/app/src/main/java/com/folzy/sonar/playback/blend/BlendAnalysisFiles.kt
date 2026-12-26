package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendAnalyzeQueue
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.StreamSource
import java.io.File
import java.net.URI

// Файлы анализа сведения (docs/BLEND.md §4.1, §13) — порт `BlendAnalysisFiles`, `BlendAnalysisFetch` и
// `BlendAnalysisError` из `ios/Sonar/Playback/BlendAnalysisStore.swift` ↔ таблица `blend_analysis` в
// `windows/src-tauri/src/blend.rs`; менять во всех местах. Готовый анализ — JSON по треку в `filesDir/blend/analysis/`
// (формат — `BlendAnalysis.toJson` / `fromJson`, тот же, что на ПК и iPhone).

/**
 * Почему анализа нет. Текст исключения — имя случая как на iPhone: `BlendAnalyzeQueue.failure` хранит его, а
 * `BlendView.failureText` по нему выбирает подпись.
 */
enum class BlendAnalysisError(val raw: String) {
    NO_TRACK(BlendAnalyzeQueue.NO_TRACK_FAILURE),
    HLS("hls"),
    OFFLINE("offline"),
    TOO_BIG("tooBig"),
    TOO_LONG("tooLong"),
    DECODE("decode"),
}

class BlendAnalysisException(val error: BlendAnalysisError) : Exception(error.raw)

/** Откуда брать звук для анализа, если своего файла нет. */
sealed interface BlendAnalysisFetch {
    /** Файл уже на телефоне. */
    data class Local(val file: File) : BlendAnalysisFetch

    /** Прямая ссылка — скачать как есть. */
    data class Direct(val url: String) : BlendAnalysisFetch

    /** HLS SoundCloud — склеить куски в файл (`MusicCore.downloadSource` + `HttpFileDownloader`). */
    data object Stitch : BlendAnalysisFetch

    /** HLS, который склеить нечем. */
    data object Unsupported : BlendAnalysisFetch

    companion object {
        fun of(source: StreamSource, ref: String): BlendAnalysisFetch =
            when (source) {
                is StreamSource.File -> localFile(source.url)?.let(::Local) ?: Direct(source.url)
                is StreamSource.Hls -> if (ServiceRegistry.serviceOf(ref) == ServiceID.Sc) Stitch else Unsupported
            }

        /** `file:` — свой файл на телефоне (так плеер отдаёт локальное аудио), остальное — сеть. */
        private fun localFile(url: String): File? {
            if (!url.startsWith("file:", ignoreCase = true)) return null
            return try {
                File(URI(url))
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: java.net.URISyntaxException) {
                null
            }
        }
    }
}

object BlendAnalysisFiles {
    /** Больше не качаем: длинный микс или битая ссылка. */
    const val MAX_DOWNLOAD_BYTES: Long = 60L * 1024 * 1024

    /** Длиннее не анализируем: микс на час — это сотни МБ отсчётов в памяти телефона. */
    const val MAX_DURATION_MS: Int = 20 * 60 * 1000

    private const val EXTENSION = ".json"
    const val DIRECTORY = "blend/analysis"

    fun isTooLong(durationMs: Int): Boolean = durationMs > MAX_DURATION_MS

    fun directory(filesDir: File): File = File(filesDir, DIRECTORY)

    /** Имя файла из ref: латиница, цифры и `-` как есть, остальное — `_<код>`, чтобы `sc:1` и `sc_1` не совпали. */
    fun name(ref: String): String {
        val out = StringBuilder()
        ref.codePoints().forEach { code ->
            val ascii = code < ASCII_LIMIT
            val plain = ascii && (code.toChar().isLetterOrDigit() || code == '-'.code)
            if (plain) out.append(code.toChar()) else out.append('_').append(Integer.toHexString(code))
        }
        return out.append(EXTENSION).toString()
    }

    /** Имя без расширения — общее у файла анализа и склеенного файла (`BlendStitchCache`). */
    fun stem(ref: String): String = name(ref).dropLast(EXTENSION.length)

    /** Что нашлось из [refs]; битый файл и чужой ref внутри — как «нет». */
    fun read(refs: List<String>, dir: File): Map<String, BlendAnalysis> {
        val found = HashMap<String, BlendAnalysis>()
        for (ref in refs) {
            val text = try {
                File(dir, name(ref)).readText()
            } catch (_: java.io.IOException) {
                continue
            }
            val analysis = BlendAnalysis.fromJson(text) ?: continue
            if (analysis.ref == ref) found[ref] = analysis
        }
        return found
    }

    /** Записать целиком (через временный файл, чтобы недописанного JSON не осталось). */
    fun write(analysis: BlendAnalysis, dir: File): Boolean {
        if (!analysis.validFor(analysis.ref)) return false
        return try {
            dir.mkdirs()
            val target = File(dir, name(analysis.ref))
            val temp = File.createTempFile("analysis-", ".tmp", dir)
            try {
                temp.writeText(analysis.toJson())
                temp.renameTo(target)
            } finally {
                temp.delete()
            }
        } catch (_: java.io.IOException) {
            false
        }
    }

    /** Стереть все анализы (Хранилище → «Сведение»). */
    fun clear(dir: File) {
        dir.deleteRecursively()
    }

    private const val ASCII_LIMIT = 128
}
