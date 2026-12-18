package com.folzy.sonar.core.update

import android.content.Context
import android.content.SharedPreferences
import com.folzy.sonar.BuildConfig
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

class SignedUpdateException internal constructor(message: String) : IllegalArgumentException(message)

/** Проверенные поля выпуска. */
class VerifiedSignedUpdate internal constructor(
    val build: Int,
    val artifactId: String,
    val publishedAt: Long,
    val size: Long,
    val sha256: String,
    val pinned: Boolean,
    val mandatory: Boolean,
    val channel: String,
    val audience: String,
    val revision: Long,
    val expiresAt: Long,
    val downloadUrl: String,
) {
    /** Проверять на IO-диспетчере до передачи файла системному установщику. */
    fun verifyApk(file: File) {
        val digest = MessageDigest.getInstance("SHA-256")
        var sizeRead = 0L
        try {
            file.inputStream().use { stream ->
                val chunk = ByteArray(128 * 1024)
                while (true) {
                    val count = stream.read(chunk)
                    if (count < 0) break
                    sizeRead += count
                    valid(sizeRead <= size, "Неверный размер APK")
                    digest.update(chunk, 0, count)
                }
            }
        } catch (_: IOException) {
            throw SignedUpdateException("Не удалось проверить APK")
        }
        valid(sizeRead == size && digest.digest().hex() == sha256, "Неверные размер или контрольная сумма APK")
    }
}

/** Правила решения, у которого срок мог кончиться, пока качался файл. Чистые функции: проверяются юнит-тестами на JVM. */
object SignedDecisionRules {
    fun isExpired(decision: VerifiedSignedUpdate, nowMs: Long): Boolean = decision.expiresAt <= nowMs

    /** Тот же файл: артефакт, SHA-256 и размер совпали (ревизия, срок и ссылка у свежего решения могут быть другими). */
    fun sameArtifact(downloaded: VerifiedSignedUpdate, fresh: VerifiedSignedUpdate): Boolean =
        downloaded.artifactId == fresh.artifactId && downloaded.sha256 == fresh.sha256 && downloaded.size == fresh.size

    /** Свежее решение для скачанного файла; `null` — решения нет или оно про другой файл (отменено или заменено). */
    fun renewed(downloaded: VerifiedSignedUpdate, fresh: VerifiedSignedUpdate?): VerifiedSignedUpdate? =
        fresh?.takeIf { sameArtifact(downloaded, it) }
}

