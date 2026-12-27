package com.folzy.sonar.features.offline

import java.io.File
import java.nio.file.Files

/** Порядок чтения совпадает с плеером. Проверка выполняется на IO при открытии меню. */
internal enum class StoredAudio {
    Downloaded, Temporary, Prepared, Online;

    companion object {
        fun status(downloaded: File?, temporary: () -> File?, prepared: () -> File?): StoredAudio = when {
            readable(downloaded) -> Downloaded
            readable(temporary()) -> Temporary
            readable(prepared()) -> Prepared
            else -> Online
        }

        private fun readable(file: File?): Boolean {
            if (file == null || file.name.endsWith(".part", true) || file.name.endsWith(".part.seg", true)) return false
            return runCatching {
                file.isFile && !Files.isSymbolicLink(file.toPath()) && file.canRead() && file.inputStream().use { it.read() >= 0 }
            }.getOrDefault(false)
        }
    }
}
