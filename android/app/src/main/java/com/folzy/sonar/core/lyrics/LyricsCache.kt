package com.folzy.sonar.core.lyrics

import com.folzy.sonar.core.model.SonarJson
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

// Кэш текстов на телефоне (docs/LYRICS.md §7, как `lyrics_cache` в Windows) — порт `ios/Sonar/Core/Lyrics/LyricsCache.swift`:
// файл JSON на трек в `cacheDir/lyrics`. Хранится **неделю** с последнего показа, у треков из Любимых — **две**; показ
// продлевает срок (`usedAt`), старое удаляется при запуске (`prune`). «Не найдено» тоже кэшируется и перепроверяется через
// 30 мин (`RECHECK_MS`). Android сам чистит `cacheDir` при нехватке места — тогда текст просто найдётся заново.
// **Менять во всех местах: ПК, iOS, Android.**

class LyricsCache(private val directory: File) {
    @Serializable
    data class Entry(
        val ref: String,
        /** `null` — «не найдено». */
        val lyrics: Lyrics?,
        val fetchedAt: Long,
        val usedAt: Long,
    )

    /** Что показать из кэша; нет значения — идти в сеть. */
    sealed interface Cached {
        data class Text(val lyrics: Lyrics) : Cached

        /** «Не найдено» ещё свежее. */
        data object NotFound : Cached
    }

    /** Имя файла по ref: только буквы и цифры как есть, остальное — %XX (`sc:123` → `sc%3A123.json`). */
    fun file(ref: String): File {
        val name = StringBuilder()
        for (byte in ref.toByteArray(Charsets.UTF_8)) {
            val c = (byte.toInt() and BYTE_MASK).toChar()
            if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '_') {
                name.append(c)
            } else {
                name.append('%').append(String.format(java.util.Locale.ROOT, "%02X", byte.toInt() and BYTE_MASK))
            }
        }
        return File(directory, "$name.json")
    }

    private fun read(file: File): Entry? = try {
        SonarJson.decodeFromString(Entry.serializer(), file.readText())
    } catch (_: IOException) {
        null
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun write(entry: Entry) {
        try {
            directory.mkdirs()
            val target = file(entry.ref)
            // своё имя на каждую запись: параллельные записи одного трека не портят друг другу файл
            val temp = File(directory, "${target.name}.${UUID.randomUUID()}.tmp")
            try {
                temp.writeText(SonarJson.encodeToString(Entry.serializer(), entry))
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: IOException) {
                temp.delete()
                throw e
            }
        } catch (_: IOException) {
            // кэш необязателен: не записался — в следующий раз найдём заново
        }
    }

    /** Только прочитать сохранённый текст, не менять файл при ручной перепроверке. */
    fun snapshot(ref: String): Lyrics? = read(file(ref))?.takeIf { it.ref == ref }?.lyrics?.let(LyricsParser::sanitize)

    /** Запись из кэша; попадание продлевает срок хранения. */
    fun get(ref: String, now: Long = System.currentTimeMillis()): Entry? {
        val entry = read(file(ref))?.takeIf { it.ref == ref } ?: return null
        // файл, записанный старым разбором, мог хранить таймкоды в тексте — чистим при чтении (и перезаписываем чистым)
        val used = entry.copy(lyrics = entry.lyrics?.let(LyricsParser::sanitize), usedAt = now)
        write(used)
        return used
    }

    /** `Text` / `NotFound` — показать; `null` — идти в сеть (нет записи или «не найдено» устарело). */
    fun lookup(ref: String, now: Long = System.currentTimeMillis()): Cached? {
        val entry = get(ref, now) ?: return null
        entry.lyrics?.let { return Cached.Text(it) }
        return if (now - entry.fetchedAt < RECHECK_MS) Cached.NotFound else null
    }

    fun put(ref: String, lyrics: Lyrics?, now: Long = System.currentTimeMillis()) {
        write(Entry(ref, lyrics, fetchedAt = now, usedAt = now))
    }

    fun remove(ref: String) {
        file(ref).delete()
    }

    /**
     * Удалить старое: дольше двух недель без показа — всегда, дольше недели — если трек не в Любимых. Возвращает, сколько
     * удалено.
     */
    fun prune(now: Long = System.currentTimeMillis(), isLiked: (String) -> Boolean): Int {
        val files = directory.listFiles() ?: return 0
        var removed = 0
        for (file in files) {
            if (file.name.endsWith(".tmp")) {
                if (file.delete()) removed += 1
                continue
            }
            if (file.extension != "json") continue
            val entry = read(file)
            // битый файл удаляем тоже
            val stale = entry == null || isExpired(now - entry.usedAt, entry.ref, isLiked)
            if (stale && file.delete()) removed += 1
        }
        return removed
    }

    private fun isExpired(idle: Long, ref: String, isLiked: (String) -> Boolean): Boolean =
        idle > KEEP_LIKED_MS || (idle > KEEP_MS && !isLiked(ref))

    companion object {
        /** «Текста нет» перепроверяется не чаще раза в 30 мин (как в Windows и selfbot). */
        const val RECHECK_MS = 30 * 60 * 1000L
        const val KEEP_MS = 7 * 86_400_000L
        const val KEEP_LIKED_MS = 14 * 86_400_000L
        private const val BYTE_MASK = 0xFF
    }
}
