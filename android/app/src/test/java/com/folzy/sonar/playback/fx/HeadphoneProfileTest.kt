package com.folzy.sonar.playback.fx

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.util.UnstableApi
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.playback.SoundState
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

@UnstableApi
class HeadphoneProfileTest {
    private val fixture by lazy {
        val file = generateSequence(File(".").canonicalFile) { it.parentFile }
            .map { File(it, "windows/src/player/headphones.fixture.json") }.first { it.isFile }
        SonarJson.parseToJsonElement(file.readText()).jsonObject
    }
    private val raw get() = fixture.getValue("profile").jsonObject
    private val model get() = checkNotNull(HeadphoneProfile.parse(raw))

    @Test fun sharedDesktopAndPhoneResponseMatchesMeasuredPcm() {
        val rate = fixture.getValue("sample_rate").jsonPrimitive.int
        val points = fixture.getValue("freqs").jsonArray
        val expected = fixture.getValue("expected_db").jsonArray
        val profile = model
        assertEquals(profile, HeadphoneProfile.stored(profile.encode()))
        val eq = Equalizer()
        eq.configureCurve(SoundState(eqEnabled = false, headphones = profile))
        eq.configure(AudioFormat(rate, 1, C.ENCODING_PCM_FLOAT))
        val input = ByteBuffer.allocateDirect(rate * 4).order(ByteOrder.nativeOrder())
        for ((i, point) in points.withIndex()) {
            val frequency = point.jsonPrimitive.double
            val db = expected[i].jsonPrimitive.double
            val curve = profile.preamp + profile.filters.sumOf {
                it.coefficients(rate.toDouble()).responseDb(frequency, rate.toDouble())
            }
            assertEquals(db, curve, .001, "curve $frequency")
            eq.flush(StreamMetadata.DEFAULT)
            input.clear()
            repeat(rate) { n -> input.putFloat((.1 * sin(2 * PI * frequency * n / rate)).toFloat()) }
            input.flip()
            eq.queueInput(input)
            val out = eq.output.order(ByteOrder.nativeOrder())
            var sum = 0.0
            repeat(rate) { n ->
                val x = out.float
                if (n >= rate / 2) sum += x * x
            }
            assertEquals(db, 10 * log10(sum / (.005 * rate / 2)), .01, "PCM $frequency")
        }
    }

    @Test fun invalidModelDoesNotBecomeAnAudioPlan() {
        assertNull(HeadphoneProfile.stored("oops"))
        assertNull(HeadphoneProfile.parse(JsonObject(raw + ("preamp_db" to JsonPrimitive("10")))))
        val first = raw.getValue("filters").jsonArray.first().jsonObject
        for ((k, v) in listOf("type" to JsonPrimitive("notch"), "fc" to JsonPrimitive(0),
            "q" to JsonPrimitive(0), "gain_db" to JsonPrimitive(30.1))) {
            assertNull(HeadphoneProfile.parse(JsonObject(raw + ("filters" to JsonArray(listOf(JsonObject(first + (k to v))))))))
        }
    }

    @Test fun explicitSearchUsesSharedPathsAndOfflineMakesNoRequests() = runBlocking {
        val previous = OfflineFlag.isOn
        val calls = mutableListOf<String>()
        val catalog = HeadphoneCatalog { path, params ->
            calls += path
            if (path == "eq/headphones") {
                assertEquals(listOf("q" to "HD 650"), params)
                JsonObject(mapOf("items" to JsonArray(listOf(raw, raw, JsonObject(raw + ("id" to JsonPrimitive("/")))))))
            } else raw
        }
        try {
            OfflineFlag.set(false)
            assertTrue(catalog.search(" ").isEmpty())
            val result = catalog.search("  HD 650 ").single()
            assertEquals(model, catalog.load(result))
            assertEquals(listOf("eq/headphones", "eq/headphones/" + model.id), calls)
            assertNull(catalog.load(result.copy(source = "other")))
            assertNull(catalog.load(result.copy(id = "../")))
            OfflineFlag.set(true)
            assertNull(catalog.load(result))
            assertTrue(catalog.search("HD 650").isEmpty())
            assertEquals(3, calls.size)
        } finally {
            OfflineFlag.set(previous)
        }
    }
}
