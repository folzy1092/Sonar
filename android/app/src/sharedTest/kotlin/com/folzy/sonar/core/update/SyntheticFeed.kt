package com.folzy.sonar.core.update

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

/** Подписи существуют только в памяти одного теста. Подключается исключительно к тестовым сборкам. */
internal class SyntheticFeed(val bytes: ByteArray = "Фиктивный APK".encodeToByteArray()) {
    private val ci = Ed25519PrivateKeyParameters(SecureRandom())
    private val server = Ed25519PrivateKeyParameters(SecureRandom())
    private val trust = SignedUpdateVerifier(listOf(publicKey(ci)), listOf(publicKey(server)))

    fun verify(
        raw: String, account: String = "member", installed: Int = 10,
        channel: String = "beta", nowMs: Long = 200,
    ) = trust.verify(raw, account, channel, installed, nowMs)

    fun release(
        build: Int = 11,
        revision: Long = 1,
        query: String = "t=initial",
        fileChannel: String = "beta",
        mandatory: Boolean = false,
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
            put("mandatory", mandatory)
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
