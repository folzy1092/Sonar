package com.folzy.sonar.core.sync

import com.folzy.sonar.core.account.ProfileLookKey
import com.folzy.sonar.core.account.ProfileLookStore
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

// `setting` / `profile.background`, `profile.color` ↔ [ProfileLookStore]. Часть `SettingsSyncAdapter` iPhone: общего хранилища
// настроек на Android пока нет (A7), поэтому берутся только два ключа оформления профиля, которые задаёт ПК. Остальные
// `setting` адаптер не принимает (`false`) — они остаются «чужими» в журнале. Формат — строки, как у ПК и iPhone.

class ProfileLookSyncAdapter(private val look: ProfileLookStore) : SyncAdapter {
    override val types: Set<String> = setOf(TYPE)

    override fun snapshot(journal: SyncJournalView): Map<SyncKey, JsonElement> =
        look.values.value.mapKeys { (key, _) -> SyncKey(TYPE, key) }.mapValues { (_, value) -> JsonPrimitive(value) }

    override fun apply(change: SyncChange, journal: SyncJournalView): Boolean {
        if (change.key !in ProfileLookKey.all) return false
        if (change.value is JsonNull) {
            look.applySynced(change.key, null)
            return true
        }
        val text = (change.value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return false
        look.applySynced(change.key, text)
        return true
    }

    private companion object {
        const val TYPE = "setting"
    }
}
