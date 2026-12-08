package com.folzy.sonar.core.account

import com.folzy.sonar.core.storage.BlobStore
import com.folzy.sonar.core.storage.EncryptedSecretStore
import com.folzy.sonar.core.storage.InMemorySecretStore
import com.folzy.sonar.core.storage.KeyProvider
import com.folzy.sonar.core.storage.SecretStore
import com.folzy.sonar.core.storage.SecretStoreException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.Serializable
import org.junit.Test

class SessionVaultTest {
    @Serializable
    private data class User(val login: String, val number: Int)

    private val ann = User("ann", 7)

    /** Шифр подменён: программный ключ вместо Keystore, шифротекст в памяти. */
    private class SoftKeys : KeyProvider {
        private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        override fun key(): SecretKey = key
        override fun forget() = Unit
    }

    private class MapBlobs : BlobStore {
        val map = linkedMapOf<String, String>()
        override fun get(name: String): String? = map[name]
        override fun put(name: String, blob: String) { map[name] = blob }
        override fun remove(name: String) { map.remove(name) }
    }

    @Test
    fun saveKeepsTokenAndUser() {
        val vault = SessionVault(InMemorySecretStore())

        vault.save("tok", ann, User.serializer())

        assertEquals("tok", vault.token)
        assertEquals(ann, vault.user(User.serializer()))
    }

    @Test
    fun emptyVaultHasNoSession() {
        val vault = SessionVault(InMemorySecretStore())

        assertNull(vault.token)
        assertNull(vault.userJson)
        assertNull(vault.user(User.serializer()))
    }

    @Test
    fun emptyTokenCountsAsNoSession() {
        assertNull(SessionVault(InMemorySecretStore(mapOf(SessionVault.TOKEN_KEY to ""))).token)
    }

    @Test
    fun brokenUserRecordReadsAsNull() {
        val vault = SessionVault(InMemorySecretStore(mapOf(SessionVault.USER_KEY to "{не json")))

        assertNull(vault.user(User.serializer()))
    }

    @Test
    fun clearErasesSessionButKeepsDeviceId() {
        val vault = SessionVault(InMemorySecretStore())
        val device = vault.deviceId
        vault.save("tok", ann, User.serializer())
        vault.credBaseJson = """{"sc":"h"}"""

        vault.clear()

        assertNull(vault.token)
        assertNull(vault.userJson)
        assertNull(vault.credBaseJson)
        assertEquals(device, vault.deviceId)
    }

    @Test
    fun newSessionResetsCredentialBase() {
        val vault = SessionVault(InMemorySecretStore())
        vault.credBaseJson = """{"sc":"h"}"""

        vault.save("tok", ann, User.serializer())

        assertNull(vault.credBaseJson)
    }

    @Test
    fun deviceIdIsLowercaseUuidAndStableAcrossVaults() {
        val store = InMemorySecretStore()

        val first = SessionVault(store).deviceId
        val second = SessionVault(store).deviceId

        assertEquals(first, first.lowercase())
        assertTrue(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}").matches(first), first)
        assertEquals(first, second)
        assertEquals(first, store.get(SessionVault.DEVICE_KEY))
    }

    @Test
    fun deviceIdSurvivesWhenStoreCannotWrite() {
        val vault = SessionVault(FailingStore(failPut = true))

        assertEquals(vault.deviceId, vault.deviceId)
    }

    @Test
    fun failedSaveLeavesNoSession() {
        val store = FailingStore(failPut = false)
        val vault = SessionVault(store)
        store.failKey = SessionVault.TOKEN_KEY

        assertFailsWith<SecretStoreException> { vault.save("tok", ann, User.serializer()) }

        assertNull(vault.token)
        assertNull(vault.userJson)
    }

    @Test
    fun sessionIsEncryptedAtRestAndReadableBack() {
        val blobs = MapBlobs()
        val vault = SessionVault(EncryptedSecretStore(blobs, SoftKeys()))

        vault.save("secret-token-123", ann, User.serializer())

        assertTrue(blobs.map.values.none { "secret-token-123" in it || "ann" in it }, "в шифротексте открытый текст")
        assertEquals("secret-token-123", vault.token)
        assertEquals(ann, vault.user(User.serializer()))
    }

    @Test
    fun tamperedBlobMeansSignedOut() {
        val blobs = MapBlobs()
        val vault = SessionVault(EncryptedSecretStore(blobs, SoftKeys()))
        vault.save("tok", ann, User.serializer())
        // запись токена подменена записью профиля: имя записи входит в аутентифицируемые данные
        blobs.map[SessionVault.TOKEN_KEY] = blobs.map.getValue(SessionVault.USER_KEY)

        assertNull(vault.token)
        assertNotEquals("tok", vault.token)
    }

    /** Хранилище, которое отказывает в записи (Keystore не дал ключ). */
    private class FailingStore(private val failPut: Boolean) : SecretStore {
        private val inner = InMemorySecretStore()
        var failKey: String? = null

        override fun get(key: String): String? = inner.get(key)

        override fun put(key: String, value: String) {
            if (failPut || key == failKey) throw SecretStoreException(IllegalStateException("keystore"))
            inner.put(key, value)
        }

        override fun remove(key: String) = inner.remove(key)
    }
}
