package com.folzy.sonar.features.settings

import com.folzy.sonar.core.share.SettingsFileV2
import com.folzy.sonar.core.share.SettingsFileV3
import com.folzy.sonar.features.player.queueSwipe
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

class ListGesturesTest {
    @Test fun directionsAreIndependentAndVerticalScrollIsNeverAnAction() {
        val pair = ListSwipes(ListAction.Like, ListAction.End)
        assertEquals(ListAction.Like, pair.release(-70f, 0f, 70f))
        assertEquals(ListAction.End, pair.release(80f, 5f, 70f))
        assertEquals(ListAction.Off, pair.release(69f, 1f, 70f))
        assertEquals(ListAction.Off, pair.release(-120f, 100f, 70f))
        assertEquals(ListAction.Off, pair.release(75f, 260f, 70f))
        assertEquals(ListAction.Off, pair.release(Float.NaN, 0f, 70f))
        assertEquals(ListAction.Off, pair.copy(right = ListAction.Off).release(200f, 0f, 70f))
    }

    @Test fun lockedOccurrencesOnlyAllowRemovalAndSearchCannotDelete() {
        for (action in ListAction.entries) {
            val allowed = if (action == ListAction.Delete) action else ListAction.Off
            assertEquals(allowed, action.library(locked = true, removable = true))
            assertEquals(ListAction.Off, action.library(locked = true, removable = false))
            assertEquals(action, action.library(locked = false, removable = true))
        }
        assertEquals(ListAction.Off, ListAction.Delete.library(locked = false, removable = false))
    }

    @Test fun queueSkipsProtectedHeadAndDoesNotMoveFirstOrLastToItself() {
        for (action in ListAction.entries) {
            assertEquals(ListAction.Off, queueSwipe(action, 0, 4, true))
            assertEquals(ListAction.Off, queueSwipe(action, 4, 4, false))
            assertEquals(action, queueSwipe(action, 2, 4, true))
        }
        assertEquals(ListAction.Off, queueSwipe(ListAction.Next, 1, 4, true))
        assertEquals(ListAction.Off, queueSwipe(ListAction.Next, 0, 4, false))
        assertEquals(ListAction.Off, queueSwipe(ListAction.End, 3, 4, false))
        assertEquals(ListAction.Delete, queueSwipe(ListAction.Delete, 0, 1, false))
    }

    @Test fun androidFileKeepsIndependentActionsAndReadsOldFiles() {
        val old = mapOf("gestures.player.left" to "like", "android.gestures.cover_tap" to false)
        assertEquals(old, SettingsFileV2.decode(SettingsFileV2.encode(old)))
        val defaults = SettingsFileV2.defaults.filterKeys { it.startsWith("gestures.") }
        assertEquals(10, defaults.size)
        for (scope in ListContext.entries) {
            assertEquals(scope.fallback, scope.read("previous"))
            for (suffix in listOf(".left", ".right")) {
                val key = scope.prefix + suffix
                assertEquals(scope.fallback.raw, defaults[key])
                for (action in ListAction.entries) {
                    val all = defaults + (key to action.raw)
                    assertEquals(all, SettingsFileV2.decode(SettingsFileV2.encode(all)))
                }
            }
        }
        val mixed = defaults + mapOf("gestures.mini.left" to "off", "gestures.cover.double_tap" to "like",
            "gestures.cover.triple_tap" to "previous", "gestures.library.right" to "delete")
        assertEquals(mixed, SettingsFileV2.decode(SettingsFileV2.encode(mixed)))
        assertNull(SettingsFileV2.decode("""["sonarprefs",2,"android",[["gestures.queue.right","previous"]]]"""))
        assertNull(SettingsFileV2.decode("""["sonarprefs",2,"android",[["gestures.cover.double_tap","delete"]]]"""))
        assertNull(SettingsFileV3.decode("""["sonarprefs",3,"android",[["gestures.queue.left","delete"]]]"""))
    }
}
