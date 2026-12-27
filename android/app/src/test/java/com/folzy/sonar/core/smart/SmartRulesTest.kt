package com.folzy.sonar.core.smart

import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Test

/** Те же случаи, что `ios/SonarTests/SmartRulesTests.swift` (и `smart.test.ts` на ПК), плюс настроение. */
class SmartRulesTest {
    private val day = SmartEngine.DAY
    private val now = 1_000 * day

    private fun track(ref: String, artist: String, title: String = "T", durationMs: Int = 60_000) =
        Track(ref = ref, title = title, artist = artist, durationMs = durationMs)

    private fun cands(tracks: List<Track>, added: List<Long>? = null, moods: Map<String, List<String>> = emptyMap()) =
        tracks.mapIndexed { i, t -> SmartCandidate(t, added?.get(i) ?: 0, moods[t.ref] ?: emptyList()) }

    private fun history(vararg rows: Pair<String, Long>) = SmartHistory(rows.toList())

    private fun refs(rules: SmartRules, list: List<SmartCandidate>, h: SmartHistory = SmartHistory(emptyList())): List<String> =
        SmartEngine.evaluate(rules, list, h, now).map { it.ref }

    private fun rules(vararg conditions: SmartCondition, match: SmartMatch = SmartMatch.All, sort: SmartSort? = null, limit: Int? = null) =
        SmartRules(source = SmartSource.Liked, match = match, conditions = conditions.toList(), sort = sort, limit = limit)

    // region Условия

    @Test
    fun historyTemplatesHandleEmptyLogAndOffsetChange() {
        val templates = SmartTemplate.all.associate { it.id to it.rules }
        val list = cands(listOf(track("sc:1", "A"), track("sc:2", "B"), track("sc:3", "C")))
        val at = java.time.OffsetDateTime.parse("2025-03-30T03:00:00+02:00").toInstant().toEpochMilli()
        val edge = java.time.OffsetDateTime.parse("2025-01-29T02:00:00+01:00").toInstant().toEpochMilli()
        assertEquals(60 * day, at - edge)
        val h = SmartHistory(listOf("sc:1" to edge - 1, "sc:2" to edge), setOf("sc:1"))
        fun matches(id: String, history: SmartHistory) =
            SmartEngine.evaluate(templates.getValue(id), list, history, at).map { it.ref }
        assertEquals(listOf("sc:1"), matches("forgotten", h))
        assertEquals(listOf("sc:2"), matches("no_skips", h))
        assertEquals(listOf("sc:3"), matches("unplayed", h))
        assertEquals(emptyList(), matches("forgotten", history()))
        assertEquals(emptyList(), matches("no_skips", history()))
        assertEquals(listOf("sc:1", "sc:2", "sc:3"), matches("unplayed", history()))
        val clean = templates.getValue("no_skips")
        assertEquals(clean, SmartRulesJson.decode(SmartRulesJson.encode(clean)))
    }

    @Test
    fun playsCountsOnlyInsideWindow() {
        val list = cands(listOf(track("sc:1", "A"), track("sc:2", "B")))
        val h = history("sc:1" to now - day, "sc:1" to now - 2 * day, "sc:1" to now - 40 * day, "sc:2" to now - 40 * day)
        assertEquals(listOf("sc:1"), refs(rules(SmartCondition.Plays(30, SmartCmp.Gte, 2)), list, h))
        assertEquals(listOf("sc:1", "sc:2"), refs(rules(SmartCondition.Plays(null, SmartCmp.Gte, 1)), list, h), "без окна — за всё время")
        assertEquals(listOf("sc:2"), refs(rules(SmartCondition.Plays(0, SmartCmp.Lte, 1)), list, h), "0 дней — тоже за всё время")
    }

    @Test
    fun neverPlayedCountsAsLongAgo() {
        val list = cands(listOf(track("sc:1", "A"), track("sc:2", "B"), track("sc:3", "C")))
        val h = history("sc:1" to now - 90 * day, "sc:2" to now - 5 * day)
        assertEquals(listOf("sc:1", "sc:3"), refs(rules(SmartCondition.LastPlayed(SmartWhen.Before, 60)), list, h))
        assertEquals(listOf("sc:2"), refs(rules(SmartCondition.LastPlayed(SmartWhen.After, 60)), list, h))
    }

