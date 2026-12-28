package com.folzy.sonar.core.storage

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// Секреты на устройстве: токены сервисов, позже сессия Sonar. Порт смысла `ios/Sonar/Core/Storage/Keychain.swift` и
// `Core/Account/KeychainSecrets.swift` (там — `SecretStore` с `MemorySecrets` для тестов). Значения — строки; JSON
// сериализует вызывающий. «Только это устройство»: ключ AES-GCM лежит в Android Keystore и не выходит из него, шифротекст —
// в SharedPreferences без бэкапа (`allowBackup=false`). `androidx.security-crypto` не берём — устарела.

/** Где лежат секреты: на телефоне — `KeystoreSecretStore`, в тестах — `InMemorySecretStore`. */
interface SecretStore {
    fun get(key: String): String?

    /** Запись есть, даже если сейчас не читается (разовый сбой Keystore). */
    fun has(key: String): Boolean = get(key) != null

    fun put(key: String, value: String)

    fun remove(key: String)
}

/** Секреты в памяти — тесты. */
class InMemorySecretStore(initial: Map<String, String> = emptyMap()) : SecretStore {
    private val values = ConcurrentHashMap(initial)

    override fun get(key: String): String? = values[key]

    override fun put(key: String, value: String) {
        values[key] = value
    }

    override fun remove(key: String) {
        values.remove(key)
    }
}

/**
 * Шифрование одной записи: AES-256-GCM, случайный IV (12 байт) перед шифротекстом, имя записи — в аутентифицируемых данных
 * (подмена записи под другим именем не расшифруется). Формат: `1.` + base64(iv ‖ шифротекст). Отдельно от Keystore,
 * чтобы гонять в обычных тестах с программным ключом.
 */
internal object SecretBox {
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128
    private const val IV_BYTES = 12
    private const val VERSION = "1."

    fun seal(key: SecretKey, name: String, plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
        cipher.updateAAD(name.toByteArray(Charsets.UTF_8))
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return VERSION + Base64.getEncoder().encodeToString(cipher.iv + encrypted)
    }

    /**
     * null — запись не нашего формата или не разбирается (не base64, короче IV): её не починить. Тег GCM не сошёлся (порча,
     * чужой ключ, чужое имя) — `AEADBadTagException`. Любой другой сбой шифра (Keystore, ключ) тоже уходит наверх: это не
     * приговор записи, решает вызывающий.
     */
    fun openStrict(key: SecretKey, name: String, blob: String): String? {
        if (!blob.startsWith(VERSION)) return null
        return try {
            val raw = Base64.getDecoder().decode(blob.removePrefix(VERSION))
            if (raw.size <= IV_BYTES) return null
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, raw, 0, IV_BYTES))
            }
            cipher.updateAAD(name.toByteArray(Charsets.UTF_8))
            cipher.doFinal(raw, IV_BYTES, raw.size - IV_BYTES).toString(Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** null — запись повреждена, чужая или не нашего формата (любой сбой шифра — тоже: для тестов и тех, кому всё равно почему). */
    fun open(key: SecretKey, name: String, blob: String): String? =
        try {
            openStrict(key, name, blob)
        } catch (_: GeneralSecurityException) {
            null
        }
}

/** Не удалось записать секрет в хранилище (Keystore отказал). Причина — в `cause`; `message` — короткий текст для экрана. */
class SecretStoreException(cause: Throwable) : Exception(MESSAGE, cause) {
    companion object {
        const val MESSAGE = "Не удалось сохранить вход в защищённом хранилище телефона — попробуй ещё раз"
    }
}

/** Откуда берётся ключ шифрования; на телефоне — Android Keystore, в тестах — программный ключ. */
internal interface KeyProvider {
    fun key(): SecretKey

    /** Забыть закэшированный ключ (он мог стать негодным): следующий вызов `key` возьмёт его заново. */
    fun forget()
}

/** Где лежит шифротекст; на телефоне — SharedPreferences. */
internal interface BlobStore {
    fun get(name: String): String?

    fun put(name: String, blob: String)

    fun remove(name: String)
}

/**
 * Хранилище секретов поверх `KeyProvider` и `BlobStore`. Запись не нашего формата или с негодным тегом GCM (порча, чужой
 * ключ после стирания данных) — `get` отдаёт null и убирает её: как на iPhone, нет секрета — значит, нужно войти заново.
 * Любой другой сбой (Keystore упал: `ProviderException` и прочие `RuntimeException` у него обычное дело, разовый отказ
 * ключа) — `get` отдаёт null, но запись **остаётся**: сбой разовый, а стереть сессию тихо значило бы выбросить пользователя
 * из аккаунта без `SignedOut`; следующее чтение попробует заново (ключ при этом забывается и берётся из Keystore снова).
 * `put` при отказе Keystore бросает `SecretStoreException`.
 */
internal class EncryptedSecretStore(private val blobs: BlobStore, private val keys: KeyProvider) : SecretStore {
    private val lock = Any()

    override fun get(key: String): String? = synchronized(lock) {
        val blob = blobs.get(key) ?: return null
        val plain = try {
            SecretBox.openStrict(keys.key(), key, blob)
        } catch (_: AEADBadTagException) {
            null
        } catch (_: Exception) {
            keys.forget()
            return null
        }
        if (plain == null) blobs.remove(key)
        plain
    }

    override fun has(key: String): Boolean = synchronized(lock) { blobs.get(key) != null }

    override fun put(key: String, value: String) {
        synchronized(lock) {
            try {
                blobs.put(key, SecretBox.seal(keys.key(), key, value))
            } catch (error: Exception) {
                keys.forget()
                throw SecretStoreException(error)
            }
        }
    }

    override fun remove(key: String) {
        synchronized(lock) { blobs.remove(key) }
    }
}

private class PrefsBlobs(private val prefs: SharedPreferences) : BlobStore {
    override fun get(name: String): String? = prefs.getString(name, null)

    override fun put(name: String, blob: String) {
        prefs.edit().putString(name, blob).apply()
    }

    override fun remove(name: String) {
        prefs.edit().remove(name).apply()
    }
}

/** Ключ AES-GCM в Android Keystore. `KeyStore` и ключ грузим один раз и кэшируем; вызывает только `EncryptedSecretStore` под замком. */
private class KeystoreKeys(private val alias: String) : KeyProvider {
    private var keyStore: KeyStore? = null
    private var cached: SecretKey? = null

    override fun key(): SecretKey {
        cached?.let { return it }
        val store = keyStore ?: KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }.also { keyStore = it }
        val found = (store.getKey(alias, null) as? SecretKey) ?: generate()
        cached = found
        return found
    }

    override fun forget() {
        cached = null
        keyStore = null
    }

    private fun generate(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_BITS)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_BITS = 256
    }
}

/**
 * Хранилище на Android Keystore: шифротекст в SharedPreferences, ключ — в Keystore. Первое обращение к Keystore медленное
 * (десятки миллисекунд) — звать не с главного потока (`MusicCore` читает и пишет секреты на `Dispatchers.IO`). Только на устройстве.
 */
class KeystoreSecretStore(
    context: Context,
    prefsName: String = "sonar_secrets",
    keyAlias: String = "sonar_secrets_key",
) : SecretStore by EncryptedSecretStore(
    PrefsBlobs(context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)),
    KeystoreKeys(keyAlias),
)
