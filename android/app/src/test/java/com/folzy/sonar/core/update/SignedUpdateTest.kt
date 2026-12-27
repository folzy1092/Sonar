package com.folzy.sonar.core.update

import android.content.SharedPreferences
import java.io.File
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SignedUpdateTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun `shared test vectors verify consistently across platforms`() {
        val vectors = Json.parseToJsonElement(File(System.getProperty("sonar.signingVectors")).readText()).jsonObject
        val keys = vectors.getValue("keys").jsonObject
        fun keysOf(role: String) = keys.getValue(role).jsonObject.values.map { it.jsonPrimitive.content }
        val trust = SignedUpdateVerifier(keysOf("artifact"), keysOf("decision"), vectors.string("origin"))
        for (entry in vectors.getValue("cases").jsonArray) {
            val vector = entry.jsonObject
            fun verify() = trust.verifyClaims(
                vector.getValue("manifest").toString(), vector.string("expected_platform"),
                vector.string("expected_channel"), vector.string("expected_audience"),
                vectors.getValue("now_ms").jsonPrimitive.long,
            )
            if (vector.getValue("valid").jsonPrimitive.boolean) {
                verify()
            } else {
                assertFailsWith<SignedUpdateException>(vector.string("name")) { verify() }
            }
        }
    }

    @Test
    fun `valid signed release accepts display fields and checks APK content`() {
        val feed = SyntheticFeed()
        val verified = feed.verify(feed.release())
        assertEquals(11, verified.build)
        assertEquals(100L, verified.publishedAt)
        assertEquals(false, verified.mandatory)
        val file = folder.newFile("Sonar.apk")
        file.writeBytes(feed.bytes)
        verified.verifyApk(file)
        file.writeBytes(feed.bytes.copyOf().apply { this[0] = 0 })
        assertFailsWith<SignedUpdateException> { verified.verifyApk(file) }
    }

    @Test
    fun `installed build and account are bound and Android cannot downgrade versionCode`() {
        val feed = SyntheticFeed()
        assertFailsWith<SignedUpdateException> { feed.verify(feed.release(), account = "other") }
        assertFailsWith<SignedUpdateException> { feed.verify(feed.release(), installed = 9) }
        assertFailsWith<SignedUpdateException> { feed.verify(feed.release(build = 10)) }
        assertFailsWith<SignedUpdateException> { feed.verify(feed.release(build = 9)) }
    }

    @Test
    fun `revision persists across instances and repeated decisions may refresh a download link`() {
        val feed = SyntheticFeed()
        val prefs = memoryPreferences()
        fun accept(store: SignedUpdateReplayStore, candidate: String) {
            store.accept(feed.verify(candidate), "member", "beta", 10, nowMs = 200)
        }
        accept(SignedUpdateReplayStore(prefs), feed.release(revision = 2))
        val reopened = SignedUpdateReplayStore(prefs)
        accept(reopened, feed.release(revision = 2, query = "t=fresh"))
        assertFailsWith<SignedUpdateException> { accept(reopened, feed.release(revision = 1)) }
        assertFailsWith<SignedUpdateException> { accept(reopened, feed.release(build = 12, revision = 2)) }
        assertFailsWith<SignedUpdateException> { accept(reopened, feed.release(revision = 2, fileChannel = "release")) }
        accept(reopened, feed.release(build = 12, revision = 3))
    }

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content

    private fun memoryPreferences(): SharedPreferences {
        val contents = mutableMapOf<String, String?>()
        val editor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
            when (method.name) {
                "putString" -> proxy.also { contents[args[0] as String] = args[1] as String? }
                "commit" -> true
                else -> error("Unexpected preferences editor method ${method.name}")
            }
        }
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getString" -> contents[args[0] as String] ?: args[1]
                "edit" -> editor
                else -> error("Unexpected preferences method ${method.name}")
            }
        } as SharedPreferences
    }
}
