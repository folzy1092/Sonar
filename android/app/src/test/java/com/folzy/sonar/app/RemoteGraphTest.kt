package com.folzy.sonar.app

import com.folzy.sonar.core.remote.FakeBrowser
import com.folzy.sonar.core.remote.FakeConnector
import com.folzy.sonar.core.remote.RemoteBrowserFactory
import com.folzy.sonar.core.remote.RemoteSyncError
import com.folzy.sonar.core.remote.RemoteSyncPC
import com.folzy.sonar.core.remote.RemoteVault
import com.folzy.sonar.core.remote.TEST_KEY
import com.folzy.sonar.core.remote.TEST_PC_ID
import com.folzy.sonar.core.remote.testPC
import com.folzy.sonar.core.storage.InMemorySecretStore
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

// Выбор стороны синка и сборка обмена с ПК: сервер главнее, офлайн — никого, ПК — только с ключом; `not_paired` стирает привязку.

class RemoteGraphTest {
    private val vault = RemoteVault(InMemorySecretStore()) { "11111111-2222-3333-4444-555555555555" }
    private val pc = RemoteSyncPC(TEST_PC_ID, "Folzy-PC")

    private fun pick(serverReady: Boolean = false, offline: Boolean = false) =
        lanPcId(serverReady, offline, vault::syncPC, vault::hasKey)

    @Test
    fun pairedPcWithKeyIsChosenWhenNoServer() {
        vault.saveKey(TEST_PC_ID, TEST_KEY)
        vault.saveSyncPC(pc)

        assertEquals(TEST_PC_ID, pick())
    }

    @Test
    fun serverBeatsPcAndOfflineBeatsBoth() {
        vault.saveKey(TEST_PC_ID, TEST_KEY)
        vault.saveSyncPC(pc)

        assertNull(pick(serverReady = true))
        assertNull(pick(offline = true))
        assertNull(pick(serverReady = true, offline = true))
    }

    @Test
    fun noPcOrNoKeyMeansNobody() {
        assertNull(pick(), "ПК не привязан")

        vault.saveSyncPC(pc)
        assertNull(pick(), "ключа нет")
    }

    @Test
    fun syncPcIsNotReadWhenServerOrOfflineAlreadyDecided() {
        var reads = 0
        val counting = { reads++; pc }

        lanPcId(serverReady = true, offline = false, pc = counting, hasKey = { true })
        lanPcId(serverReady = false, offline = true, pc = counting, hasKey = { true })

        assertEquals(0, reads, "Keystore не трогаем зря")
    }

    private fun build(known: () -> com.folzy.sonar.core.remote.RemotePC? = { testPC }) = lanTransport(
        pcId = TEST_PC_ID,
        vault = vault,
        connector = FakeConnector(),
        browserFactory = RemoteBrowserFactory { FakeBrowser() },
        deviceName = { "Pixel 9" },
        known = known,
    )

    @Test
    fun transportIsBuiltOnlyWithKeyAndTargetsThatPc() {
        assertNull(build(), "ключа нет — обмена нет")

        vault.saveKey(TEST_PC_ID, TEST_KEY)
        val transport = assertNotNull(build())

        assertEquals("lan:$TEST_PC_ID", transport.target)
        assertFalse(transport.sendsPlays, "прослушивания телефон отдаёт только серверу")
    }

    @Test
    fun unpairedReplyForgetsKeyAndSyncPc() {
        vault.saveKey(TEST_PC_ID, TEST_KEY)
        vault.saveSyncPC(pc)
        val transport = assertNotNull(build())

        assertFalse(transport.endsSyncing(RemoteSyncError.Timeout), "другая ошибка привязку не трогает")
        assertTrue(vault.hasKey(TEST_PC_ID))

        assertTrue(transport.endsSyncing(RemoteSyncError.Refused("not_paired")))
        assertFalse(vault.hasKey(TEST_PC_ID))
        assertNull(vault.syncPC())
    }
}
