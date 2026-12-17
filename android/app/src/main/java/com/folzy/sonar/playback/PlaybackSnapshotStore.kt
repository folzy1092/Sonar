package com.folzy.sonar.playback

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

// Файлы снимка очереди (docs/RELIABILITY_7.md п.7): `<root>/<sha256(аккаунт)>/` — две ячейки `cur.json` (последний) и `prev.json`
// (предыдущий) и счётчик попыток восстановления `attempts`. Ячейка — три части: `<sha256>\n<seq>\n<тело>`, сумма считается по
// всему после первой строки. Запись атомарна: временный файл → fsync → переименование. Порт `windows/src-tauri/src/store/snapshot.rs`.
// Все операции — под одним замком; звать с фонового потока, не с главного (диск).

/** Файлы снимков по аккаунтам. [onError] — в журнал: сбой диска плеер не роняет, но и молча не глотаем. */
class PlaybackSnapshotStore(
    private val root: File,
    private val onError: (String) -> Unit = {},
) {
    private val lock = Any()

    private class Slot(val seq: Long, val body: String)

    /**
     * Записать [body] как новый `cur` аккаунта [account]; прежний `cur` уходит в `prev`. `false` — запись запоздала ([seq] не
     * больше лежащего в `cur`), слишком велика или не дошла до диска; ничего не менялось.
     */
    fun save(account: String, seq: Long, body: String): Boolean = synchronized(lock) {
        checkAccount(account)
        if (seq < 0 || body.toByteArray(Charsets.UTF_8).size > MAX_BODY_BYTES) return false
        val dir = dirOf(account)
        val cur = File(dir, CUR)
        val curSlot = readSlot(cur)
        if (curSlot != null && seq <= curSlot.seq) return false
        try {
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("нет каталога ${dir.name}")
            val tmp = File(dir, "$CUR.tmp")
            writeSynced(tmp, encode(seq, body))
            // битый `cur` в `prev` не кладём: прежний валидный `prev` дороже
            if (curSlot != null) rename(cur, File(dir, PREV))
            rename(tmp, cur)
            true
        } catch (e: IOException) {
            onError("снимок очереди: запись не удалась (${e.javaClass.simpleName})")
            false
        }
    }

    /** Есть ли у аккаунта хоть одна ячейка (дешёвая проверка файлов, без чтения): нужно ли поднимать сервис ради восстановления. */
    fun hasSnapshot(account: String): Boolean = synchronized(lock) {
        checkAccount(account)
        val dir = dirOf(account)
        File(dir, CUR).isFile || File(dir, PREV).isFile
    }

    /** Номер лежащего `cur` (битый или пустой — null): после отказа записи сервис берёт отсюда номер, с которого писать дальше. */
    fun currentSeq(account: String): Long? = synchronized(lock) {
        checkAccount(account)
        readSlot(File(dirOf(account), CUR))?.seq
    }

    /**
     * Обе ячейки (с битой суммой — null) и счётчик попыток. Счётчик за этот же вызов растёт на 1, а в ответе — значение ДО
     * увеличения. Аккаунта без файлов нет — счётчик не заводим.
     */
    fun load(account: String): SnapshotLoad = synchronized(lock) {
        checkAccount(account)
        val dir = dirOf(account)
        if (!dir.isDirectory) return SnapshotLoad(null, null, null, 0)
        val cur = readSlot(File(dir, CUR))
        val prev = readSlot(File(dir, PREV))
        val attempts = readAttempts(dir)
        try {
            writeAtomic(File(dir, ATTEMPTS), (attempts + 1).toString())
        } catch (e: IOException) {
            onError("снимок очереди: счётчик попыток не записан (${e.javaClass.simpleName})")
        }
        SnapshotLoad(cur?.body, prev?.body, cur?.seq, attempts)
    }

    /** Восстановление прошло — счётчик попыток с нуля. */
    fun restored(account: String) = synchronized(lock) {
        checkAccount(account)
        val file = File(dirOf(account), ATTEMPTS)
        if (file.exists() && !file.delete()) onError("снимок очереди: счётчик попыток не сброшен")
    }

    /** Снимки и счётчик одного аккаунта. */
    fun clear(account: String) = synchronized(lock) {
        checkAccount(account)
        if (dirOf(account).exists() && !dirOf(account).deleteRecursively()) onError("снимок очереди: каталог не очищен")
    }

    /** Снимки всех аккаунтов (выход из аккаунта: очередь не должна достаться следующему). */
    fun clearAll() = synchronized(lock) {
        if (root.exists() && !root.deleteRecursively()) onError("снимок очереди: каталог не очищен")
    }

    private fun dirOf(account: String) = File(root, sha256(account.toByteArray(Charsets.UTF_8)))

    private fun checkAccount(account: String) {
        require(account.isNotEmpty() && account.length <= MAX_ACCOUNT_LEN) { "аккаунт снимка пустой или длиннее $MAX_ACCOUNT_LEN знаков" }
    }

    private fun encode(seq: Long, body: String): String {
        val tail = "$seq\n$body"
        return sha256(tail.toByteArray(Charsets.UTF_8)) + "\n" + tail
    }

    /** Ячейка с верной суммой; нет файла, обрезан, сумма не сошлась — null. */
    private fun readSlot(file: File): Slot? {
        if (!file.isFile) return null
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (e: IOException) {
            onError("снимок очереди: ${file.name} не прочитан (${e.javaClass.simpleName})")
            return null
        }
        val firstBreak = text.indexOf('\n')
        if (firstBreak < 0) return null
        val tail = text.substring(firstBreak + 1)
        if (sha256(tail.toByteArray(Charsets.UTF_8)) != text.substring(0, firstBreak)) {
            onError("снимок очереди: ${file.name} — сумма не сошлась, ячейка пропущена")
            return null
        }
        val secondBreak = tail.indexOf('\n')
        if (secondBreak < 0) return null
        val seq = tail.substring(0, secondBreak).toLongOrNull() ?: return null
        return Slot(seq, tail.substring(secondBreak + 1))
    }

    private fun readAttempts(dir: File): Int {
        val file = File(dir, ATTEMPTS)
        if (!file.isFile) return 0
        return try {
            file.readText(Charsets.UTF_8).trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
        } catch (e: IOException) {
            0
        }
    }

    private fun writeAtomic(target: File, text: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        writeSynced(tmp, text)
        rename(tmp, target)
    }

    private fun writeSynced(file: File, text: String) {
        FileOutputStream(file).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
    }

    private fun rename(from: File, to: File) {
        if (!from.renameTo(to)) throw IOException("не переименован ${from.name}")
    }

    companion object {
        /** Больше тело снимка не принимаем. */
        const val MAX_BODY_BYTES = 4 * 1024 * 1024
        const val MAX_ACCOUNT_LEN = 128
        private const val CUR = "cur.json"
        private const val PREV = "prev.json"
        private const val ATTEMPTS = "attempts"

        private fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
