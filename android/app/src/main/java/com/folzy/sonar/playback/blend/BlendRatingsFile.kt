package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendRatingEntry
import com.folzy.sonar.core.model.SonarJson
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

// Файл оценок переходов (docs/BLEND.md §8): JSON-массив `BlendRatingEntry`, как `Sonar/blend/ratings.json` на iPhone
// (`BlendRatings.swift`). Читается один раз при запуске, пишется целиком на каждый ответ (их единицы в день) —
// через временный файл, чтобы обрыв записи не оставил половину JSON. Битый или отсутствующий файл — пустой список.

internal class BlendRatingsFile(private val file: File) {
    private val serializer = ListSerializer(BlendRatingEntry.serializer())

    fun load(): List<BlendRatingEntry> {
        if (!file.isFile) return emptyList()
        return try {
            SonarJson.decodeFromString(serializer, file.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** false — не записалось (диск полон и т. п.): ответ на оценку тогда не засчитывается. */
    fun write(entries: List<BlendRatingEntry>): Boolean {
        return try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(SonarJson.encodeToString(serializer, entries), Charsets.UTF_8)
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            true
        } catch (_: IOException) {
            false
        }
    }

    companion object {
        /** Где лежит у приложения: `filesDir/blend/ratings.json`. */
        fun inside(filesDir: File): BlendRatingsFile = BlendRatingsFile(File(File(filesDir, "blend"), "ratings.json"))
    }
}