/** Compact JWS EdDSA (RFC 7515/8037); в Android 8 подпись проверяет lightweight API Bouncy Castle. */
class SignedUpdateVerifier internal constructor(
    artifactKeys: List<String>,
    decisionKeys: List<String>,
    downloadOrigin: String = "https://try-sonar.ru",
) {
    private val trustedArtifacts = keys(artifactKeys)
    private val trustedDecisions = keys(decisionKeys)
    private val origin = httpsUri(downloadOrigin)

    init {
        valid(trustedArtifacts.keys.intersect(trustedDecisions.keys).isEmpty(), "Ключи ролей обновления совпадают")
        valid(origin.rawPath in listOf("", "/") && origin.rawQuery == null, "Неверный адрес обновления")
    }

    fun verify(
        raw: String,
        accountId: String?,
        channel: String,
        installedBuild: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): VerifiedSignedUpdate {
        valid(installedBuild > 0, "Неизвестен номер установленной сборки")
        val claims = verifyClaims(raw, "android", channel, audience(accountId, channel, installedBuild), nowMs)
        val build = claims.id.removePrefix("android-build-").toInt()
        valid(build > installedBuild, "Эту сборку нельзя установить поверх текущей версии Android")
        return VerifiedSignedUpdate(
            build, claims.id, claims.publishedAt, claims.size, claims.sha256, claims.pinned,
            claims.mandatory, claims.channel, claims.audience, claims.revision, claims.expiresAt,
            claims.downloadUrl,
        )
    }

    /**
     * Данные другого подписанного документа ключом РЕШЕНИЙ (флаги функций, `core/flags/RemoteFlags.kt`): подпись и `typ`
     * проверены, разбор — на вызывающем. Обновлений не касается.
     */
    internal fun verifiedDecisionBody(token: String, purpose: String): String = verifiedBody(token, purpose, trustedDecisions)

    internal data class Claims(
        val id: String,
        val publishedAt: Long,
        val size: Long,
        val sha256: String,
        val pinned: Boolean,
        val mandatory: Boolean,
        val channel: String,
        val audience: String,
        val revision: Long,
        val expiresAt: Long,
        val downloadUrl: String,
    )

    /** Проверяется на одних тестовых векторах с остальными клиентами. */
    internal fun verifyClaims(
        raw: String,
        expectedPlatform: String,
        expectedChannel: String,
        expectedAudience: String,
        nowMs: Long,
    ): Claims {
        valid(raw.length <= 131_072, "Слишком большой манифест обновления")
        // Внешний объект включает поля интерфейса. Решение опирается только на две проверенные подписи.
        val envelope = parseEnvelope(raw)
        val artifact = verifyJws(envelope.jws("artifact"), "sonar-artifact+jws", trustedArtifacts)
        val decision = verifyJws(envelope.jws("decision"), "sonar-decision+jws", trustedDecisions)
        valid(artifact.keys == ARTIFACT_FIELDS && decision.keys == DECISION_FIELDS, "Неверные данные обновления")
        val tag = artifact.text("id")
        val hash = artifact.text("sha256")
        val channel = decision.text("channel")
        val audience = decision.text("audience")
        val mode = decision.text("mode")
        val file = FILES[expectedPlatform]
        valid(
            file != null && artifact.text("platform") == expectedPlatform && decision.text("platform") == expectedPlatform &&
                tag.length <= 96 && tag.startsWith("$expectedPlatform-") && TAG.matches(tag) &&
                decision.text("artifact_id") == tag && HASH.matches(hash) && decision.text("sha256") == hash &&
                channel == expectedChannel && audience == expectedAudience && AUDIENCE.matches(audience) &&
                (mode == "normal" || mode == "pinned"),
            "Решение не соответствует сборке или запрошенной области",
        )
        val size = artifact.positiveLong("size")
        val expiresAt = decision.positiveLong("expires_at")
        valid(size <= 200L * 1024 * 1024 && expiresAt > nowMs, "Неверный размер или срок действия выпуска")
        val url = decision.text("url")
        validateDownloadUrl(url, tag, checkNotNull(file), channel)
        return Claims(
            tag, artifact.positiveLong("published_at"), size, hash, mode == "pinned",
            decision["mandatory"] as? Boolean ?: throw SignedUpdateException("Неверная обязательность выпуска"),
            channel, audience, decision.positiveLong("revision"), expiresAt, url,
        )
    }

    private fun validateDownloadUrl(raw: String, tag: String, file: String, channel: String) {
        val uri = httpsUri(raw)
        val path = uri.rawPath.split('/')
        val requestedRank = CHANNELS.indexOf(channel)
        valid(
            uri.host.equals(origin.host, ignoreCase = true) && uri.httpsPort == origin.httpsPort &&
                path.size == 5 && path[0].isEmpty() && path[1] == "downloads" && path[3] == tag && path[4] == file &&
                CHANNELS.indexOf(path[2]) in 0..requestedRank,
            "Адрес не соответствует сборке",
        )
    }

    companion object {
        internal val ARTIFACT_FIELDS = setOf("platform", "id", "published_at", "size", "sha256")
        private val DECISION_FIELDS = setOf(
            "platform", "artifact_id", "sha256", "channel", "audience", "mode", "mandatory", "revision", "expires_at", "url",
        )
        private val CHANNELS = listOf("release", "beta", "dev")
        private val FILES = mapOf("windows" to "Sonar-setup.exe", "ios" to "Sonar.ipa", "android" to "Sonar.apk")
        private val TAG = Regex("""(?:windows-v[0-9]+\.[0-9]+\.[0-9]+[0-9A-Za-z.+-]{0,32}|(?:ios|android)-build-[0-9]{1,9})""")
        private val HASH = Regex("[0-9a-f]{64}")
        private val AUDIENCE = Regex("[A-Za-z0-9._:-]{1,128}")

        /** Пустые списки оставляют прежний режим; неполная или неверная конфигурация закрывает путь обновления. */
        fun configuration(): SignedUpdateVerifier? {
            val artifact = BuildConfig.SONAR_UPDATE_CI_PUBLIC_KEYS
            val decision = BuildConfig.SONAR_UPDATE_DECISION_PUBLIC_KEYS
            if (artifact.isBlank() && decision.isBlank()) return null
            return SignedUpdateVerifier(artifact.split(','), decision.split(','))
        }

        internal fun audience(accountId: String?, channel: String, installedBuild: Int): String {
            val subject = accountId?.let { "account:$it" } ?: "guest"
            val scope = "sonar-update-v1\u0000$subject\u0000android\u0000$channel\u0000$installedBuild"
            return MessageDigest.getInstance("SHA-256").digest(scope.encodeToByteArray()).hex()
        }

        private fun parseEnvelope(raw: String): JsonObject =
            runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                ?: throw SignedUpdateException("Неверный манифест обновления")

        private fun JsonObject.jws(name: String): String =
            (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw SignedUpdateException("Неверное поле манифеста обновления")

        private val URI.httpsPort: Int get() = if (port == -1) 443 else port

        private fun httpsUri(raw: String): URI {
            valid(raw.startsWith("https://") && raw.length <= 2048 &&
                raw.all { it in '!'..'~' && it != '\\' && it != '#' }, "Неверный адрес обновления")
            val uri = runCatching { URI(raw) }.getOrNull()
                ?: throw SignedUpdateException("Неверный адрес обновления")
            valid(uri.host != null && uri.rawUserInfo == null && !uri.rawAuthority.endsWith(':') &&
                uri.port in -1..65535 && uri.port != 0, "Неверный адрес обновления")
            return uri
        }

        internal fun keys(configured: List<String>): Map<String, Ed25519PublicKeyParameters> {
            valid(configured.isNotEmpty(), "Пустой список ключей обновления")
            val trusted = mutableMapOf<String, Ed25519PublicKeyParameters>()
            for (encoded in configured) {
                val raw = decodeBase64Url(encoded.trim())
                valid(raw.size == 32, "Неверный ключ обновления")
                val kid = encodeBase64Url(MessageDigest.getInstance("SHA-256").digest(raw))
                val key = Ed25519PublicKeyParameters(raw, 0)
                valid(trusted.put(kid, key) == null, "Ключ обновления указан дважды")
            }
            return trusted
        }

        internal fun verifyJws(token: String, purpose: String, keys: Map<String, Ed25519PublicKeyParameters>): Map<String, Any> =
            JwsObject(verifiedBody(token, purpose, keys)).parse()

        /** Заголовок, подпись и `typ` проверены; результат — текст данных (UTF-8) для разбора вызывающим. */
        private fun verifiedBody(token: String, purpose: String, keys: Map<String, Ed25519PublicKeyParameters>): String {
            valid(token.length <= 8192, "Слишком большой JWS")
            val parts = token.split('.')
            valid(parts.size == 3, "Неверный формат JWS")
            val protected = decodeUtf8(decodeBase64Url(parts[0]))
            val body = decodeBase64Url(parts[1])
            val signature = decodeBase64Url(parts[2])
            val header = JwsObject(protected).parse()
            valid(header.keys == setOf("alg", "kid", "typ") && header.text("alg") == "EdDSA" &&
                header.text("typ") == purpose && signature.size == 64, "Неверный заголовок JWS")
            val key = keys[header.text("kid")] ?: throw SignedUpdateException("Недоверенный ключ обновления")
            val signed = "${parts[0]}.${parts[1]}".encodeToByteArray()
            val verifier = Ed25519Signer()
            verifier.init(false, key)
            verifier.update(signed, 0, signed.size)
            valid(verifier.verifySignature(signature), "Неверная подпись обновления")
            return decodeUtf8(body)
        }
    }
}

/**
 * Только подпись CI (`sonar-artifact.jws`): канал «Только мне» берёт сборки прямо с GitHub Releases, решения сервера там
 * нет (docs/UPDATE_CHANNELS.md). Ключи — те же `SONAR_UPDATE_CI_PUBLIC_KEYS`, проверка подписи — общая с лентой.
 */
class CiArtifactVerifier internal constructor(artifactKeys: List<String>) {
    private val trusted = SignedUpdateVerifier.keys(artifactKeys)

    /** Подпись доверенным ключом CI и поля `platform`, `id`, `size`, `sha256` совпали с файлом; иначе [SignedUpdateException]. */
    fun verify(token: String, platform: String, id: String, size: Long, sha256: String) {
        val artifact = SignedUpdateVerifier.verifyJws(token.trim(), "sonar-artifact+jws", trusted)
        valid(
            artifact.keys == SignedUpdateVerifier.ARTIFACT_FIELDS && artifact.text("platform") == platform &&
                artifact.text("id") == id && artifact.positiveLong("size") == size && artifact.text("sha256") == sha256,
            "Подпись CI не соответствует сборке",
        )
    }

    companion object {
        /** Ключей CI нет — `null` (подпись не требуется); неверные ключи — [SignedUpdateException]. */
        fun configuration(): CiArtifactVerifier? {
            val keys = BuildConfig.SONAR_UPDATE_CI_PUBLIC_KEYS
            return if (keys.isBlank()) null else CiArtifactVerifier(keys.split(','))
        }
    }
}

/** Сохраняет максимальную принятую ревизию с её содержимым, независимо от жизни процесса. */
class SignedUpdateReplayStore internal constructor(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences("sonar_signed_update", Context.MODE_PRIVATE))

    /** Вызывать на IO-диспетчере: запись подтверждается синхронно. */
    fun accept(
        update: VerifiedSignedUpdate,
        accountId: String?,
        channel: String,
        installedBuild: Int,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        valid(installedBuild > 0 && update.build > installedBuild && channel == update.channel &&
            update.audience == SignedUpdateVerifier.audience(accountId, channel, installedBuild) &&
            update.expiresAt > nowMs, "Решение устарело или предназначено для другой области")

        val target = listOf(
            update.artifactId, update.sha256, update.size, update.publishedAt,
            URI(update.downloadUrl).rawPath, update.pinned, update.mandatory,
        )
            .joinToString(":")
        val value = "${update.revision}:$target"
        synchronized(PREFERENCE_LOCK) {
            val stored = try {
                preferences.getString(update.audience, null)
            } catch (_: ClassCastException) {
                throw SignedUpdateException("Неверная локальная запись о выпуске")
            }
            if (stored != null) {
                val previous = stored.substringBefore(':').toLongOrNull()
                valid(previous != null && previous <= update.revision, "Устаревшая ревизия выпуска")
                if (previous == update.revision) {
                    valid(value == stored, "Несколько выпусков с одной ревизией")
                    return
                }
            }
            valid(preferences.edit().putString(update.audience, value).commit(), "Не удалось сохранить решение о выпуске")
        }
    }

    private companion object {
        val PREFERENCE_LOCK = Any()
    }
}

