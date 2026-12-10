package com.folzy.sonar.core.sync

import com.folzy.sonar.core.account.PrivacyKey
import com.folzy.sonar.core.account.PrivacyStore
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

// Настройки `privacy.*` в синке (`setting`, API.md §6) — часть `SettingsSyncAdapter` iPhone (`StoreAdapters.swift`): общего
// хранилища настроек на Android пока нет (A7), поэтому адаптер берёт только ключи приватности ([PrivacyKey.all]). Остальные
// `setting` с ПК и iPhone он не принимает (`false`) — они остаются в журнале «чужими», как раньше, и вернутся на сервер как есть.
// **Формат значений — как у ПК и iPhone: строка `everyone` / `friends` / `fof` / `nobody` (старое «да / нет» читается).**

/** `setting` / `privacy.*` ↔ [PrivacyStore]. */
class PrivacySyncAdapter(private val privacy: PrivacyStore) : SyncAdapter {
    override val types: Set<String> = setOf(TYPE)

    override fun snapshot(journal: SyncJournalView): Map<SyncKey, JsonElement> =
        privacy.values.value.mapKeys { (key, _) -> SyncKey(TYPE, key) }

    override fun apply(change: SyncChange, journal: SyncJournalView): Boolean {
        if (change.key !in PrivacyKey.all) return false
        if (change.value is JsonNull) {
            privacy.applySynced(change.key, null)
            return true
        }
        // объект или массив в ключе приватности телефон хранить не умеет
        if (change.value !is JsonPrimitive) return false
        privacy.applySynced(change.key, change.value)
        return true
    }

    private companion object {
        const val TYPE = "setting"
    }
}
