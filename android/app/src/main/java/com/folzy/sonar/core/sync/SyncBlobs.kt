package com.folzy.sonar.core.sync

import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.at
import com.folzy.sonar.core.model.int
import com.folzy.sonar.core.model.string
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

// Докачка крупных значений (картинки профиля) — часть `SyncEngine.swift` (`fetchBlob`, `retrying`, `pruneParts`, `blobRef`,
// `sha256Hex`); на ПК — `fill_blob` / `download_blob` в `windows/src-tauri/src/sync.rs`. **Размер куска, число попыток и
// правила `.part` менять во всех местах: iOS (ios/Sonar/Core/Sync), Windows (windows/src-tauri/src/sync.rs), Android.**
// Заглушка `{"$blob": sha, "bytes": N}` приходит вместо значения (API.md §6, `blobs=1`); тело — `GET /sync/blob/<sha>`.

/** Заглушка `{"$blob": sha, "bytes": N}` вместо крупного значения; не заглушка — `null`. */
internal fun blobRefOf(change: SyncChange): SyncJournal.BlobRef? {
    if (change.value !is JsonObject) return null
    val sha = change.value.at("\$blob").string ?: return null
    val bytes = change.value.at("bytes").int ?: return null
    return SyncJournal.BlobRef(sha = sha, bytes = bytes, rev = change.rev)
}

internal fun sha256Hex(data: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

/** Значение из тела блоба; не JSON — `null`. */
internal fun parseBlobValue(data: ByteArray): JsonElement? = try {
    SonarJson.parseToJsonElement(data.decodeToString())
} catch (_: IllegalArgumentException) {
    null
}

/**
 * Запись файла целиком: во временный рядом (с `fsync` — иначе после сбоя питания переименованный файл может оказаться пустым)
 * и переименование — оборванная запись не оставляет полфайла.
 */
internal fun writeFileAtomically(file: File, bytes: ByteArray) {
    val dir = file.absoluteFile.parentFile
    dir?.mkdirs()
    val tmp = File(dir, file.name + ".tmp")
    FileOutputStream(tmp).use { out ->
        out.write(bytes)
        out.fd.sync()
    }
    try {
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}

/** Скачивание тела по заглушке куски за куском; недокачанное лежит в `<sha>.part`, поэтому обрыв не начинает заново. */
internal class BlobDownloader(
    private val dir: File,
    private val retryPauseMs: Long,
    private val warn: (String) -> Unit,
) {
    fun partFile(sha: String): File = File(dir, "$sha$PART_SUFFIX")

    fun discard(sha: String) {
        partFile(sha).delete()
    }

    /** Недокачанные куски, которых больше никто не ждёт (новая версия, смена стороны синка, выход), — прочь. */
    fun prune(wantedShas: Set<String>) {
        val wanted = wantedShas.map { "$it$PART_SUFFIX" }.toSet()
        val files = dir.listFiles() ?: return
        for (file in files) {
            if (file.extension == PART_EXTENSION && file.name !in wanted) file.delete()
        }
    }

    /**
     * Тело по заглушке: до [CHUNK] байт — одним запросом, больше — кусками `Range` по [CHUNK]. Каждый кусок — до [RETRIES]
     * попыток; накопленное лежит в `.part`, поэтому после обрыва докачка идёт с того же места.
     */
    suspend fun fetch(transport: SyncTransport, ref: SyncJournal.BlobRef): ByteArray {
        if (ref.bytes <= CHUNK) return retrying { transport.blobPart(ref.sha, null) }
        val part = partFile(ref.sha)
        val data = ByteArrayOutputStream()
        val saved = if (part.isFile) runCatching { part.readBytes() }.getOrDefault(ByteArray(0)) else ByteArray(0)
        if (saved.size <= ref.bytes) data.write(saved)
        while (data.size() < ref.bytes) {
            val from = data.size()
            val range = from until minOf(from + CHUNK, ref.bytes)
            val chunk = retrying { transport.blobPart(ref.sha, range) }
            // как `fill_blob` на ПК: кусок не той длины (прокси выбросил Range) — не дописываем
            if (chunk.size != range.last - range.first + 1) throw ApiError.badResponse
            data.write(chunk)
            savePart(part, data.toByteArray())
        }
        return data.toByteArray()
    }

    private fun savePart(part: File, bytes: ByteArray) {
        try {
            writeFileAtomically(part, bytes)
        } catch (error: IOException) {
            warn("синк: кусок картинки не записался: ${error.message}") // докачка пойдёт заново — не страшно
        }
    }

    /** До [RETRIES] попыток; 404 повторять незачем. */
    private suspend fun retrying(work: suspend () -> ByteArray): ByteArray {
        var last: Exception = ApiError.badResponse
        for (attempt in 0 until RETRIES) {
            if (attempt > 0) delay(retryPauseMs * attempt)
            try {
                return work()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if ((error as? ApiError)?.status == NOT_FOUND) throw error
                last = error
            }
        }
        throw last
    }

    companion object {
        /** Кусок тела за один запрос. */
        const val CHUNK = 12 * 1024
        const val RETRIES = 3

        /** Пауза между попытками растёт: 500, 1000 мс. */
        const val RETRY_PAUSE_MS = 500L
        const val NOT_FOUND = 404
        private const val PART_EXTENSION = "part"
        private const val PART_SUFFIX = ".part"
    }
}
