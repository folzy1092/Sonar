package com.folzy.sonar.core.history

import android.util.Log
import com.folzy.sonar.core.model.SonarJson
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException

/**
 * JSON-файл со снимком для истории и журнала. Чтение — разом при создании хранилища; запись — на фоновом потоке
 * ([writer], один поток): подряд идущие правки склеиваются в последний снимок, файл пишется через временный и
 * переименование. Так же устроен `PlaylistStore`; на iPhone то же делает `data.write(to:, options: .atomic)`.
 */
internal class SnapshotFile<T : Any>(
    private val file: File,
    private val serializer: KSerializer<T>,
    private val writer: Executor = defaultWriter,
) {
    private val pending = AtomicReference<T?>(null)

    /** Снимок с диска; null — файла нет или он не разобрался (как `try?` на iPhone: начинаем с пустого). */
    fun read(): T? {
        if (!file.exists()) return null
        return try {
            SonarJson.decodeFromString(serializer, file.readText(Charsets.UTF_8))
        } catch (e: IOException) {
            warn("не прочиталось: ${e.message}")
            null
        } catch (e: SerializationException) {
            warn("не разобралось: ${e.message}")
            null
        }
    }

    fun write(snapshot: T) {
        pending.set(snapshot)
        writer.execute(::flush)
    }

    /** Размер файла, байт — для «Хранилища». */
    val bytes: Long get() = if (file.exists()) file.length() else 0

    fun delete() {
        pending.set(null)
        writer.execute { file.delete() }
    }

    private fun flush() {
        val snapshot = pending.getAndSet(null) ?: return
        try {
            writeAtomically(SonarJson.encodeToString(serializer, snapshot))
        } catch (e: IOException) {
            warn("не записалось: ${e.message}")
        } catch (e: SerializationException) {
            warn("не закодировалось: ${e.message}")
        }
    }

    private fun writeAtomically(text: String) {
        val dir = file.absoluteFile.parentFile
        dir?.mkdirs()
        val tmp = File(dir, file.name + ".tmp")
        tmp.writeText(text, Charsets.UTF_8)
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun warn(message: String) {
        // в JVM-тестах `Log` — заглушка без реализации
        try {
            Log.w(TAG, "${file.name}: $message")
        } catch (_: RuntimeException) {
            // без Android (JVM-тест) логировать некуда
        }
    }

    companion object {
        private const val TAG = "SnapshotFile"

        /** Один фоновый поток на историю и журнал: главный поток диск не трогает, записи идут по порядку. */
        val defaultWriter: Executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "history-writer").apply { isDaemon = true }
        }
    }
}
