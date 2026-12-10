package com.folzy.sonar.core.dm

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.social.InboxItem
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject

/**
 * Связка сокета ЛС с хранилищами групп и входящих — то, что на iPhone делает `DMStore.handle` и шаг опроса
 * (`ios/Sonar/Core/DM/DMLive.swift`): `group.*` — в `GroupsStore.receive`, `inbox.item` — в `InboxStore.receive`, опрос без
 * сокета — в `GroupsStore.pollOpenChat`. Остальное (`friend.request`, `room.*`) на iPhone тоже никуда не уходит — здесь так же.
 * Чистый объект без хранилищ: приложение подставляет их методы (`SocialGraph.dm.hooks = LiveWiring(…)`), тест — свои.
 */
class LiveWiring(
    private val onGroup: (JsonObject) -> Unit,
    private val onInbox: (InboxItem) -> Unit,
    private val pollOpenChat: suspend () -> Unit,
) : DMLiveHooks {
    override fun onGroupEvent(event: JsonObject) = onGroup(event)

    /** Элемент не той формы — теряем, как `try? JSONDecoder().decode` на iPhone. */
    override fun onInboxItem(item: JsonObject) {
        val parsed = try {
            SonarJson.decodeFromJsonElement(InboxItem.serializer(), item)
        } catch (_: SerializationException) {
            return
        } catch (_: IllegalArgumentException) {
            return
        }
        onInbox(parsed)
    }

    override suspend fun onPollWithoutSocket() = pollOpenChat()
}