private val BASE64URL = Regex("[A-Za-z0-9_-]+")
private fun encodeBase64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

private fun decodeBase64Url(text: String): ByteArray {
    valid(BASE64URL.matches(text), "Неверная кодировка JWS")
    val bytes = runCatching { Base64.getUrlDecoder().decode(text) }.getOrNull()
        ?: throw SignedUpdateException("Неверная кодировка JWS")
    valid(encodeBase64Url(bytes) == text, "Неверная кодировка JWS")
    return bytes
}

private fun decodeUtf8(bytes: ByteArray): String =
    runCatching { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString() }.getOrNull()
        ?: throw SignedUpdateException("Неверная кодировка JWS")

private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 255) }

private fun valid(ok: Boolean, reason: String) {
    if (!ok) throw SignedUpdateException(reason)
}

private fun Map<String, Any>.text(name: String): String =
    this[name] as? String ?: throw SignedUpdateException("Неверное поле манифеста обновления")

private fun Map<String, Any>.positiveLong(name: String): Long =
    this[name] as? Long ?: throw SignedUpdateException("Неверное число в манифесте обновления")

/** Только плоские JSON-объекты JWS. Не принимаем дубли имён, дробные значения и неявное приведение типов. */
private class JwsObject(private val raw: String) {
    private var offset = 0
    private val next: Char? get() = raw.getOrNull(offset)

