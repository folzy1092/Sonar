package com.folzy.sonar.core.remote

import com.folzy.sonar.core.downloads.DownloadStore
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

// «Забрать скачанное с ПК»: что скачано на ПК и чего нет на телефоне — по Wi‑Fi через связь пульта, по одному файлу кусками.
// Оборвалось — следующий раз докачиваем с размера своего `.part`. Готовый файл ложится в «Скачанное» и играет без сети, как
// скачанный из сервиса. Порт `ios/Sonar/Core/Remote/PCFileTransfer.swift`.
//
// Защита от ПК, которому нельзя верить: размер файла и каждого куска сверяется с обещанным; файл, который не сошёлся,
// стирается вместе с отпечатком (а не докачивается дальше); имя `.part` строится из `ref` только из букв, цифр, «-» и «_»
// (`DownloadStore.fileName`) и проверяется, что лежит прямо в своей папке, — выйти из неё через `..` или `/` нельзя.
// Оборванное сетью (не искажённое) `.part` остаётся для докачки.
//
// Офлайн-режим: связь с ПК не идёт через `Http.client`, поэтому флаг проверяем сами — перед стартом и перед каждым файлом.

/** Куда класть готовое и что там уже есть: в жизни — `DownloadStore`, в тестах — подделка. */
interface PCFileSink {
    fun isDownloaded(ref: String): Boolean

    fun isQueued(ref: String): Boolean

    /** Принять готовый [part] (его перемещают, не копируют) как скачанный [track]. */
    suspend fun adopt(track: Track, part: File, mime: String, quality: String)
}

data class PCTransferState(
    val running: Boolean = false,
    /** Сколько файлов уже забрали / сколько надо в этом заходе. */
    val done: Int = 0,
    val total: Int = 0,
    /** 0…1 — текущий файл. */
    val fileProgress: Double = 0.0,
    /** Текст по-русски, уже переведённый `t()`. */
    val lastError: String? = null,
    /** Итог прошлого захода: сколько забрали (`null` — ещё не забирали). */
    val lastCount: Int? = null,
)

