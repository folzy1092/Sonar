package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.StreamSource
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

// Склеенные файлы HLS SoundCloud для сведения (docs/BLEND.md §13) — порт `ios/Sonar/Playback/BlendStitchCache.swift`;
// менять в обоих местах (на ПК файл всегда свой — `blend.rs`). Дек со сведением играет склеенный файл, а не поток:
// тогда в переходе слышны фильтры, эхо и свап баса, а не одна громкость. Файл появляется при анализе трека
// (`BlendAnalysisStore` склеивает его всё равно) и остаётся здесь, а не стирается; повторный анализ и игра берут его
// отсюда. Лежит в `cacheDir/blend_stitch/` (в бэкап не идёт, система может почистить сама), вытесняется по размеру —
// давно не игравшие первыми.

/** Файл в кэше: имя без расширения — из ref, [used] — когда последний раз брали (мс). */
data class BlendStitchEntry(val stem: String, val file: File, val bytes: Long, val used: Long)

object BlendStitchPlan {
    /** Сколько держим склеенного: ~50 треков по 8 МБ. */
    const val LIMIT_BYTES: Long = 400L * 1024 * 1024

    /** Что удалить, чтобы влезть в предел: давно не брали — первыми; [protect] (только что положенный) не трогаем. */
    fun evict(entries: List<BlendStitchEntry>, limit: Long = LIMIT_BYTES, protect: Set<String> = emptySet()): List<BlendStitchEntry> {
        var total = entries.sumOf { it.bytes }
        if (total <= limit) return emptyList()
        val out = ArrayList<BlendStitchEntry>()
        for (entry in entries.sortedBy { it.used }) {
            if (entry.stem in protect) continue
            if (total <= limit) break
            out.add(entry)
            total -= entry.bytes
        }
        return out
    }

    /**
     * Чем грузить дек вместо потока: склеенный файл — только со сведением, только SoundCloud и не на повторе
     * со свежей ссылкой ([fresh] — файл не открылся, берём поток). Нет файла — null, играет поток (только громкость).
     */
    fun source(ref: String, blendOn: Boolean, fresh: Boolean, stitched: File?): StreamSource.File? {
        if (!blendOn || fresh || stitched == null || ServiceRegistry.serviceOf(ref) != ServiceID.Sc) return null
        return StreamSource.File(stitched.toURI().toString(), label(stitched))
    }

    /** Плашка качества по расширению — без слов, переводить нечего. */
    fun label(file: File): String =
        when (file.extension.lowercase()) {
            "m4a" -> "AAC"
            "flac" -> "FLAC"
            else -> "MP3"
        }

    /**
     * Склеивать ли трек заранее, если анализ уже есть, а файла нет (анализ считали до этого кэша или файл
     * вытеснили): это лишняя загрузка, поэтому — по правилу «Только по Wi‑Fi» и не в офлайне.
     */
    fun shouldPrefetch(
        ref: String,
        durationMs: Int,
        offline: Boolean,
        mayDownload: Boolean,
        hasFile: Boolean,
        attempted: Boolean,
    ): Boolean =
        ServiceRegistry.serviceOf(ref) == ServiceID.Sc && !offline && mayDownload && !hasFile && !attempted &&
            !BlendAnalysisFiles.isTooLong(durationMs)
}

/** Файлы на диске. Своего состояния нет (только файловая система) — можно звать из любого потока. */
class BlendStitchCache(val directory: File, val limit: Long = BlendStitchPlan.LIMIT_BYTES) {
    /** Склеенный файл трека; [touch] — отметить, что взяли (для вытеснения). */
    fun localFile(ref: String, touch: Boolean = false): File? {
        val stem = BlendAnalysisFiles.stem(ref)
        val found = entries().firstOrNull { it.stem == stem } ?: return null
        if (touch) mark(found.file)
        return found.file
    }

    /** Положить склеенный файл (переносом) и вытеснить лишнее. Возвращает новое место файла. */
    @Throws(IOException::class)
    fun put(ref: String, file: File): File = synchronized(StitchReaders) {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("нет папки ${directory.path}")
        val stem = BlendAnalysisFiles.stem(ref)
        for (old in entries()) if (old.stem == stem) old.file.delete()
        val ext = file.extension.ifEmpty { "mp3" }
        val target = File(directory, "$stem.$ext")
        move(file, target)
        mark(target)
        for (entry in BlendStitchPlan.evict(entries(), limit, protect = StitchReaders.active() + stem)) entry.file.delete()
        target
    }

    fun remove(ref: String) {
        val stem = BlendAnalysisFiles.stem(ref)
        for (entry in entries()) if (entry.stem == stem) entry.file.delete()
    }

    val totalBytes: Long get() = entries().sumOf { it.bytes }

    fun clear() {
        directory.deleteRecursively()
    }

    fun entries(): List<BlendStitchEntry> =
        directory.listFiles().orEmpty().filter { it.isFile }.map {
            BlendStitchEntry(stem = it.nameWithoutExtension, file = it, bytes = it.length(), used = it.lastModified())
        }

    private fun mark(file: File) {
        file.setLastModified(System.currentTimeMillis())
    }

    /** Перенос; на другой файловой системе `rename` не сработает — копия и удаление. */
    private fun move(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: IOException) {
            Files.copy(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
            from.delete()
        }
    }
}
