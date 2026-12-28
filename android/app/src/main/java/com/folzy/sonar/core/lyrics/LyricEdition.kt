package com.folzy.sonar.core.lyrics

import com.folzy.sonar.core.model.SonarJson
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.math.abs
import kotlinx.serialization.Serializable

internal enum class EditionWarning { Version, Duration, Unaligned, Overrun }

@Serializable
data class LyricEdition(val artist: String, val title: String, val seconds: Double?, val lyrics: Lyrics) {
    internal fun warnings(query: LyricsQuery, offset: Double): List<EditionWarning> = buildList {
        if (Lrclib.version(title) != Lrclib.version(query.title)) add(EditionWarning.Version)
        if (seconds != null && query.duration > 0 && abs(seconds - query.duration) > Lrclib.DURATION_SLACK)
            add(EditionWarning.Duration)
        if (!lyrics.synced) add(EditionWarning.Unaligned)
        if (lyrics.synced && query.duration > 0 && lyrics.lines.any { line ->
                !line.isPause && (line.start - offset > query.duration + 0.5 ||
                    line.words.any { it.start - offset > query.duration + 0.5 })
            }) add(EditionWarning.Overrun)
    }

    companion object {
        internal fun from(row: Lrclib.Record, query: LyricsQuery, artist: String): LyricEdition? {
            if (row.instrumental) return null
            val synced = row.synced?.let { LyricsParser.parseLRC(it, query.duration) }.orEmpty()
            val timed = synced.any { !it.isPause }
            val lines = if (timed) synced else LyricsParser.plainLines(row.plain.orEmpty())
            if (lines.none { !it.isPause }) return null
            return LyricEdition(artist.ifBlank { query.artist }, row.trackName ?: query.title,
                row.duration?.takeIf { it.isFinite() && it > 0 },
                Lyrics.build(lines, synced = timed, source = Lyrics.LRCLIB))
        }
    }
}

/** Ручной выбор отделён от автоматического кэша и от сохранённых для офлайна данных. */
class LyricEditions(private val folder: File, private val api: () -> String?, private val source: Lrclib) {
    internal fun key(account: String?, ref: String): String {
        val scope = api().orEmpty() + "\u0000" + (account?.let { "u:$it" } ?: "guest") + "\u0000" + ref
        return MessageDigest.getInstance("SHA-256").digest(scope.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    internal suspend fun search(query: LyricsQuery) = source.alternatives(query)

    internal fun read(key: String): LyricEdition? = runCatching {
        val file = File(folder, key)
        if (!file.isFile || file.length() !in 1..LIMIT) return null
        SonarJson.decodeFromString(LyricEdition.serializer(), file.readText())
    }.getOrNull()

    internal fun write(key: String, value: LyricEdition?): Boolean {
        val target = File(folder, key)
        if (value == null) return !target.exists() || target.delete()
        return try {
            val bytes = SonarJson.encodeToString(LyricEdition.serializer(), value).toByteArray()
            if (bytes.size > LIMIT) return false
            folder.mkdirs()
            val temp = File.createTempFile("lyrics-", ".tmp", folder)
            try {
                temp.writeBytes(bytes)
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                true
            } finally {
                temp.delete()
            }
        } catch (_: IOException) {
            false
        }
    }

    private companion object {
        const val LIMIT = 4L * 1024 * 1024
    }
}
