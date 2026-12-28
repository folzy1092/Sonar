package com.folzy.sonar.core.storage

import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class SecretsTest {
    private fun softKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun inMemoryStoreRoundTrips() {
        val store: SecretStore = InMemorySecretStore()

        assertNull(store.get("token"))
        store.put("token", """{"access":"abc"}""")
        assertEquals("""{"access":"abc"}""", store.get("token"))
        store.put("token", "new")
        assertEquals("new", store.get("token"))
        store.remove("token")
        assertNull(store.get("token"))
    }

    @Test
    fun inMemoryStoreStartsWithInitialValues() {
        assertEquals("1", InMemorySecretStore(mapOf("a" to "1")).get("a"))
    }

    @Test
    fun secretBoxRoundTripsUnicode() {
        val key = softKey()

        val blob = SecretBox.seal(key, "yandex", "токен 🎵 абв")

        assertTrue(blob.startsWith("1."))
        assertEquals("токен 🎵 абв", SecretBox.open(key, "yandex", blob))
    }

    @Test
    fun secretBoxUsesFreshIvEachTime() {
        val key = softKey()
        assertNotEquals(SecretBox.seal(key, "a", "same"), SecretBox.seal(key, "a", "same"))
    }

    @Test
    fun secretBoxRejectsOtherName() {
        val key = softKey()
        val blob = SecretBox.seal(key, "soundcloud", "secret")

        assertNull(SecretBox.open(key, "yandex", blob))
    }

    @Test
    fun secretBoxRejectsOtherKeyAndGarbage() {
        val blob = SecretBox.seal(softKey(), "a", "secret")

        assertNull(SecretBox.open(softKey(), "a", blob))
        assertNull(SecretBox.open(softKey(), "a", "garbage"))
        assertNull(SecretBox.open(softKey(), "a", "1.!!!not-base64"))
        assertNull(SecretBox.open(softKey(), "a", "1."))
    }

    @Test
    fun secretBoxRejectsTamperedBlob() {
        val key = softKey()
        val blob = SecretBox.seal(key, "a", "secret")
        val raw = java.util.Base64.getDecoder().decode(blob.removePrefix("1."))
        raw[raw.size - 1] = (raw[raw.size - 1].toInt() xor 1).toByte()

        assertNull(SecretBox.open(key, "a", "1." + java.util.Base64.getEncoder().encodeToString(raw)))
    }

    // EncryptedSecretStore: то, что вокруг Keystore (сам Keystore есть только на устройстве)

    private class FakeBlobs : BlobStore {
        val blobs = LinkedHashMap<String, String>()

        override fun get(name: String): String? = blobs[name]

        override fun put(name: String, blob: String) {
            blobs[name] = blob
        }

        override fun remove(name: String) {
            blobs.remove(name)
        }
    }

    /** Ключ, который можно сломать любым исключением — как Keystore (`ProviderException` и прочие `RuntimeException`). */
    private class FakeKeys(var key: SecretKey, var failure: Exception? = null) : KeyProvider {
        var loads = 0
        var forgets = 0

        override fun key(): SecretKey {
            failure?.let { throw it }
            loads++
            return key
        }

        override fun forget() {
            forgets++
        }
    }

    @Test
    fun encryptedStoreRoundTripsAndKeepsOnlyCipherText() {
        val blobs = FakeBlobs()
        val store = EncryptedSecretStore(blobs, FakeKeys(softKey()))

        store.put("service.yandex", "y0_token")

        assertEquals("y0_token", store.get("service.yandex"))
        assertTrue(blobs.blobs.getValue("service.yandex").startsWith("1."))
        assertTrue("y0_token" !in blobs.blobs.getValue("service.yandex"))
        store.remove("service.yandex")
        assertNull(store.get("service.yandex"))
    }

    @Test
    fun encryptedStoreKeepsRecordWhenKeystoreFailsOnGet() {
        val keys = FakeKeys(softKey())
        val blobs = FakeBlobs()
        val store = EncryptedSecretStore(blobs, keys)
        store.put("a", "secret")
        keys.failure = java.security.ProviderException("Keystore упал") // RuntimeException, не GeneralSecurityException

        assertNull(store.get("a"))
        assertTrue(store.has("a"))

        assertEquals(setOf("a"), blobs.blobs.keys, "разовый сбой Keystore не стирает запись")
        assertEquals(1, keys.forgets)
        keys.failure = null
        assertEquals("secret", store.get("a"), "когда Keystore ожил, запись читается")
    }

    @Test
    fun encryptedStoreKeepsRecordWhenCipherFailsWithOtherSecurityException() {
        val keys = FakeKeys(softKey())
        val blobs = FakeBlobs()
        val store = EncryptedSecretStore(blobs, keys)
        store.put("a", "secret")
        keys.failure = java.security.InvalidKeyException("ключ недоступен")

        assertNull(store.get("a"))

        assertEquals(setOf("a"), blobs.blobs.keys)
    }

    @Test
    fun encryptedStoreDropsTamperedRecord() {
        val key = softKey()
        val blobs = FakeBlobs()
        val store = EncryptedSecretStore(blobs, FakeKeys(key))
        store.put("a", "secret")
        val raw = java.util.Base64.getDecoder().decode(blobs.blobs.getValue("a").removePrefix("1."))
        raw[raw.size - 1] = (raw[raw.size - 1].toInt() xor 1).toByte()
        blobs.blobs["a"] = "1." + java.util.Base64.getEncoder().encodeToString(raw)

        assertNull(store.get("a"))

        assertTrue(blobs.blobs.isEmpty(), "порченая запись удаляется")
    }

    @Test
    fun encryptedStoreDropsRecordOfUnknownFormat() {
        val blobs = FakeBlobs().apply { blobs["a"] = "garbage" }
        val store = EncryptedSecretStore(blobs, FakeKeys(softKey()))

        assertNull(store.get("a"))

        assertTrue(blobs.blobs.isEmpty())
    }

    @Test
    fun encryptedStoreDropsRecordEncryptedWithOtherKey() {
        val blobs = FakeBlobs()
        EncryptedSecretStore(blobs, FakeKeys(softKey())).put("a", "secret")
        val store = EncryptedSecretStore(blobs, FakeKeys(softKey()))

        assertNull(store.get("a"))
        assertTrue(blobs.blobs.isEmpty())
    }

    @Test
    fun encryptedStoreDoesNotCreateKeyWhenNothingStored() {
        val keys = FakeKeys(softKey())

        assertNull(EncryptedSecretStore(FakeBlobs(), keys).get("missing"))

        assertEquals(0, keys.loads)
    }

    @Test
    fun encryptedStoreWrapsKeystoreFailureOnPut() {
        val keys = FakeKeys(softKey(), failure = java.security.ProviderException("Keystore упал"))
        val blobs = FakeBlobs()
        val store = EncryptedSecretStore(blobs, keys)

        val error = assertFailsWith<SecretStoreException> { store.put("a", "secret") }

        assertEquals(SecretStoreException.MESSAGE, error.message)
        assertTrue(error.cause is java.security.ProviderException)
        assertTrue(blobs.blobs.isEmpty())
        assertEquals(1, keys.forgets)
    }
}
