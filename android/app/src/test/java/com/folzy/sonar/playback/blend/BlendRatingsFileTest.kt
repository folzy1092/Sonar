package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendDone
import com.folzy.sonar.core.blend.BlendKind
import com.folzy.sonar.core.blend.BlendRatingEntry
import com.folzy.sonar.core.blend.BlendRatings
import com.folzy.sonar.core.blend.BlendTimer
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BlendRatingsFileTest {
    @get:Rule
    val dir = TemporaryFolder()

    private val entry = BlendRatingEntry("a", "b", BlendKind.BASS, 1, 1_000L)

    @Test
    fun missingFileIsEmpty() {
        assertEquals(emptyList(), BlendRatingsFile.inside(dir.root).load())
    }

    @Test
    fun writeThenLoadKeepsEntries() {
        val file = BlendRatingsFile.inside(dir.root)
        assertTrue(file.write(listOf(entry, entry.copy(score = -1, kind = BlendKind.ECHO))))
        assertEquals(listOf(entry, entry.copy(score = -1, kind = BlendKind.ECHO)), BlendRatingsFile.inside(dir.root).load())
        assertFalse(File(File(dir.root, "blend"), "ratings.json.tmp").exists())
    }

    @Test
    fun brokenFileIsEmpty() {
        val raw = File(File(dir.root, "blend"), "ratings.json")
        raw.parentFile!!.mkdirs()
        raw.writeText("{не json")
        assertEquals(emptyList(), BlendRatingsFile(raw).load())
    }

    @Test
    fun answerIsSavedAndViewFollowsIt() {
        val file = BlendRatingsFile.inside(dir.root)
        val timer = object : BlendTimer { override fun cancel() {} }
        val ratings = BlendRatings(file.load(), now = { 5_000L }, after = { _, _ -> timer }, write = file::write)
        assertNull(ratings.view.value.ask)
        ratings.open(BlendDone("a", "b", BlendKind.FILTER))
        assertTrue(ratings.view.value.waiting)
        ratings.rate(-1)
        assertEquals(-1, ratings.view.value.answer)
        assertFalse(ratings.view.value.waiting)
        assertEquals(listOf(BlendRatingEntry("a", "b", BlendKind.FILTER, -1, 5_000L)), file.load())
    }
}
