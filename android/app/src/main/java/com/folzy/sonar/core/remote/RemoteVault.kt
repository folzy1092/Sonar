package com.folzy.sonar.core.remote

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.storage.SecretStore
import java.util.UUID
import kotlinx.serialization.Serializable

// Что телефон помнит про пульт: ключ входа к каждому ПК, свой постоянный id и «ПК для синка по Wi‑Fi». Всё — в `SecretStore`
// (на телефоне — Android Keystore, шифруется; на iPhone — Связка ключей `sonar.remote`). Ключ нигде не печатается: ни в журнал,
// ни в `toString`, ни в тексты ошибок. Порт `RemoteControl.key(for:)` / `device` и `RemoteSyncPC` из iOS.

/** ПК, с которым телефон последний раз вошёл по пульту: с ним и синкаемся без аккаунта. Ключ — в [RemoteVault], тут только id и имя. */
@Serializable
data class RemoteSyncPC(val id: String, val name: String)

class RemoteVault(
    private val secrets: SecretStore,
    private val newDeviceId: () -> String = { UUID.randomUUID().toString().lowercase() },
) {
    /** Ключ входа к этому ПК; нет или битый — `null` (нужен код). */
    fun key(pcId: String): String? = secrets.get(keyName(pcId))?.takeIf(RemoteProtocol::isKey)

    fun hasKey(pcId: String): Boolean = key(pcId) != null

    /** Только ключ нужной формы: чужое в хранилище не пишем. */
    fun saveKey(pcId: String, key: String): Boolean {
        if (!RemoteProtocol.isKey(key)) return false
        secrets.put(keyName(pcId), key)
        return true
    }

    /** ПК отвязал телефон или ключ не подошёл: ключ и «ПК для синка» (если это он) забываются. */
    fun forget(pcId: String) {
        secrets.remove(keyName(pcId))
        if (syncPC()?.id == pcId) saveSyncPC(null)
    }

    /** Постоянный id этого телефона для ПК; первый раз — создаётся. */
    fun deviceId(): String {
        secrets.get(DEVICE)?.takeIf(RemoteProtocol::isDeviceId)?.let { return it }
        return newDeviceId().also { secrets.put(DEVICE, it) }
    }

    /** Этот телефон для ПК: [deviceName] — имя устройства (`Build.MODEL` или имя в настройках), приводится к допустимому. */
    fun device(deviceName: String): RemoteDevice = RemoteDevice(deviceId(), RemoteProtocol.cleanName(deviceName, fallback = "Android"))

    fun syncPC(): RemoteSyncPC? =
        secrets.get(SYNC_PC)?.let { runCatching { SonarJson.decodeFromString(RemoteSyncPC.serializer(), it) }.getOrNull() }

    fun saveSyncPC(pc: RemoteSyncPC?) {
        if (pc == null) secrets.remove(SYNC_PC) else secrets.put(SYNC_PC, SonarJson.encodeToString(RemoteSyncPC.serializer(), pc))
    }

    private fun keyName(pcId: String) = "$PREFIX.key.$pcId"

    private companion object {
        const val PREFIX = "sonar.remote"
        const val DEVICE = "$PREFIX.device"
        const val SYNC_PC = "$PREFIX.sync_pc"
    }
}
