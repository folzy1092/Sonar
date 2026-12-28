package com.folzy.sonar.playback

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.folzy.sonar.core.storage.TrackCache

/** Дублирует только реально прочитанные байты. Никаких запросов, дозагрузок и переоткрытия потока. */
@UnstableApi
internal class CachePlaybackSource(
    private val upstream: DataSource,
    private val cache: TrackCache,
) : DataSource by upstream {
    private var capture: TrackCache.Capture? = null

    override fun open(dataSpec: DataSpec): Long {
        val size = upstream.open(dataSpec)
        val key = dataSpec.key
        if (key != null && dataSpec.position == 0L && dataSpec.length == -1L && size > 0) {
            capture = runCatching { cache.open(key, size, upstream.responseHeaders) }.getOrNull()
        }
        return size
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = upstream.read(buffer, offset, length)
        if (count > 0) capture?.write(buffer, offset, count)
        return count
    }

    override fun close() {
        try {
            capture?.close()
            capture = null
        } finally {
            upstream.close()
        }
    }
}
