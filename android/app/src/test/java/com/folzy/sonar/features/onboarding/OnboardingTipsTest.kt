package com.folzy.sonar.features.onboarding

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.folzy.sonar.app.root.Tab
import com.folzy.sonar.app.root.tipId
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.Lang
import com.folzy.sonar.core.onboarding.OnboardingCore
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Test

/** Подсказки первого запуска: что видно, где вырез, с какой стороны карточка, какая подсказка на виду. */
class OnboardingTipsTest {
    private val screen = Rect(0f, 0f, 1080f, 2400f)
    private val topInset = 100f
    private val chromeTop = 2100f

    @After
    fun resetFrames() = TipFrames.clear()

    // --- что на экране

    @Test
    fun `empty frame is not visible`() {
        assertFalse(TipLayout.isVisible(Rect(10f, 300f, 10f, 400f), screen))
        assertFalse(TipLayout.isVisible(Rect(10f, 300f, 200f, 300f), screen))
    }

    @Test
    fun `frame fully inside the area is visible, one pixel of slack is allowed`() {
        assertTrue(TipLayout.isVisible(Rect(100f, 300f, 400f, 500f), screen))
        assertTrue(TipLayout.isVisible(Rect(-1f, 300f, 400f, 500f), screen))
    }

    @Test
    fun `frame partly outside the screen is not visible`() {
        assertFalse(TipLayout.isVisible(Rect(-40f, 300f, 400f, 500f), screen))
        assertFalse(TipLayout.isVisible(Rect(100f, 2300f, 400f, 2500f), screen))
    }

    @Test
    fun `frame clipped by a parent is not unclipped`() {
        val full = Rect(0f, 200f, 500f, 400f)
        assertTrue(TipLayout.isUnclipped(full, full))
        assertTrue(TipLayout.isUnclipped(full, Rect(0.5f, 200f, 500f, 400.5f)))
        assertFalse(TipLayout.isUnclipped(full, Rect(0f, 250f, 500f, 400f)))
    }

    @Test
    fun `chrome element may sit under the panel line but a content element may not`() {
        val onPanel = Rect(100f, 2150f, 300f, 2250f)
        val frames = mapOf("search" to onPanel, "mix" to onPanel)
        val visible = TipLayout.visibleFrames(frames, Offset.Zero, screen, topInset, chromeTop)
        assertEquals(setOf("search"), visible.keys)
    }

    @Test
    fun `element under the status bar is not visible`() {
        val frames = mapOf("mix" to Rect(100f, 40f, 500f, 200f))
        assertTrue(TipLayout.visibleFrames(frames, Offset.Zero, screen, topInset, chromeTop).isEmpty())
    }

    @Test
    fun `window frames are moved into layer coordinates`() {
        val frames = mapOf("library" to Rect(100f, 2200f, 300f, 2300f))
        val visible = TipLayout.visibleFrames(frames, Offset(0f, 50f), screen, topInset, chromeTop)
        assertEquals(Rect(100f, 2150f, 300f, 2250f), visible["library"])
    }

    @Test
    fun `nothing is visible while the layer has no size yet`() {
        val frames = mapOf("search" to Rect(100f, 2200f, 300f, 2300f))
        assertTrue(TipLayout.visibleFrames(frames, Offset.Zero, Rect.Zero, topInset, chromeTop).isEmpty())
    }

    // --- вырез

    @Test
    fun `hole is the frame with padding but never leaves the screen`() {
        assertEquals(Rect(92f, 292f, 408f, 508f), TipLayout.hole(Rect(100f, 300f, 400f, 500f), screen, 8f))
        assertEquals(Rect(0f, 0f, 108f, 108f), TipLayout.hole(Rect(0f, 0f, 100f, 100f), screen, 8f))
    }

    @Test
    fun `narrow hole is a capsule, wide one is limited by the max radius`() {
        assertEquals(15f, TipLayout.radius(Rect(0f, 0f, 300f, 30f), 60f))
        assertEquals(60f, TipLayout.radius(Rect(0f, 0f, 300f, 400f), 60f))
    }

    // --- карточка

    @Test
    fun `card goes above a hole in the lower half and below a hole in the upper half`() {
        assertTrue(TipLayout.cardAbove(Rect(100f, 2150f, 300f, 2250f), screen))
        assertFalse(TipLayout.cardAbove(Rect(100f, 300f, 300f, 500f), screen))
    }

    @Test
    fun `card sits at the gap above the hole`() {
        val hole = Rect(100f, 2150f, 300f, 2250f)
        assertEquals(2150f - 36f - 400f, TipLayout.cardTop(hole, screen, 400f, 36f, 136f, chromeTop))
    }

    @Test
    fun `card sits at the gap below the hole`() {
        val hole = Rect(100f, 300f, 600f, 600f)
        assertEquals(636f, TipLayout.cardTop(hole, screen, 400f, 36f, 136f, chromeTop))
    }

    @Test
    fun `card does not fit above so it goes below even for a hole in the lower half`() {
        val hole = Rect(100f, 1300f, 300f, 1400f)
        val tall = 1300f
        val top = TipLayout.cardTop(hole, screen, tall, 36f, 136f, 2900f)
        assertEquals(1436f, top)
    }

    @Test
    fun `card below the hole does not cover the bottom panel`() {
        val hole = Rect(100f, 1100f, 300f, 1200f)
        // под вырезом места нет (до панели 2100 − 1236 = 864 < 900), над ним есть
        val top = TipLayout.cardTop(hole, screen, 900f, 36f, 136f, chromeTop)
        assertEquals(1100f - 36f - 900f, top)
    }