    @Test
    fun addedServiceArtistAndDuration() {
        val a = track("sc:1", "Daft Punk", durationMs = 100_000)
        val b = track("ym:2", "Punk Rockers", durationMs = 300_000)
        val c = track("ym:3", "Other", durationMs = 200_000)
        val list = cands(listOf(a, b, c), added = listOf(now - 3 * day, now - 20 * day, now))

        assertEquals(listOf("sc:1", "ym:3"), refs(rules(SmartCondition.Added(14)), list))
        assertEquals(listOf("ym:2", "ym:3"), refs(rules(SmartCondition.Service(SmartIs.Is, "ym")), list))
        assertEquals(listOf("sc:1"), refs(rules(SmartCondition.Service(SmartIs.Not, "ym")), list))
        assertEquals(listOf("sc:1", "ym:2"), refs(rules(SmartCondition.Artist(SmartIs.Is, " punk ")), list), "без учёта регистра, часть имени")
        assertEquals(listOf("ym:3"), refs(rules(SmartCondition.Artist(SmartIs.Not, "punk")), list))
        assertEquals(listOf("ym:2", "ym:3"), refs(rules(SmartCondition.Duration(SmartCmp.Gte, 200)), list), "длительность — в секундах")
        assertEquals(listOf("sc:1"), refs(rules(SmartCondition.Duration(SmartCmp.Lte, 100)), list))
    }

    @Test
    fun moodMatchesOwnTags() {
        val list = cands(
            listOf(track("sc:1", "A"), track("sc:2", "B"), track("sc:3", "C")),
            moods = mapOf("sc:1" to listOf("sad", "night"), "sc:2" to listOf("run")),
        )
        assertEquals(listOf("sc:1"), refs(rules(SmartCondition.Mood(SmartIs.Is, "sad")), list))
        assertEquals(listOf("sc:2", "sc:3"), refs(rules(SmartCondition.Mood(SmartIs.Not, "sad")), list), "«не» — и без тегов вообще")
        assertEquals(listOf("sc:1", "sc:2"), refs(rules(SmartCondition.Mood(SmartIs.Is, "sad"), SmartCondition.Mood(SmartIs.Is, "run"), match = SmartMatch.Any), list))
    }

    @Test
    fun nestedLogicRoundTripAndReasons() {
        val r = rules(SmartCondition.Service(SmartIs.Is, "sc"), SmartCondition.Service(SmartIs.Is, "ym"),
            SmartCondition.Plays(null, SmartCmp.Gte, 1)).setCode(1, 2).setCode(2, -1)
        assertEquals(2, r.v)
        assertEquals(r, SmartRulesJson.decode(SmartRulesJson.encode(r.normalized)))
        val list = cands(listOf("sc:1", "sc:2", "ym:3", "sp:4").map { track(it, "A") })
        val h = history("sc:2" to now)
        assertEquals(listOf("sc:1", "ym:3"), refs(r, list, h))
        assertEquals(listOf(2, 3), SmartEngine.reasons(r, list[2], h, now))
        assertEquals(listOf(1, -1), r.removeAt(0).logic)
        assertEquals(1, r.removeAt(0).setCode(1,1).v)
        for (values in listOf(listOf(2,1,1), listOf(1,2,3), listOf(1,0,1), listOf(1), emptyList()))
            assertTrue(SmartEngine.problem(r.copy(logic = values)) != null)
    }

    @Test
    fun matchAllOrAnyAndEmptyConditions() {
        val list = cands(listOf(track("sc:1", "A"), track("ym:2", "B"), track("ym:3", "A")))
        val conditions = arrayOf(SmartCondition.Service(SmartIs.Is, "ym"), SmartCondition.Artist(SmartIs.Is, "A"))
        assertEquals(listOf("ym:3"), refs(rules(*conditions, match = SmartMatch.All), list))
        assertEquals(listOf("sc:1", "ym:2", "ym:3"), refs(rules(*conditions, match = SmartMatch.Any), list))
        assertEquals(listOf("sc:1", "ym:2", "ym:3"), refs(rules(), list), "без условий — весь источник")
    }

    @Test
    fun duplicatesDroppedFirstWins() {
        val list = cands(listOf(track("sc:1", "A"), track("sc:1", "A"), track("sc:2", "B")))
        assertEquals(listOf("sc:1", "sc:2"), refs(rules(), list))
    }

    // endregion

    // region Порядок и лимит

