package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.core.net.HttpStatus
import java.io.IOException
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.Serializable

// Шифр TOTP веб-плеера — порт `ios/Sonar/Core/Providers/SpotifyTotp.swift` (на ПК — `TotpStore` в
// `windows/src-tauri/src/providers/spotify.rs`). **Менять во всех местах: iOS, Windows, Android.**
// Вшитый шифр, пока файл из репо `updates/spotify-totp.json` не дал версию новее. Файл читается при первом токене после
// запуска и когда Spotify отверг шифр — но не чаще раза в минуту.

/** Шифр TOTP веб-плеера: версия (`totpVer`) и байты (0..255) — формат `updates/spotify-totp.json`. */
@Serializable
data class SpotifyTotpSecret(val version: Int, val cipher: List<Int>) {
    companion object {
        /** Вшитый запасной — версия 61, проверена 2026-11-19 (как `default_totp()` в Rust; v5 Spotify отвергает). */
        val DEFAULT = SpotifyTotpSecret(
            version = 61,
            cipher = listOf(44, 55, 47, 42, 70, 40, 34, 114, 76, 74, 50, 111, 120, 97, 75, 76, 94, 102, 43, 69, 49, 120, 118, 80, 64, 78),
        )
    }
}

class SpotifyTotp(
    initial: SpotifyTotpSecret = SpotifyTotpSecret.DEFAULT,
    private val remoteUrl: String = REMOTE_URL,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()

    @Volatile
    var current: SpotifyTotpSecret = initial
        private set

    /** Когда последний раз читали файл; null — ещё ни разу после запуска. */
    private var checkedAt: Long? = null

    /** Принять содержимое файла; true — шифр сменился. */
    fun adopt(data: String): Boolean = synchronized(lock) {
        val fresh = parseRemote(data, current.version) ?: return false
        current = fresh
        true
    }

    /**
     * Перечитать файл: `force == false` — только первый раз после запуска, `true` — не чаще `RECHECK_MS`.
     * true — шифр сменился, токен стоит запросить снова.
     */
    suspend fun refresh(force: Boolean): Boolean {
        val now = nowMs()
        val due = synchronized(lock) {
            val at = checkedAt
            val due = if (at == null) true else force && now - at >= RECHECK_MS
            if (due) checkedAt = now
            due
        }
        if (!due) return false
        val text = try {
            Http.data(Http.get(remoteUrl)).decodeToString()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: HttpStatus) {
            return false
        } catch (_: IOException) {
            return false
        }
        return adopt(text)
    }

    companion object {
        const val REMOTE_URL = "https://raw.githubusercontent.com/folzy1092/Sonar/main/updates/spotify-totp.json"

        /** Перечитывать файл не чаще. */
        const val RECHECK_MS = 60_000L

        /** Байтов в шифре — с запасом: у Spotify их 17–32. */
        const val MAX_LENGTH = 128

        private const val BYTE_MAX = 255

        val shared: SpotifyTotp by lazy { SpotifyTotp() }

        /** Файл шифра → шифр, если он годный и новее `current`. Чужое и битое — мимо. */
        fun parseRemote(data: String, current: Int): SpotifyTotpSecret? {
            val secret = try {
                SonarJson.decodeFromString(SpotifyTotpSecret.serializer(), data)
            } catch (_: IllegalArgumentException) {
                return null
            }
            val sane = secret.version > current && secret.cipher.isNotEmpty() && secret.cipher.size <= MAX_LENGTH &&
                secret.cipher.all { it in 0..BYTE_MAX }
            return secret.takeIf { sane }
        }

        private const val KEY_XOR_BASE = 9
        private const val KEY_XOR_PERIOD = 33
        private const val HOTP_DIGITS = 6
        private const val HOTP_MODULUS = 1_000_000
        private const val SHA1_LENGTH = 20
        private const val OFFSET_MASK = 0x0f
        private const val SIGN_MASK = 0x7f
        private const val BYTE_MASK = 0xff
        private const val COUNTER_BYTES = 8

        /** Шаг TOTP веб-плеера, секунд. */
        const val STEP_SECONDS = 30L

        /** Ключ HMAC из шифра: каждый байт XOR ((i % 33) + 9), числа подряд десятичной строкой. */
        fun key(cipher: List<Int>): ByteArray =
            cipher.withIndex().joinToString("") { (i, b) -> (b xor (i % KEY_XOR_PERIOD + KEY_XOR_BASE)).toString() }.toByteArray()

        /** HOTP (RFC 4226), 6 цифр. */
        fun hotp(key: ByteArray, counter: Long): String {
            val message = ByteArray(COUNTER_BYTES) { i -> (counter ushr (Byte.SIZE_BITS * (COUNTER_BYTES - 1 - i))).toByte() }
            val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(key, "HmacSHA1")) }.doFinal(message)
            check(mac.size == SHA1_LENGTH)
            val offset = mac[SHA1_LENGTH - 1].toInt() and OFFSET_MASK
            val value = ((mac[offset].toInt() and SIGN_MASK) shl 24) or
                ((mac[offset + 1].toInt() and BYTE_MASK) shl 16) or
                ((mac[offset + 2].toInt() and BYTE_MASK) shl 8) or
                (mac[offset + 3].toInt() and BYTE_MASK)
            return (value % HOTP_MODULUS).toString().padStart(HOTP_DIGITS, '0')
        }

        /** TOTP (RFC 6238) на момент `unixSeconds`, шаг 30 с. */
        fun totp(key: ByteArray, unixSeconds: Long): String = hotp(key, unixSeconds / STEP_SECONDS)
    }
}