    @Test
    fun `card that fits nowhere is pressed to the top edge`() {
        val hole = Rect(100f, 900f, 300f, 1000f)
        assertEquals(136f, TipLayout.cardTop(hole, screen, 2500f, 36f, 136f, chromeTop))
    }

    @Test
    fun `card is clamped inside the strip when the hole touches the edge`() {
        val hole = Rect(0f, 140f, 200f, 260f)
        val top = TipLayout.cardTop(hole, screen, 300f, 36f, 136f, chromeTop)
        assertTrue(top >= 136f && top + 300f <= chromeTop)
    }

    @Test
    fun `card is no wider than the max and keeps the side gutters`() {
        assertEquals(1080f - 120f, TipLayout.cardWidth(1080f, 60f, 1200f))
        assertEquals(500f, TipLayout.cardWidth(1080f, 60f, 500f))
        assertEquals(0f, TipLayout.cardWidth(50f, 60f, 500f))
    }

    // --- какая подсказка на виду

    @Test
    fun `first tip by core order whose element is visible is chosen`() {
        assertEquals("search", TipSelection.choose(null, emptyList(), setOf("library", "search", "settings")))
        assertEquals("library", TipSelection.choose(null, listOf("search", "mix"), setOf("library", "settings")))
    }

    @Test
    fun `tip with no element on screen is skipped`() {
        assertEquals("library", TipSelection.choose(null, emptyList(), setOf("library")))
        assertNull(TipSelection.choose(null, emptyList(), emptySet()))
    }

    @Test
    fun `sync has no element so it is never chosen`() {
        assertNull(TipSelection.choose(null, listOf("search", "mix", "library", "player", "settings"), setOf("search", "mix")))
    }

    @Test
    fun `shown tip stays while its element is there even if an earlier one appears`() {
        assertEquals("library", TipSelection.choose("library", emptyList(), setOf("search", "library")))
    }

    @Test
    fun `shown tip is dropped when its element is gone or it is already seen`() {
        assertEquals("search", TipSelection.choose("library", emptyList(), setOf("search")))
        assertEquals("settings", TipSelection.choose("library", listOf("library"), setOf("library", "settings")))
    }

    @Test
    fun `progress counts seen tips and the visible rest, last one says done`() {
        val visible = setOf("search", "library", "settings")
        assertEquals(1 to 3, TipSelection.progress(emptyList(), visible))
        assertEquals(2 to 3, TipSelection.progress(listOf("search"), visible))
        assertFalse(TipSelection.isLast(listOf("search"), visible))
        assertTrue(TipSelection.isLast(listOf("search", "library"), visible))
    }

    // --- реестр рамок

    @Test
    fun `frame is dropped only by the one who put it`() {
        val first = Any()
        val second = Any()
        TipFrames.set("mix", first, Rect(0f, 0f, 10f, 10f))
        TipFrames.set("mix", second, Rect(0f, 20f, 10f, 30f))
        TipFrames.remove("mix", first)
        assertEquals(Rect(0f, 20f, 10f, 30f), TipFrames.frames["mix"])
        TipFrames.remove("mix", second)
        assertNull(TipFrames.frames["mix"])
    }

    @Test
    fun `frames are recorded only while the tips step is on`() {
        assertFalse(TipFrames.isRecording)
        TipFrames.record(true)
        assertTrue(TipFrames.isRecording)
        TipFrames.record(false)
        assertFalse(TipFrames.isRecording)
    }

    // --- привязки и тексты

    @Test
    fun `tabs carry the same tip ids as on iPhone and every id belongs to the core`() {
        assertNull(Tab.home.tipId)
        assertEquals("library", Tab.library.tipId)
        assertEquals("search", Tab.search.tipId)
        assertEquals("settings", Tab.profile.tipId)
        assertTrue(Tab.entries.mapNotNull { it.tipId }.all { it in OnboardingCore.tipIds })
    }

    @Test
    fun `every tip has a title and a text`() {
        for (id in OnboardingCore.tipIds) {
            assertTrue(OnboardingTipText.title(id).isNotBlank(), "title $id")
            assertTrue(OnboardingTipText.text(id).isNotBlank(), "text $id")
        }
    }

    @Test
    fun `note under the again button says why it is off`() {
        assertEquals("Коротко покажу, что где в приложении", OnboardingTipText.tipsAgainNote(allowed = true, offline = false))
        assertEquals("В офлайн-режиме подсказки не показываются", OnboardingTipText.tipsAgainNote(allowed = false, offline = true))
        assertEquals("Подсказки покажутся после входа", OnboardingTipText.tipsAgainNote(allowed = false, offline = false))
    }

    @Test
    fun `every note is translated too`() {
        val notes = listOf(true to false, false to true, false to false).map { (allowed, offline) ->
            OnboardingTipText.tipsAgainNote(allowed, offline)
        }
        assertAllTranslated(notes + "Показать подсказки снова")
    }

    @Test
    fun `tip texts and buttons are in all dictionaries`() = assertAllTranslated(OnboardingTipText.dictionaryKeys)

    @Test
    fun `animations are off only at the system scale of zero`() {
        assertFalse(TipTiming.animates(0f))
        assertTrue(TipTiming.animates(1f))
        assertTrue(TipTiming.animates(0.5f))
    }

    private fun assertAllTranslated(keys: List<String>) {
        val dir = File(requireNotNull(System.getProperty("sonar.assets")), "i18n")
        for (lang in Lang.translated) {
            val dictionary = I18n.parseDictionary(File(dir, "${lang.code}.json").inputStream())
            val missing = keys.filter { dictionary[it].isNullOrBlank() }
            assertTrue(missing.isEmpty(), "${lang.code}: нет перевода — $missing")
        }
    }
}
