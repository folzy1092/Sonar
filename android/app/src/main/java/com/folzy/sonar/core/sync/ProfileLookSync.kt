package com.folzy.sonar.core.sync

import com.folzy.sonar.core.account.ProfileLookKey
import com.folzy.sonar.core.account.ProfileLookStore
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

// Один адаптер на весь тип setting. Неполный снимок иначе был бы принят за удаление остальных настроек.
class ProfileLookSyncAdapter(private val look: ProfileLookStore, private val rest: SyncAdapter? = null) : SyncAdapter {
    override val types: Set<String> = setOf(TYPE)

    override fun snapshot(journal: SyncJournalView): Map<SyncKey, JsonElement> =
        rest?.snapshot(journal).orEmpty() + look.snapshot().mapKeys { (key, _) -> SyncKey(TYPE, key) }.mapValues { (_, value) -> JsonPrimitive(value) }

    override fun apply(change: SyncChange, journal: SyncJournalView): Boolean {
        if (change.type != TYPE) return false
        if (change.key !in ProfileLookKey.all) return rest?.apply(change, journal) ?: false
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
