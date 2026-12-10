package com.folzy.sonar.playback

import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

// Кому отдаём команды дерева (`onGetChildren` …): свои, системные и машина; чужие приложения — только обычные команды.
class LibraryAccessTest {
    @Test
    fun ownAndPlatformTrustedControllersBrowse() {
        assertTrue(mayBrowseLibrary(ours = true, platformTrusted = false, packageName = "com.folzy.sonar"))
        assertTrue(mayBrowseLibrary(ours = false, platformTrusted = true, packageName = "com.some.system"))
    }

    @Test
    fun carAndAssistantPackagesBrowse() {
        for (pkg in LIBRARY_PACKAGES) assertTrue(mayBrowseLibrary(false, false, pkg), pkg)
        assertTrue("com.google.android.projection.gearhead" in LIBRARY_PACKAGES)
    }

    @Test
    fun otherAppsDoNot() {
        assertFalse(mayBrowseLibrary(ours = false, platformTrusted = false, packageName = "com.evil.app"))
        assertFalse(mayBrowseLibrary(false, false, "com.google.android.projection.gearhead.fake"))
    }
}