    @Test
    fun sortIsStableBothWays() {
        val list = cands(listOf(track("sc:1", "A"), track("sc:2", "B"), track("sc:3", "C"), track("sc:4", "D")))
        val h = history("sc:2" to now - day, "sc:2" to now - 2 * day, "sc:4" to now - day, "sc:4" to now - 3 * day)
        assertEquals(listOf("sc:2", "sc:4", "sc:1", "sc:3"), refs(rules(sort = SmartSort(SmartSortBy.Plays)), list, h), "при равенстве — порядок источника")
        assertEquals(listOf("sc:1", "sc:3", "sc:2", "sc:4"), refs(rules(sort = SmartSort(SmartSortBy.Plays, desc = false)), list, h))
    }

    @Test
    fun sortByTextLastPlayedAndWindow() {
        val list = cands(listOf(track("sc:1", "b", "Zeta"), track("sc:2", "A", "alpha"), track("sc:3", "c", "Mid")))
        assertEquals(listOf("sc:2", "sc:3", "sc:1"), refs(rules(sort = SmartSort(SmartSortBy.Title, desc = false)), list))
        assertEquals(listOf("sc:2", "sc:1", "sc:3"), refs(rules(sort = SmartSort(SmartSortBy.Artist, desc = false)), list))

        val h = history("sc:1" to now - 50 * day, "sc:1" to now - 51 * day, "sc:1" to now - 52 * day, "sc:3" to now - day)
        assertEquals(listOf("sc:2", "sc:1", "sc:3"), refs(rules(sort = SmartSort(SmartSortBy.LastPlayed, desc = false)), list, h), "не слушал — раньше всех")
        assertEquals(listOf("sc:3", "sc:1", "sc:2"), refs(rules(sort = SmartSort(SmartSortBy.Plays, days = 30)), list, h), "старые прослушивания вне окна не считаются")
    }

    @Test
    fun sortByAddedAndDuration() {
        val list = cands(
            listOf(track("sc:1", "A", durationMs = 300_000), track("sc:2", "B", durationMs = 100_000), track("sc:3", "C", durationMs = 200_000)),
            added = listOf(10, 30, 20),
        )
        assertEquals(listOf("sc:2", "sc:3", "sc:1"), refs(rules(sort = SmartSort(SmartSortBy.Added)), list), "новее — выше")
        assertEquals(listOf("sc:2", "sc:3", "sc:1"), refs(rules(sort = SmartSort(SmartSortBy.Duration, desc = false)), list))
    }

    @Test
    fun limitIsClamped() {
        val list = cands((1..5).map { track("sc:$it", "A") })
        assertEquals(listOf("sc:1", "sc:2"), refs(rules(limit = 2), list))
        assertEquals(listOf("sc:1"), refs(rules(limit = 0), list), "меньше 1 — 1")
        assertEquals(5, refs(rules(limit = 5000), list).size)
    }

    // endregion

    // region Проверка правил

    @Test
    fun problems() {
        assertNull(SmartEngine.problem(SmartRules.blank))
        assertEquals("Правила из новой версии Sonar", SmartEngine.problem(SmartRules.blank.copy(v = 2)))
        assertEquals("Выбери плейлист", SmartEngine.problem(SmartRules(source = SmartSource.Playlist(" "))))
        assertEquals("Впиши исполнителя", SmartEngine.problem(rules(SmartCondition.Artist(SmartIs.Is, "  "))))
        assertEquals("Выбери сервис", SmartEngine.problem(rules(SmartCondition.Service(SmartIs.Is, "nope"))))
        assertNull(SmartEngine.problem(rules(SmartCondition.Service(SmartIs.Is, "ym"))))
        assertEquals("Выбери настроение", SmartEngine.problem(rules(SmartCondition.Mood(SmartIs.Is, "angry"))))
        assertNull(SmartEngine.problem(rules(SmartCondition.Mood(SmartIs.Is, "sad"))))
        val many = SmartRules(source = SmartSource.Liked, conditions = List(SmartRules.MAX_CONDITIONS + 1) { SmartCondition.Added(1) })
        assertEquals("Слишком много условий", SmartEngine.problem(many))
    }

