package com.folzy.sonar.core.text

import kotlin.test.assertEquals
import org.junit.Test

/** `searchPair` и `artistVariants` — кейсы `ios/SonarTests/TitleSplitTests.swift`. */
class TitleSplitTest {
    private fun pair(artist: String, title: String) = TitleSplit.searchPair(artist, title)

    @Test
    fun `reupload with dash gives real artist`() {
        assertEquals(TitlePair("gothviolence", "не могу уснуть"), pair("juchen", "gothviolence – не могу уснуть"))
    }

    @Test
    fun `junk in brackets is dropped`() {
        assertEquals(TitlePair("cowboyclicker", "fall"), pair("x", "cowboyclicker - fall (nepuhz)"))
    }

    @Test
    fun `no separator keeps the original`() {
        assertEquals(TitlePair("x", "no separator"), pair("x", "no separator"))
    }

    @Test
    fun `own artist in front stays`() {
        assertEquals(TitlePair("Alex G", "east coast"), pair("Alex G", "east coast - alex g"))
    }

    @Test
    fun `slowed and remix suffixes are cleaned`() {
        assertEquals(TitlePair("Artist", "Song"), pair("u", "Artist - Song - Slowed"))
        assertEquals(TitlePair("Kanye West", "Power"), pair("u", "Kanye West - Power - Remix"))
    }

    @Test
    fun `dash artist without spaces`() {
        assertEquals(TitlePair("cowboyclicker", "трек"), pair("автор", "cowboyclicker-трек"))
    }

    @Test
    fun `artist variants add the first of several`() {
        assertEquals(listOf("Big Baby Tape, Kizaru", "Big Baby Tape"), TrackText.artistVariants("Big Baby Tape, Kizaru"))
        assertEquals(listOf("Bones"), TrackText.artistVariants(" Bones "))
        assertEquals(emptyList(), TrackText.artistVariants("  "))
    }
}
