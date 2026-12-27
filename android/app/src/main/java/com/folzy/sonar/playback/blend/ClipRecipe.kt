package com.folzy.sonar.playback.blend

import com.folzy.sonar.playback.PlaybackState
import java.io.File
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Договор v1 из saved-preview.ts и recipe.ts. В переносимом тексте нет адресов файлов. */
internal object ClipRecipe {
    private val saltPattern = Regex("[0-9a-f]{32}")
    private fun ByteArray.hex() = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    private fun hash(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).hex()
    private fun number(value: Double) = BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()

    fun key(server: String?, user: String?, state: PlaybackState, from: String, to: String): String {
        fun occurrence(index: Int): String {
            state.queueOrigins.playlists[index]?.let {
                return JsonArray(listOf(JsonPrimitive("playlist"), JsonPrimitive(it.playlistId), JsonPrimitive(it.itemId))).toString()
            }
            state.queueOrigins.setRows[index]?.let { return "set:" + it.slot }
            return "slot:" + index
        }
        return hash(JsonArray(listOf(server, user, state.context, from, to, occurrence(state.pos),
            occurrence(state.pos + 1)).map { JsonPrimitive(it) }).toString())
    }

    fun fileId(file: File, current: () -> Boolean): String {
        val size = file.length()
        val stamp = file.lastModified()
        require(size > 0 && file.isFile)
        val sha = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { source ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                check(current())
                val read = source.read(buffer)
                if (read < 0) break
                sha.update(buffer, 0, read)
            }
        }
        check(current() && file.length() == size && file.lastModified() == stamp)
        return sha.digest().hex()
    }

    fun edition(edit: ClipEdit, first: String, second: String): String {
        val p = edit.plan
        val parts = mutableListOf(JsonPrimitive(first).toString(), JsonPrimitive(second).toString(),
            number(edit.a.bpm), number(edit.b.bpm), JsonPrimitive(p.kind.raw).toString(),
            number(p.outMs), number(p.endAMs), number(p.inMs), p.inAtBar.toString(), p.bars.toString(),
            number(p.tempoA), number(p.tempoB), p.sync.toString(), number(p.beatRatio), number(p.shift),
            number(p.gainDb), p.bassSwapBar?.let(::number) ?: "null")
        if (p.vocalPickup == true) parts += "\"vocalPickup\""
        return hash(parts.joinToString(",", "[", "]"))
    }

    private fun encode(edit: ClipEdit, marks: ClipMarkers, id: String, salt: String): String {
        val tag = hash("""["sonar-blend-1","$salt","$id"]""")
        return """{"version":1,"kind":"${edit.plan.kind.raw}","start":${number(marks.start)},"end":${number(marks.end)},"swap":${number(marks.swap)},"salt":"$salt","pair":"$tag"}"""
    }

    fun export(edit: ClipEdit, marks: ClipMarkers, id: String): String {
        edit.renderPlan(marks)
        return encode(edit, marks, id, ByteArray(16).also { SecureRandom().nextBytes(it) }.hex())
    }

    fun parse(raw: String, edit: ClipEdit, id: String): ClipMarkers {
        require(raw.length <= 256)
        val text = raw.trim()
        val json = Json.parseToJsonElement(text).jsonObject
        val salt = json.getValue("salt").jsonPrimitive.content
        require(saltPattern.matches(salt))
        fun marker(key: String) = json.getValue(key).jsonPrimitive.double
        val marks = ClipMarkers(marker("start"), marker("end"), marker("swap"))
        require(text == encode(edit, marks, id, salt))
        edit.renderPlan(marks)
        return marks
    }
}

/** Проба только для этого устройства. Запись в отдельный файл, отмена при смене пары. */
internal class ClipStore(root: File, key: String) {
    private val dir = File(root, "clip-drafts-v1")
    private val target = File(dir, key.also { require(it.matches(Regex("[0-9a-f]{64}"))) })
    private var initial = if (target.isFile && target.length() <= 256) target.readText() else null

    val exists get() = initial != null

    fun restore(edit: ClipEdit, id: String): ClipMarkers? =
        initial?.let { runCatching { ClipRecipe.parse(it, edit, id) }.getOrNull() }

    fun write(edit: ClipEdit, marks: ClipMarkers?, id: String, current: () -> Boolean) = synchronized(lock) {
        val body = marks?.let { ClipRecipe.export(edit, it, id) }
        check(current() && if (initial == null) !target.exists() else target.isFile &&
            target.length() <= 256 && target.readText() == initial)
        if (body == null) {
            if (target.exists()) check(target.delete())
        } else {
            check(dir.isDirectory || dir.mkdirs())
            val tmp = File.createTempFile("edit", ".tmp", dir)
            try {
                tmp.writeText(body)
                check(current())
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                tmp.delete()
            }
        }
        initial = body
    }
    private companion object { val lock = Any() }
}
