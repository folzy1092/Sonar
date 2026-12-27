package com.folzy.sonar.playback.blend

import android.system.Os
import android.system.OsConstants
import java.io.File

/** Общая защита для кэша дек и кэша анализатора. Долгие операции чтения идут без монитора. */
internal object StitchReaders {
    private val counters = mutableMapOf<String, Int>()

    @Synchronized fun active(): Set<String> = counters.keys.toSet()

    suspend fun <T> reading(ref: String, block: suspend () -> T): T {
        val stem = BlendAnalysisFiles.stem(ref)
        synchronized(this) { counters[stem] = (counters[stem] ?: 0) + 1 }
        try {
            return block()
        } finally {
            synchronized(this) {
                val left = counters.getValue(stem) - 1
                if (left == 0) counters.remove(stem) else counters[stem] = left
            }
        }
    }
}

/** Размер звука, без индексов, изображений и временных частей. Запись с несколькими именами
 * относится к самой долговечной категории. Для очистки доступны лишь готовые склейки. */
internal class AudioStorage(
    private val downloads: File,
    private val wave: File,
    private val stitches: File,
    private val protectedRefs: () -> Set<String>,
    private val inspect: (File) -> Node? = ::node,
) {
    data class Node(val device: Long, val inode: Long, val links: Long, val bytes: Long, val modified: Long)
    data class Snapshot(
        val downloadedBytes: Long,
        val waveBytes: Long,
        val blendBytes: Long,
        val candidates: Map<File, Node>,
    ) {
        val bytes = downloadedBytes + waveBytes + blendBytes
        val available = candidates.values.distinctBy { it.device to it.inode }.sumOf { it.bytes }
    }

    private fun protectedStems() = protectedRefs().mapTo(mutableSetOf(), BlendAnalysisFiles::stem) + StitchReaders.active()

    fun snapshot(): Snapshot {
        val sizes = LongArray(3)
        val seen = hashSetOf<Pair<Long, Long>>()
        val candidates = mutableMapOf<File, Node>()
        val busy = protectedStems()
        for ((group, dir) in listOf(downloads, wave, stitches).withIndex()) {
            if (java.nio.file.Files.isSymbolicLink(dir.toPath())) continue
            for (file in dir.listFiles().orEmpty()) {
                if (file.extension.lowercase() !in AUDIO) continue
                val data = inspect(file) ?: continue
                if (data.bytes <= 0) continue
                if (seen.add(data.device to data.inode)) sizes[group] += data.bytes
                // Любая жёсткая ссылка может быть скачанным треком или принадлежать другому читателю.
                if (group == 2 && data.links == 1L && file.nameWithoutExtension !in busy) candidates[file] = data
            }
        }
        return Snapshot(sizes[0], sizes[1], sizes[2], candidates)
    }

    /** Подтверждение действует только на показанные файлы. Повторная проверка после закрытия диалога.
     * null — список изменился, ноль — ни одного файла удалить не удалось. */
    fun clear(approved: Snapshot, valid: () -> Boolean): Long? {
        if (!valid() || snapshot().candidates != approved.candidates) return null
        var removed = 0L
        for ((file, before) in approved.candidates) {
            synchronized(StitchReaders) {
                if (!valid() || file.parentFile != stitches || file.nameWithoutExtension in protectedStems() ||
                    java.nio.file.Files.isSymbolicLink(stitches.toPath()) || inspect(file) != before
                ) return if (removed > 0) removed else null
                if (file.delete()) removed += before.bytes
            }
        }
        return removed
    }

    companion object {
        private val AUDIO = setOf("mp3", "aac", "m4a", "flac", "ogg", "opus", "webm", "mp4", "wav")
        private fun node(file: File): Node? = try {
            val stat = Os.lstat(file.path)
            if (!OsConstants.S_ISREG(stat.st_mode)) null
            else Node(stat.st_dev, stat.st_ino, stat.st_nlink, stat.st_size, file.lastModified())
        } catch (_: android.system.ErrnoException) {
            null
        }
    }
}
