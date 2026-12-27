package com.folzy.sonar.features.home

import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import org.junit.Test

class HomeLayoutTest {
    @Test fun preserveDensityOrderUntilCustomReorderAndReset() {
        val base = HomeLayout()
        assertNotEquals(base.visible(true), base.visible(false))
        val hidden = base.copy(hidden = setOf(HomeSection.friends))
        assertEquals(HomeSection.entries.size - 1, hidden.visible(true).size)
        val changed = hidden.moved(false, HomeSection.friends, -3)
        assertEquals(changed, HomeLayout.read(changed.encode()))
        assertEquals(changed.visible(true), changed.visible(false))
        assertEquals(HomeSection.friends, changed.copy(hidden = emptySet()).visible(true).first())
        assertEquals(base, HomeLayout.read(""))
    }

    @Test fun unknownKeysAndRepeatsDoNotHideNewSections() {
        val layout = HomeLayout.read("recent,unknown,recent|recap,unknown")
        assertEquals(HomeSection.recent, layout.visible(false).first())
        assertEquals(HomeSection.entries.toSet() - HomeSection.recap, layout.visible(true).toSet())
    }
}
