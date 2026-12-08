package com.folzy.sonar.core.library

import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** Вкус по артистам «Чаще · Реже · Никогда» — те же случаи, что в `ios/SonarTests/ArtistPrefsTests.swift` и `wave.rs`. */
class ArtistPrefsTest {
    private fun joint(ref: String, names: List<String>) = Track(
        ref = ref,
        title = "t",
        artist = names.joinToString(", "),
        artists = names.map { ArtistRef(ref = "sca:${it.lowercase()}", name = it) },
    )

    private val prefs = mapOf(
        "a" to ArtistPref("A", ArtistLevel.More),
        "b" to ArtistPref("B", ArtistLevel.Less),
        "n" to ArtistPref("N", ArtistLevel.Never),
    )

    @Test
    fun `parse reads levels like pc and skips junk`() {
        val raw = """{" Markul ":{"name":"Markul","level":"more"},"oxxxy":{"name":"Oxxxymiron","level":"never"},"x":{"level":"meh"},"y":5}"""
        val parsed = ArtistPrefs.decode(raw)
        assertEquals(2, parsed.size)
        assertEquals(ArtistPref("Markul", ArtistLevel.More), parsed["markul"])
        assertEquals(ArtistLevel.Never, parsed["oxxxy"]?.level)
        assertTrue(ArtistPrefs.decode("").isEmpty())
        assertTrue(ArtistPrefs.decode(null).isEmpty())
        assertTrue(ArtistPrefs.decode("не json").isEmpty())
        assertTrue(ArtistPrefs.decode("[1,2]").isEmpty())
    }

    @Test
    fun `entry without name takes the key and blank key is skipped`() {
        val parsed = ArtistPrefs.decode("""{"Zed":{"level":"less"},"  ":{"name":"x","level":"more"},"w":{"name":"  ","level":"never"}}""")
        assertEquals(mapOf("zed" to ArtistPref("zed", ArtistLevel.Less), "w" to ArtistPref("w", ArtistLevel.Never)), parsed)
    }

    @Test
    fun `encode writes sorted json that decodes to the same prefs`() {
        val encoded = ArtistPrefs.encode(prefs)
        assertEquals(
            """{"a":{"level":"more","name":"A"},"b":{"level":"less","name":"B"},"n":{"level":"never","name":"N"}}""",
            encoded,
        )
        assertEquals(prefs, ArtistPrefs.decode(encoded))
        assertEquals("{}", ArtistPrefs.encode(emptyMap()))
        // формат — тот самый объект, что хранит ПК
        val json = SonarJson.parseToJsonElement(encoded)
        assertEquals(prefs, ArtistPrefs.parse(json))
    }

    @Test
    fun `never of any co-author wins then more beats less`() {
        assertEquals(ArtistLevel.Never, ArtistPrefs.level(prefs, joint("sc:1", listOf("A", "N"))))
        assertEquals(ArtistLevel.More, ArtistPrefs.level(prefs, joint("sc:2", listOf("B", "A"))))
        assertEquals(ArtistLevel.Less, ArtistPrefs.level(prefs, joint("sc:3", listOf("B"))))
        assertNull(ArtistPrefs.level(prefs, joint("sc:4", listOf("Z"))))
    }

    @Test
    fun `isNever covers co-authors and track without artists list`() {
        assertTrue(ArtistPrefs.isNever(prefs, joint("sc:1", listOf("Good", "N"))))
        assertFalse(ArtistPrefs.isNever(prefs, joint("sc:2", listOf("A", "B"))))
        assertTrue(ArtistPrefs.isNever(prefs, Track(ref = "sc:3", title = "t", artist = " N ")))
        assertFalse(ArtistPrefs.isNever(emptyMap(), joint("sc:4", listOf("N"))))
    }

    @Test
    fun `with sets and clears and ignores blank name`() {
        val set = ArtistPrefs.with(emptyMap(), " Markul ", ArtistLevel.Less)
        assertEquals(mapOf("markul" to ArtistPref("Markul", ArtistLevel.Less)), set)
        assertEquals(ArtistLevel.Less, ArtistPrefs.level(set, "MARKUL"))
        assertTrue(ArtistPrefs.with(set, "markul", null).isEmpty())
        assertEquals(set, ArtistPrefs.with(set, "  ", ArtistLevel.More))
        assertEquals(listOf("alpha", "markul"), ArtistPrefs.list(ArtistPrefs.with(set, "Alpha", ArtistLevel.Never)).map { it.id })
        assertEquals(listOf("markul"), ArtistPrefs.list(set, "ark").map { it.id })
    }

    @Test
    fun `split gives wave signs and never set`() {
        val split = ArtistPrefs.split(prefs)
        assertEquals(mapOf("a" to 1.0, "b" to -1.0), split.pref)
        assertEquals(setOf("n"), split.never)
    }

    @Test
    fun `store keeps level, persists the same format and restores it`() {
        val saved = mutableListOf<String>()
        val store = ArtistPrefsStore(null) { saved += it }
        assertTrue(store.prefs.value.isEmpty())

        store.set("Markul", ArtistLevel.More)
        store.set("  ", ArtistLevel.Never)
        store.set("Markul", ArtistLevel.More)
        assertEquals(listOf("""{"markul":{"level":"more","name":"Markul"}}"""), saved)

        val again = ArtistPrefsStore(saved.last()) { saved += it }
        assertEquals(ArtistLevel.More, again.prefs.value["markul"]?.level)
        again.set("markul", null)
        assertEquals("{}", saved.last())
        assertTrue(again.prefs.value.isEmpty())
    }

    @Test
    fun `settings key and weight match pc`() {
        assertEquals("wave.artist_prefs", ArtistPrefs.KEY)
        assertEquals(2.0, ArtistPrefs.WEIGHT, 0.0)
        assertEquals("вкус::Чаще", ArtistLevel.More.titleKey)
    }
}