    @Test
    fun normalizedClampsWithoutChangingOriginal() {
        val raw = SmartRules(
            source = SmartSource.Liked,
            conditions = listOf(
                SmartCondition.Plays(0, SmartCmp.Gte, -3),
                SmartCondition.LastPlayed(SmartWhen.Before, 99_999),
                SmartCondition.Added(0),
                SmartCondition.Artist(SmartIs.Is, "  Muse "),
                SmartCondition.Duration(SmartCmp.Lte, 999_999),
            ),
            sort = SmartSort(SmartSortBy.Title, days = 30),
            limit = 0,
        )
        val clean = raw.normalized
        assertEquals(
            listOf(
                SmartCondition.Plays(null, SmartCmp.Gte, 0),
                SmartCondition.LastPlayed(SmartWhen.Before, SmartRules.MAX_DAYS),
                SmartCondition.Added(1),
                SmartCondition.Artist(SmartIs.Is, "Muse"),
                SmartCondition.Duration(SmartCmp.Lte, 24 * 3600),
            ),
            clean.conditions,
        )
        assertNull(clean.sort?.days, "окно — только у сортировки по прослушиваниям")
        assertNull(clean.limit, "0 — без лимита")
        assertEquals(0, raw.limit, "исходник не меняется")
        assertEquals(SmartRules.MAX_LIMIT, SmartRules(source = SmartSource.Liked, limit = 9_999).normalized.limit)
    }

    // endregion

    // region JSON

    private fun parse(text: String) = Json.parseToJsonElement(text)

    @Test
    fun jsonMatchesPc() {
        val pc = """
        {"v":1,"source":{"kind":"playlist","id":"pl_1"},"match":"any","conditions":[
          {"field":"plays","days":30,"op":"gte","value":5},{"field":"last_played","op":"before","days":60},
          {"field":"added","days":14},{"field":"service","op":"not","value":"sc"},
          {"field":"artist","op":"is","value":"Muse"},{"field":"duration","op":"lte","value":180},
          {"field":"mood","op":"is","value":"sad"}],
          "sort":{"by":"last_played","desc":false},"limit":50}
        """
        val rules = assertNotNull(SmartRulesJson.decode(parse(pc)))
        assertEquals(SmartSource.Playlist("pl_1"), rules.source)
        assertEquals(SmartMatch.Any, rules.match)
        assertEquals(
            listOf(
                SmartCondition.Plays(30, SmartCmp.Gte, 5),
                SmartCondition.LastPlayed(SmartWhen.Before, 60),
                SmartCondition.Added(14),
                SmartCondition.Service(SmartIs.Not, "sc"),
                SmartCondition.Artist(SmartIs.Is, "Muse"),
                SmartCondition.Duration(SmartCmp.Lte, 180),
                SmartCondition.Mood(SmartIs.Is, "sad"),
            ),
            rules.conditions,
        )
        assertEquals(SmartSort(SmartSortBy.LastPlayed, desc = false), rules.sort)
        assertEquals(50, rules.limit)
        assertEquals(rules, SmartRulesJson.decode(SmartRulesJson.encode(rules)), "туда и обратно")
    }

    @Test
    fun jsonKeysMatchPcSchema() {
        val encoded: JsonObject = SmartRulesJson.encode(SmartRules(source = SmartSource.Played, conditions = listOf(SmartCondition.Added(3)), limit = 7))
        assertEquals(setOf("v", "source", "match", "conditions", "sort", "limit"), encoded.keys)
        assertEquals("played", encoded["source"]!!.jsonObject["kind"].toString().trim('"'))
    }

    @Test
    fun jsonDefaultsAndUnknownField() {
        val short = assertNotNull(SmartRulesJson.decode(parse("""{"v":1,"source":{"kind":"liked"},"sort":{"by":"plays"}}""")))
        assertEquals(SmartMatch.All, short.match)
        assertTrue(short.conditions.isEmpty())
        assertEquals(true, short.sort?.desc, "по умолчанию — сначала больше")

        assertNull(SmartRulesJson.decode(parse("""{"v":1,"source":{"kind":"liked"},"conditions":[{"field":"weather","value":"sad"}]}""")))
        assertNull(SmartRulesJson.decode(parse("""{"v":1,"source":{"kind":"stars"}}""")))
        assertNull(SmartRulesJson.decode(parse("""{"source":{"kind":"liked"}}""")), "без версии")
        assertNull(SmartRulesJson.decode(parse("[]")))
    }

    // endregion

    // region Шаблоны

