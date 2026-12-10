package com.folzy.sonar.core.remote

import com.folzy.sonar.core.downloads.DownloadStore
import com.folzy.sonar.core.model.Track
import java.io.File

// Куда ложатся файлы, забранные с ПК: в «Скачанное» (`DownloadStore.adopt`), как после обычной загрузки из сервиса.

class DownloadPCFileSink(private val store: DownloadStore) : PCFileSink {
    override fun isDownloaded(ref: String): Boolean = store.isDownloaded(ref)

    override fun isQueued(ref: String): Boolean = store.isQueued(ref)

    override suspend fun adopt(track: Track, part: File, mime: String, quality: String) = store.adopt(track, part, mime, quality)
}
