package com.folzy.sonar.core.onboarding

import com.folzy.sonar.core.onboarding.OnboardingCore.Step
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

/**
 * Ядро первого запуска — порт `windows/src/lib/onboarding-core.test.ts` и `ios/SonarTests/OnboardingCoreTests.swift`. Общий
 * пример — `windows/src/lib/onboarding.fixture.json`: правила сходятся с ПК и iPhone.
 */
class OnboardingCoreTest {
    private val fixture: JsonObject by lazy {
        // тесты бегут из `android/app`; репо — выше
        var folder: File? = File("").absoluteFile
        var found: File? = null
        while (folder != null && found == null) {
            found = File(folder, "windows/src/lib/onboarding.fixture.json").takeIf { it.exists() }
            folder = folder.parentFile
        }
        val file = assertNotNull(found, "onboarding.fixture.json не найден выше ${File("").absolutePath}")
        Json.parseToJsonElement(file.readText()).jsonObject
    }

    private fun cases(name: String): List<JsonObject> = fixture.getValue(name).jsonArray.map { it.jsonObject }

    private fun strings(element: JsonElement): List<String> = element.jsonArray.map { it.jsonPrimitive.content }

    @Test
    fun keysAndTipOrderMatchTheFixture() {
        val keys = fixture.getValue("keys").jsonObject
        assertEquals(keys.getValue("done").jsonPrimitive.content, OnboardingCore.DONE_KEY)
        assertEquals(keys.getValue("tips").jsonPrimitive.content, OnboardingCore.TIPS_KEY)
        assertEquals(strings(fixture.getValue("tipOrder")), OnboardingCore.tipIds)
        assertTrue(OnboardingCore.tipIds.size <= 6)
    }

    @Test
    fun startStepMatchesTheFixture() {
        val rows = cases("startStep")
        assertTrue(rows.isNotEmpty())
        for (row in rows) {
            val input = row.getValue("input").jsonObject
            val start = OnboardingCore.StartInput(
                signedIn = input.getValue("signedIn").jsonPrimitive.boolean,
                serverReachable = input.getValue("serverReachable").jsonPrimitive.boolean,
                isNewAccount = input.getValue("isNewAccount").jsonPrimitive.boolean,
                connectedServices = input.getValue("connectedServices").jsonPrimitive.int,
                done = input.getValue("done").jsonPrimitive.boolean,
                offline = input.getValue("offline").jsonPrimitive.boolean,
            )
            val expected = Step.fromRaw(row.getValue("expect").jsonPrimitive.content)
            assertEquals(expected, OnboardingCore.startStep(start), row.getValue("name").jsonPrimitive.content)
        }
    }

    @Test
    fun canContinueFromServiceMatchesTheFixture() {
        val rows = cases("canContinueFromService")
        assertTrue(rows.isNotEmpty())
        for (row in rows) {
            assertEquals(
                row.getValue("expect").jsonPrimitive.boolean,
                OnboardingCore.canContinueFromService(row.getValue("connected").jsonPrimitive.int),
                row.getValue("name").jsonPrimitive.content,
            )
        }
    }

    @Test
    fun nextTipMatchesTheFixture() {
        val rows = cases("nextTip")
        assertTrue(rows.isNotEmpty())
        for (row in rows) {
            val visible = strings(row.getValue("visible")).toSet()
            val expect = row.getValue("expect")
            assertEquals(
                if (expect is JsonNull) null else expect.jsonPrimitive.content,
                OnboardingCore.nextTip(strings(row.getValue("seen"))) { it in visible },
                row.getValue("name").jsonPrimitive.content,
            )
        }
    }

    @Test
    fun markSeenMatchesTheFixtureAndKeepsTheSourceList() {
        val rows = cases("markSeen")
        assertTrue(rows.isNotEmpty())
        for (row in rows) {
            val seen = strings(row.getValue("seen"))
            val before = seen.toList()
            val result = OnboardingCore.markSeen(seen, row.getValue("id").jsonPrimitive.content)
            assertEquals(strings(row.getValue("expect")), result, row.getValue("name").jsonPrimitive.content)
            assertEquals(before, seen, "исходный список не меняется")
        }
    }

    @Test
    fun parseTipsMatchesTheFixture() {
        val rows = cases("parseTips")
        assertTrue(rows.isNotEmpty())
        for (row in rows) {
            assertEquals(
                strings(row.getValue("expect")),
                OnboardingCore.parseSeenTips(row.getValue("raw").jsonPrimitive.contentOrNull),
                row.getValue("name").jsonPrimitive.content,
            )
        }
    }

    @Test
    fun skipAllSetsDone() {
        assertTrue(OnboardingCore.skipAll())
    }

    @Test
    fun encodedTipsRoundTripAsCompactJson() {
        assertEquals("""["mix","sync"]""", OnboardingCore.encodeSeenTips(listOf("mix", "sync")))
        assertEquals("[]", OnboardingCore.encodeSeenTips(emptyList()))
        assertEquals(listOf("mix", "sync"), OnboardingCore.parseSeenTips(OnboardingCore.encodeSeenTips(listOf("mix", "sync"))))
    }

    @Test
    fun stepNamesRoundTripThroughRawValues() {
        for (step in Step.entries) assertEquals(step, Step.fromRaw(step.raw))
        assertEquals(Step.Hidden, Step.fromRaw("none"))
        assertNull(Step.fromRaw("hidden"))
    }
}
