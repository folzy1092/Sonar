package com.folzy.sonar.core.remote

import com.folzy.sonar.core.storage.InMemorySecretStore
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

// Ключи привязки и «ПК для синка»: что кладём, что отвергаем, что забываем.

class RemoteVaultTest {
    private val secrets = InMemorySecretStore()
    private val vault = RemoteVault(secrets) { "11111111-2222-3333-4444-555555555555" }

    @Test
    fun savedKeyComesBackPerPc() {
        assertTrue(vault.saveKey("pc-1", TEST_KEY))

        assertEquals(TEST_KEY, vault.key("pc-1"))
        assertTrue(vault.hasKey("pc-1"))
        assertNull(vault.key("pc-2"))
        assertFalse(vault.hasKey("pc-2"))
    }

    @Test
    fun malformedKeyIsNotStoredAndBrokenStoredKeyIsIgnored() {
        assertFalse(vault.saveKey("pc-1", "short"))
        assertFalse(vault.saveKey("pc-1", "ключ с пробелами и русскими буквами ".repeat(2)))
        assertNull(vault.key("pc-1"))

        secrets.put("sonar.remote.key.pc-2", "bad key")
        assertNull(vault.key("pc-2"), "битое в хранилище — как будто ключа нет")
    }

    @Test
    fun forgetRemovesKeyAndSyncPcOnlyForThatPc() {
        vault.saveKey("pc-1", TEST_KEY)
        vault.saveKey("pc-2", TEST_KEY)
        vault.saveSyncPC(RemoteSyncPC("pc-1", "Дом"))

        vault.forget("pc-2")
        assertEquals(RemoteSyncPC("pc-1", "Дом"), vault.syncPC(), "чужой ПК синк не трогает")

        vault.forget("pc-1")
        assertNull(vault.key("pc-1"))
        assertNull(vault.syncPC())
    }

    @Test
    fun deviceIdIsCreatedOnceAndKept() {
        var made = 0
        val counting = RemoteVault(secrets) { "id-${++made}" }

        val first = counting.deviceId()
        val second = counting.deviceId()

        assertEquals("id-1", first)
        assertEquals(first, second)
        assertEquals(1, made)
        assertEquals(first, RemoteVault(secrets) { "other" }.deviceId(), "после перезапуска — тот же")
    }

    @Test
    fun brokenDeviceIdIsReplaced() {
        secrets.put("sonar.remote.device", "не id!")

        assertEquals("11111111-2222-3333-4444-555555555555", vault.deviceId())
    }

    @Test
    fun deviceNameIsCleaned() {
        assertEquals("Pixel 9", vault.device("  Pixel 9 ").name)
        assertEquals("Android", vault.device("   ").name)
        assertEquals(64, vault.device("x".repeat(200)).name.length)
    }

    @Test
    fun syncPcSurvivesRestartAndBrokenJsonIsNull() {
        vault.saveSyncPC(RemoteSyncPC("pc-1", "Дом"))
        assertEquals(RemoteSyncPC("pc-1", "Дом"), RemoteVault(secrets).syncPC())

        secrets.put("sonar.remote.sync_pc", "{не json")
        assertNull(vault.syncPC())
        vault.saveSyncPC(null)
        assertNull(vault.syncPC())
    }

    @Test
    fun keyNeverShowsInToString() {
        val hello = RemoteOutgoing.Hello(testPhone, TEST_KEY)
        val paired = RemoteIncoming.Paired(RemotePCInfo("pc-1", "Дом"), TEST_KEY)

        assertFalse(hello.toString().contains(TEST_KEY))
        assertFalse(paired.toString().contains(TEST_KEY))
    }
}
