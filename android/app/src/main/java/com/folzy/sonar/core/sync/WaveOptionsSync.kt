package com.folzy.sonar.core.sync

import com.folzy.sonar.playback.wave.WaveOptionsStore
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

class WaveOptionsSyncAdapter(private val store: WaveOptionsStore, private val privacy: PrivacySyncAdapter) : SyncAdapter {
    override val types = setOf("setting")

    override fun snapshot(journal: SyncJournalView): Map<SyncKey, JsonElement> =
        privacy.snapshot(journal) + store.snapshot().map { (key, value) -> SyncKey("setting", key) to JsonPrimitive(value) }.toMap()

    override fun apply(change: SyncChange, journal: SyncJournalView): Boolean {
        if (change.key !in WaveOptionsStore.keys) return privacy.apply(change, journal)
        when (val value = change.value) {
            JsonNull -> store.applySynced(change.key, null)
            is JsonPrimitive -> if (value.isString) store.applySynced(change.key, value.content) else return false
            else -> return false
        }
        return true
    }
}
