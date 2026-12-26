package com.folzy.sonar.playback

import com.folzy.sonar.core.account.AccountSwitch
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.Executors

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
        // Если процесс умер после cur → prev, именно prev задаёт нижнюю границу номера.
        val last = curSlot ?: readSlot(File(dir, PREV))
        if (last != null && seq <= last.seq) return false
        try {
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("нет каталога ${dir.name}")
            val tmp = File(dir, "$CUR.tmp")
            writeSynced(tmp, encode(seq, body))
            // битый `cur` в `prev` не кладём: прежний валидный `prev` дороже
            if (curSlot != null) rename(cur, File(dir, PREV))
            rename(tmp, cur)
            val staged = File(dir, FROM_LOCAL)
            if (staged.isDirectory && !staged.deleteRecursively()) onError("снимок очереди: не удалён остаток переноса")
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
        File(dir, CUR).isFile || File(dir, PREV).isFile || File(dir, FROM_LOCAL).isDirectory
    }

    /** Номер последней целой ячейки, в том числе после прерванного переименования. */
    fun currentSeq(account: String): Long? = synchronized(lock) {
        checkAccount(account)
        val dir = dirOf(account)
        (readSlot(File(dir, CUR)) ?: readSlot(File(dir, PREV)))?.seq
    }

    /**
     * Гость вошёл в аккаунт. Сначала одним переименованием отдаём обе ячейки конкретному
     * слушателю. После аварии между переименованием и записью их поднимет только он.
     */
    internal fun adoptLocal(account: String) = synchronized(lock) {
        checkAccount(account)
        if (account == AccountSwitch.LOCAL) return@synchronized
        val source = dirOf(AccountSwitch.LOCAL)
        val dir = dirOf(account)
        if (source.isDirectory) {
            // При повторном входе у этого же слушателя мог остаться незавершённый перенос.
            // Сначала доводим его до конца, иначе rename оставит новую очередь в local.
            finishAdoption(account, dir)
            if ((!dir.isDirectory && !dir.mkdirs()) || !source.renameTo(File(dir, FROM_LOCAL))) {
                onError("снимок очереди: гостевая очередь не перенесена")
                return@synchronized
            }
        }
        finishAdoption(account, dir)
    }

    private fun finishAdoption(account: String, dir: File) {
        val staged = File(dir, FROM_LOCAL)
        if (!staged.isDirectory || account == AccountSwitch.LOCAL) return
        val cur = readSlot(File(staged, CUR))
        val prev = readSlot(File(staged, PREV))
        val load = SnapshotLoad(cur?.body, prev?.body, cur?.seq, readAttempts(staged))
        val guest = PlaybackSnapshot.pick(load, AccountSwitch.LOCAL).snapshot
        if (guest == null) {
            if (!staged.deleteRecursively()) onError("снимок очереди: не удалены пустые ячейки")
            return
        }
        val installed = readSlot(File(dir, CUR)) ?: readSlot(File(dir, PREV))
        val target = File(staged, TARGET_SEQ)
        try {
            val expected = if (target.isFile) target.readText().toLongOrNull()?.takeIf { it > 0 } else null
            // Между установкой новой cur и удалением from-local процесс мог завершиться.
            // Не ротируем ячейки повторно и не перезаписываем более позднюю очередь.
            // Для старых переносов без отметки сверяем полное содержимое, включая порядок и строку.
            val committed = when {
                installed == null -> false
                expected != null -> installed.seq >= expected
                installed.seq <= guest.seq -> false
                else -> PlaybackSnapshot.parse(installed.body, account) == guest.copy(account = account, seq = installed.seq)
            }
            if (committed) {
                if (!staged.deleteRecursively()) onError("снимок очереди: не удалён остаток переноса")
                return
            }
            val seq = maxOf(installed?.seq ?: 0L, cur?.seq ?: 0L, guest.seq) + 1L
            val snapshot = guest.copy(account = account, seq = seq)
            writeAtomic(target, seq.toString())
            if (save(account, seq, PlaybackSnapshot.encode(snapshot))) restored(account)
        } catch (e: IOException) {
            onError("снимок очереди: перенос отложен (${e.javaClass.simpleName})")
        }
    }

    /**
     * Обе ячейки (с битой суммой — null) и счётчик попыток. Счётчик за этот же вызов растёт на 1, а в ответе — значение ДО
     * увеличения. Аккаунта без файлов нет — счётчик не заводим.
     */
    fun load(account: String): SnapshotLoad = synchronized(lock) {
        checkAccount(account)
        val dir = dirOf(account)
        if (!dir.isDirectory) return SnapshotLoad(null, null, null, 0)
        finishAdoption(account, dir)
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

    /** Один порядок записи, переноса и выхода даже при перезапуске сервиса в том же процессе. */
    internal fun enqueue(task: () -> Unit) {
        io.execute {
            try {
                task()
            } catch (error: Exception) {
                onError("снимок очереди: ${error.javaClass.simpleName}")
            }
        }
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
        private val io = Executors.newSingleThreadExecutor { task ->
            Thread(task, "sonar-snapshot").apply { isDaemon = true }
        }
        private const val FROM_LOCAL = "from-local"
        private const val TARGET_SEQ = "target-seq"
        private const val CUR = "cur.json"
        private const val PREV = "prev.json"
        private const val ATTEMPTS = "attempts"

        private fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
