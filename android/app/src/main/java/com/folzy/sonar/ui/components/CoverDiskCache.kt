package com.folzy.sonar.ui.components

import coil3.disk.DiskCache
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import okio.FileSystem
import okio.Path

internal object CoverLimits {
    const val KEY = "storage.covers_limit_mb"
    const val DEFAULT = 256
    val choices = listOf(128, 256, 512, 1024)
    fun checked(value: Int?) = value?.takeIf { it in choices } ?: DEFAULT
    fun bytes(value: Int) = checked(value) * 1_048_576L
}

/**
 * У Coil размер задаётся при создании DiskCache. Сохраняем один ImageLoader и его память.
 * Перечитываем тот же журнал только после закрытия всех открытых читателей и редакторов.
 * Смена лимита и очистка выполняются с IO, вне композиции.
 */
internal class CoverDiskCache(override val directory: Path, capacity: Long) : DiskCache {
    private val lock = Any()
    private val active = MutableStateFlow(0)
    private fun build(limit: Long) = DiskCache.Builder().directory(directory).maxSizeBytes(limit).build()
    private var disk = build(capacity)
    override val fileSystem: FileSystem get() = FileSystem.SYSTEM
    override val size get() = synchronized(lock) { disk.size }
    override val maxSize get() = synchronized(lock) { disk.maxSize }
    override fun remove(key: String) = synchronized(lock) { disk.remove(key) }
    override fun clear() = synchronized(lock) { disk.clear() }
    override fun shutdown() = synchronized(lock) { disk.shutdown() }

    suspend fun resize(limit: Long) {
        require(limit > 0)
        while (true) {
            active.first { it == 0 }
            synchronized(lock) {
                if (active.value == 0) {
                    if (disk.maxSize != limit) {
                        disk.shutdown()
                        disk = build(limit)
                    }
                    // При открытии старого журнала Coil откладывает вытеснение до следующей записи.
                    // Закрытие уже прочитанного журнала запускает штатное LRU сразу.
                    if (disk.size > limit) {
                        disk.shutdown()
                        disk = build(limit)
                    }
                    return
                }
            }
        }
    }

    override fun openSnapshot(key: String): DiskCache.Snapshot? = synchronized(lock) { disk.openSnapshot(key)?.let { Reader(it) } }
    override fun openEditor(key: String): DiskCache.Editor? = synchronized(lock) { disk.openEditor(key)?.let { Writer(it) } }

    private inner class Lease {
        private val finished = AtomicBoolean(false)
        init { active.value++ }
        fun <T> finish(action: () -> T): T? = synchronized(lock) {
            if (!finished.compareAndSet(false, true)) return null
            try { action() } finally { active.value-- }
        }
    }

    private inner class Reader(val delegate: DiskCache.Snapshot) : DiskCache.Snapshot by delegate {
        private val lease = Lease()
        override fun close() { lease.finish { delegate.close() } }
        override fun closeAndOpenEditor(): DiskCache.Editor? = lease.finish {
            delegate.closeAndOpenEditor()?.let { Writer(it) }
        }
    }

    private inner class Writer(val delegate: DiskCache.Editor) : DiskCache.Editor by delegate {
        private val lease = Lease()
        override fun commit() { lease.finish { delegate.commit() } }
        override fun abort() { lease.finish { delegate.abort() } }
        override fun commitAndOpenSnapshot(): DiskCache.Snapshot? = lease.finish {
            delegate.commitAndOpenSnapshot()?.let { Reader(it) }
        }
    }
}