class PCFileTransfer(
    private val sink: PCFileSink,
    /** Папка для `.part`: кэш приложения, а не tmp — систему чистят слишком охотно, и докачка теряла бы смысл. */
    private val parts: File,
    private val isOffline: () -> Boolean = { OfflineFlag.isOn },
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val stateFlow = MutableStateFlow(PCTransferState())
    val state: StateFlow<PCTransferState> = stateFlow.asStateFlow()

    /** Передача занята: флаг ставится атомарно и сразу (до запуска корутины), поэтому два нажатия подряд — одна передача. */
    private val claimed = AtomicBoolean(false)

    /**
     * Занять передачу: `true` — теперь она наша и обязана закончиться [runClaimed] (или [release], если источник собрать
     * не вышло); `false` — уже идёт. `state.running` включается сразу.
     */
    fun claim(): Boolean {
        if (!claimed.compareAndSet(false, true)) return false
        stateFlow.value = PCTransferState(running = true, lastCount = stateFlow.value.lastCount)
        return true
    }

    /** Отдать занятую [claim] передачу, не запускав её. */
    fun release() {
        stateFlow.update { it.copy(running = false) }
        claimed.set(false)
    }

    /**
     * Забрать с ПК [source]; связь закрывается в конце. Идёт уже один заход — второй не начинаем (источник закрываем: он наш).
     * Ошибки — в `state.lastError`, не исключением; отмена корутины проходит наружу.
     */
    suspend fun run(source: PCFileSource) {
        if (!claim()) {
            source.close()
            return
        }
        runClaimed(source)
    }

    /** Забрать с ПК [source] после успешного [claim]; в конце передача освобождается, связь закрывается. */
    suspend fun runClaimed(source: PCFileSource) {
        try {
            if (isOffline()) {
                stateFlow.update { it.copy(running = false, lastError = t(RemoteSyncError.Refused("offline").message!!)) }
                return
            }
            try {
                transfer(source)
            } catch (cancel: CancellationException) {
                stateFlow.update { it.copy(running = false) }
                throw cancel
            } catch (error: Exception) {
                val text = if (error is RemoteSyncError) t(error.message!!) else (error.message ?: error.javaClass.simpleName)
                stateFlow.update { it.copy(lastError = text) }
            }
            stateFlow.update { it.copy(running = false) }
        } finally {
            claimed.set(false)
            source.close()
        }
    }

    private suspend fun transfer(source: PCFileSource) {
        val todo = missing(source)
        stateFlow.update { it.copy(total = todo.size) }
        for (file in todo) {
            if (isOffline()) throw RemoteSyncError.Refused("offline")
            try {
                fetch(file, source)
                stateFlow.update { it.copy(done = it.done + 1) }
            } catch (error: RemoteSyncError.Refused) {
                if (error.code != "not_found") throw error
                stateFlow.update { it.copy(total = it.total - 1) } // на ПК файл успели удалить — не ошибка
            }
            stateFlow.update { it.copy(fileProgress = 0.0) }
        }
        stateFlow.update { it.copy(lastCount = it.done) }
    }

    /** Всё скачанное на ПК, кроме того, что уже есть на телефоне или стоит в очереди «Скачать». */
    private suspend fun missing(source: PCFileSource): List<PCFile> {
        val all = mutableListOf<PCFile>()
        var from = 0
        for (page in 0 until MAX_PAGES) {
            val reply = source.fileList(from)
            all += reply.files
            val next = reply.next
            if (next == null || next <= from) break
            from = next
        }
        return filter(all)
    }

    private fun filter(all: List<PCFile>): List<PCFile> {
        val seen = HashSet<String>()
        return all.filter {
            it.size in 0..MAX_FILE_BYTES && it.ref.length in 1..MAX_REF && it.track.ref == it.ref &&
                seen.add(it.ref) && !sink.isDownloaded(it.ref) && !sink.isQueued(it.ref)
        }
    }

    /** Один файл: дописываем `.part` с его размера и кладём в «Скачанное». */
    private suspend fun fetch(file: PCFile, source: PCFileSource) {
        val part = partFile(file.ref)
        val mime = try {
            download(file, part, source)
        } catch (error: RemoteSyncError.BadReply) {
            discard(part) // ПК прислал не то, что обещал: такой хвост докачивать нельзя
            throw error
        }
        sink.adopt(file.track, part, mime, t("С ПК"))
        withContext(io) { printFile(part).delete() }
    }

    /**
     * Кусками с размера `.part`, сверяя отступ каждого куска; файл на ПК сменился (другой размер или время изменения) — заново.
     * Рядом с `.part` лежит отпечаток версии (`.print`): не совпал с нынешним — `.part` от другой версии файла, докачивать его
     * нельзя. Возвращает MIME последнего куска.
     */
    private suspend fun download(file: PCFile, part: File, source: PCFileSource): String {
        var expected = file.size
        var stamp = file.stamp
        var offset = withContext(io) { prepare(part, expected, stamp) }
        var mime = file.mime
        var restarts = 0
        while (true) {
            val chunk = source.fileChunk(file.ref, offset)
            if (chunk.ref != file.ref || chunk.offset != offset) throw RemoteSyncError.BadReply
            if (chunk.size != expected || (chunk.stamp != null && chunk.stamp != stamp)) {
                if (restarts >= MAX_RESTARTS || chunk.size !in 0..MAX_FILE_BYTES) throw RemoteSyncError.BadReply
                restarts += 1
                offset = 0
                expected = chunk.size
                stamp = chunk.stamp
                withContext(io) { prepare(part, expected, stamp, restart = true) }
                continue
            }
            // кусок не должен вылезать за обещанный размер: иначе ПК раздувает файл на нашем диске
            if (offset + chunk.data.size > expected) throw RemoteSyncError.BadReply
            withContext(io) { append(part, offset, chunk.data) }
            offset += chunk.data.size
            mime = chunk.mime
            val progress = if (expected > 0) minOf(1.0, offset.toDouble() / expected) else 1.0
            stateFlow.update { it.copy(fileProgress = progress) }
            if (chunk.done) break
            if (chunk.data.isEmpty() || offset >= expected) throw RemoteSyncError.BadReply
        }
        if (offset != expected) throw RemoteSyncError.BadReply
        return mime
    }

    /** Имя `.part` из `ref`, строго внутри [parts]. */
    private fun partFile(ref: String): File {
        parts.mkdirs()
        val part = File(parts, DownloadStore.fileName(ref, "part"))
        if (part.canonicalFile.parentFile != parts.canonicalFile) throw RemoteSyncError.BadReply
        return part
    }

    /** С какого байта продолжать; не та версия файла или лишнее — с нуля. Пишет отпечаток. */
    private fun prepare(part: File, size: Long, stamp: Long?, restart: Boolean = false): Long {
        val print = fingerprint(size, stamp)
        val have = if (part.exists()) part.length() else 0L
        val offset = if (restart || have > size || readPrint(part) != print) 0L else have
        printFile(part).writeText(print)
        RandomAccessFile(part, "rw").use { it.setLength(offset) }
        return offset
    }

    private fun append(part: File, offset: Long, data: ByteArray) {
        RandomAccessFile(part, "rw").use {
            it.seek(offset)
            it.write(data)
        }
    }

    private suspend fun discard(part: File) = withContext(io) {
        part.delete()
        printFile(part).delete()
    }

    private fun readPrint(part: File): String? = try {
        printFile(part).takeIf { it.exists() }?.readText()
    } catch (_: IOException) {
        null
    }

    companion object {
        /** Страниц `file_list` за раз — защита от ПК, который вечно отвечает `next`. */
        const val MAX_PAGES = 200

        /** Сколько раз файл может смениться на ПК посреди переноса, прежде чем бросим. */
        const val MAX_RESTARTS = 1

        /** Больше трека не бывает: ПК, который обещает больше, — сломан, такой файл не берём. */
        const val MAX_FILE_BYTES: Long = 2L shl 30

        /** `ref` длиннее — не наш (имя файла из него не влезет в файловую систему). */
        private const val MAX_REF = 200

        fun printFile(part: File): File = File(part.path + ".print")

        /** Отпечаток версии файла на ПК: размер и время изменения (`-` — старый ПК времени не шлёт). */
        fun fingerprint(size: Long, stamp: Long?): String = "$size:${stamp?.toString() ?: "-"}"
    }
}
