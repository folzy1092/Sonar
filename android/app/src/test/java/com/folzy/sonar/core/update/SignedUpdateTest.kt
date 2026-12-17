package com.folzy.sonar.core.update

import android.content.SharedPreferences
import java.io.File
import java.lang.reflect.Proxy
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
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

    private class SyntheticFeed {
        val bytes = "Фиктивный APK".encodeToByteArray()
        private val ci = Ed25519PrivateKeyParameters(SecureRandom())
        private val server = Ed25519PrivateKeyParameters(SecureRandom())
        private val trust = SignedUpdateVerifier(listOf(publicKey(ci)), listOf(publicKey(server)))

        fun verify(raw: String, account: String = "member", installed: Int = 10) =
            trust.verify(raw, account, "beta", installed, nowMs = 200)

        fun release(
            build: Int = 11,
            revision: Long = 1,
            query: String = "t=initial",
            fileChannel: String = "beta",
        ): String {
            val id = "android-build-$build"
            val hash = sha256(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
            val artifact = buildJsonObject {
                put("platform", "android")
                put("id", id)
                put("sha256", hash)
                put("size", bytes.size)
                put("published_at", 100)
            }
            val decision = buildJsonObject {
                put("platform", "android")
                put("artifact_id", id)
                put("sha256", hash)
                put("channel", "beta")
                put("audience", SignedUpdateVerifier.audience("member", "beta", 10))
                put("mode", "pinned")
                put("mandatory", false)
                put("revision", revision)
                put("expires_at", 300)
                put("url", "https://try-sonar.ru/downloads/$fileChannel/$id/Sonar.apk?$query")
            }
            return buildJsonObject {
                put("artifact", jws("sonar-artifact+jws", artifact, ci))
                put("decision", jws("sonar-decision+jws", decision, server))
                put("notes", "Сборка для теста")
                put("version", "1.2.3")
                put("sections", buildJsonObject { put("added", "Изменение") })
            }.toString()
        }

        private fun jws(type: String, body: JsonObject, key: Ed25519PrivateKeyParameters): String {
            val header = buildJsonObject {
                put("alg", "EdDSA")
                put("kid", encode(sha256(key.generatePublicKey().encoded)))
                put("typ", type)
            }
            val input = "${encode(header.toString().encodeToByteArray())}.${encode(body.toString().encodeToByteArray())}"
            val signer = Ed25519Signer()
            signer.init(true, key)
            val buffer = input.encodeToByteArray()
            signer.update(buffer, 0, buffer.size)
            return "$input.${encode(signer.generateSignature())}"
        }

        private fun publicKey(key: Ed25519PrivateKeyParameters) = encode(key.generatePublicKey().encoded)
        private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    }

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
