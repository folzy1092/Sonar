package com.folzy.sonar.core.lyrics

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test

/** Правила поиска текста: разбор файла, память промахов, обновление с сервера и из репо (тесты `lyrics/rules.rs`). */
class LyricsRulesTest {
    @Test
    fun `default rules know dash artist`() {
        assertTrue("cowboyclicker" in LyricsRuleSet().dash.names)
    }

    @Test
    fun `parse rules`() {
        val r = LyricsRuleSet.parse(
            """{"dash_artists":["jay-z"],"reuploaders":["Kleyy"],"ignore":["sc:1"],
               "pairs":{"sc:2":{"artist":"cowboyclicker","title":"doesnt matter","display":true},"sc:3":{"artist":"","title":"x"}}}""",
        )!!
        assertTrue(r.isReuploader("kleyy"))
        assertFalse(r.isReuploader("Bones"))
        assertTrue(r.isIgnored("sc:1"))
        assertEquals(ManualPair("cowboyclicker", "doesnt matter", true), r.pair("sc:2"))
        assertNull(r.pair("sc:3")) // пустой артист — пары нет
        assertNull(LyricsRuleSet.parse("not json"))
        assertNull(LyricsRuleSet.parse("""{"ignore":"x"}"""))
        assertNotNull(LyricsRuleSet.parse("{}"))
    }

    @Test
    fun `parse rejects huge lists`() {
        val list = List(LyricsRuleSet.MAX_ENTRIES + 1) { "\"x\"" }.joinToString(",")
        assertNull(LyricsRuleSet.parse("""{"ignore":[$list]}"""))
    }

    @Test
    fun `misses expire and are forgotten`() {
        val rules = LyricsRules(remote = null)
        val t0 = rules.now()
        assertFalse(rules.missIsFresh("sc:1", t0))
        rules.rememberMiss("sc:1", t0)
        assertTrue(rules.missIsFresh("sc:1", t0 + 60_000))
        assertFalse(rules.missIsFresh("sc:1", t0 + LyricsRules.VARIANT_RECHECK_MS))
        rules.rememberMiss("sc:1", t0)
        rules.forgetMiss("sc:1")
        assertFalse(rules.missIsFresh("sc:1", t0))
    }

    @Test
    fun `remote rules replace and failure keeps the old ones`() {
        val good = FakeLyricsTransport { reply("""{"reuploaders":["juchen"]}""") }
        val rules = LyricsRules(remote = "https://example.invalid/lyrics-rules.json")
        runBlocking { rules.refreshIfDue(good) }
        assertTrue(rules.current.isReuploader("Juchen"))

        val broken = FakeLyricsTransport { reply("not json") }
        val other = LyricsRules(remote = "https://example.invalid/lyrics-rules.json", rules = rules.current)
        runBlocking { other.refreshIfDue(broken) }
        assertTrue(other.current.isReuploader("Juchen"))

        runBlocking { rules.refreshIfDue(good) } // второй раз в те же сутки файл не читаем
        assertEquals(1, good.requests.size)
    }

    @Test
    fun `rules come from the server first and fall back to the file`() {
        val remote = "https://example.invalid/lyrics-rules.json"
        val transport = FakeLyricsTransport { reply("""{"reuploaders":[]}""") }
        val rules = LyricsRules(remote = remote)
        rules.useServer(object : LyricsRuleSource {
            override suspend fun rules(): String? = """{"reuploaders":["juchen"]}"""
        })
        runBlocking { rules.refreshIfDue(transport) }
        assertTrue(rules.current.isReuploader("juchen"))
        assertTrue(transport.requests.isEmpty())

        val down = FakeLyricsTransport { reply("""{"reuploaders":["bato"]}""") }
        val other = LyricsRules(remote = remote)
        other.useServer(object : LyricsRuleSource {
            override suspend fun rules(): String? = null
        })
        runBlocking { other.refreshIfDue(down) }
        assertTrue(other.current.isReuploader("bato"))
    }
}