    fun parse(): Map<String, Any> {
        valid(consume('{'), "Неверный объект JSON в JWS")
        val fields = mutableMapOf<String, Any>()
        do {
            val field = string()
            valid(field !in fields && consume(':'), "Неверное или повторяющееся поле JSON в JWS")
            fields[field] = value()
        } while (consume(','))
        valid(consume('}'), "Неверный объект JSON в JWS")
        skipSpace()
        valid(next == null, "Неверный объект JSON в JWS")
        return fields
    }

    private fun value(): Any {
        skipSpace()
        if (next == '"') return string()
        val from = offset
        while (next?.let { it in '0'..'9' || it in 'a'..'z' } == true) offset++
        return when (val text = raw.substring(from, offset)) {
            "true" -> true
            "false" -> false
            else -> text.toLongOrNull()?.takeIf { it in 1..9_007_199_254_740_991L && it.toString() == text }
                ?: throw SignedUpdateException("Неверное значение JSON в JWS")
        }
    }

    private fun string(): String {
        valid(consume('"'), "Неверная строка JSON в JWS")
        val from = offset - 1
        while (offset < raw.length) {
            when (raw[offset++]) {
                '\\' -> if (offset < raw.length) offset++
                '"' -> {
                    val decoded = runCatching { Json.parseToJsonElement(raw.substring(from, offset)) }.getOrNull()
                    if (decoded is JsonPrimitive && decoded.isString) return decoded.content
                    throw SignedUpdateException("Неверная строка JSON в JWS")
                }
            }
        }
        throw SignedUpdateException("Неверная строка JSON в JWS")
    }

    private fun consume(char: Char): Boolean {
        skipSpace()
        if (next != char) return false
        offset++
        return true
    }

    private fun skipSpace() {
        while (next?.let { it == ' ' || it == '\n' || it == '\r' || it == '\t' } == true) offset++
    }
}
