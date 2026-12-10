package com.folzy.sonar.features.menus

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.ConvertResult
import kotlin.test.assertEquals
import org.junit.Test

class ConvertLogicTest {
    private fun track(n: Int) = Track(ref = "ym:$n", title = "Песня$n", artist = "Артист")

    @Test
    fun summaryCountsFoundOfTotal() {
        val result = ConvertResult(found = listOf(track(1), track(2)), missing = listOf(track(3)))
        assertEquals("Нашлось 2 из 3", ConvertLogic.summary(result, total = 3))
    }

    @Test
    fun newLikesSkipsAlreadyLikedAndKeepsOrder() {
        val found = listOf(track(1), track(2), track(3))
        val liked = setOf("ym:2")
        assertEquals(listOf("ym:1", "ym:3"), ConvertLogic.newLikes(found) { it.ref in liked }.map { it.ref })
    }

    @Test
    fun likedToastCountsTracks() {
        assertEquals("В Любимые: 2 трека", ConvertLogic.likedToast(2))
        assertEquals("В Любимые: 0 треков", ConvertLogic.likedToast(0))
    }

    @Test
    fun searchTitleShowsProgressOrServiceName() {
        assertEquals("Ищу пары…", ConvertLogic.searchTitle(running = true, serviceName = "Яндекс Музыка"))
        assertEquals("Найти на Яндекс Музыка", ConvertLogic.searchTitle(running = false, serviceName = "Яндекс Музыка"))
    }
}