    @Test
    fun templatesAreValidAndMatchSpec() {
        assertEquals(listOf("forgotten", "month_top", "barely", "worn_out", "new_liked", "unplayed", "no_skips"), SmartTemplate.all.map { it.id })
        for (template in SmartTemplate.all) {
            assertNull(SmartEngine.problem(template.rules), template.id)
            assertEquals(template.rules, template.rules.normalized, "шаблон ${template.id} уже в границах")
        }
        val list = cands(listOf(track("sc:1", "A"), track("sc:2", "B")), added = listOf(now - 100 * day, now - 2 * day))
        val h = SmartHistory(listOf("sc:1" to now - 70 * day) + (0 until 10).map { "sc:2" to now - it * day })
        val byId = SmartTemplate.all.associate { it.id to it.rules }
        assertEquals(listOf("sc:1"), refs(byId.getValue("forgotten"), list, h), "60+ дней не слушал")
        assertEquals(listOf("sc:1"), refs(byId.getValue("barely"), list, h), "2 раза и меньше")
        assertEquals(listOf("sc:2"), refs(byId.getValue("worn_out"), list, h), "10+ за 30 дней")
        assertEquals(listOf("sc:2"), refs(byId.getValue("new_liked"), list, h), "добавлен за 14 дней")
        assertEquals(listOf("sc:2"), refs(byId.getValue("month_top"), list, h))
    }

    @Test
    fun everyFieldHasValidDefault() {
        for (field in SmartField.entries) {
            val condition = field.makeDefault()
            assertEquals(field.raw, condition.field)
            val rules = rules(condition)
            if (field == SmartField.Artist) {
                assertEquals("Впиши исполнителя", SmartEngine.problem(rules), "пустой исполнитель — надо вписать")
            } else {
                assertNull(SmartEngine.problem(rules), field.raw)
            }
        }
    }

    // endregion

    // region Источники

    @Test
    fun playedSourceOrderAndAddedIsFirstPlay() {
        val tracks = mapOf("sc:1" to track("sc:1", "A"), "sc:2" to track("sc:2", "B"), "sc:3" to track("sc:3", "C"))
        val h = history("sc:1" to now - 10 * day, "sc:1" to now - day, "sc:2" to now - day, "sc:3" to now - 5 * day, "sc:9" to now)
        val list = SmartSources.candidates(SmartSource.Played, emptyList(), emptyMap(), emptyList(), tracks, h)
        assertEquals(listOf("sc:1", "sc:2", "sc:3"), list?.map { it.track.ref }, "последние сверху, равные — по ref; без трека — пропуск")
        assertEquals(now - 10 * day, list?.first()?.addedAt, "добавлен — первое прослушивание")
    }

    @Test
    fun likedSourceUsesLikedAt() {
        val liked = listOf(track("sc:1", "A"), track("sc:2", "B"))
        val list = SmartSources.candidates(SmartSource.Liked, liked, mapOf("sc:1" to 42L), emptyList(), emptyMap(), SmartHistory(emptyList()))
        assertEquals(listOf(42L, 0L), list?.map { it.addedAt }, "дата лайка неизвестна — 0")
    }

    @Test
    fun missingPlaylistAndUnreadableRules() {
        val none = SmartHistory(emptyList())
        val gone = SmartPlaylistDef("sm_1", "X", SmartRulesJson.encode(SmartRules(source = SmartSource.Playlist("gone"))), 0, 0)
        assertEquals(SmartOutcome.SourceMissing, SmartSources.run(gone, emptyList(), emptyMap(), emptyList(), emptyMap(), none, now))

        val future = SmartPlaylistDef("sm_2", "Y", SmartRulesJson.encode(SmartRules.blank.copy(v = 2)), 0, 0)
        assertNull(future.parsed)
        assertEquals(SmartOutcome.Invalid, SmartSources.run(future, emptyList(), emptyMap(), emptyList(), emptyMap(), none, now))
    }

    @Test
    fun runPassesMoodsToConditions() {
        val liked = listOf(track("sc:1", "A"), track("sc:2", "B"))
        val def = SmartPlaylistDef("sm_1", "X", SmartRulesJson.encode(rules(SmartCondition.Mood(SmartIs.Is, "chill"))), 0, 0)
        val outcome = SmartSources.run(def, liked, emptyMap(), emptyList(), emptyMap(), SmartHistory(emptyList()), now, moods = mapOf("sc:2" to listOf("chill")))
        assertEquals(listOf("sc:2"), outcome.tracks.map { it.ref })
    }

    // endregion
}
