package com.folzy.sonar.core.dm

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.social.InboxItem
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject

/**
 * Связка сокета ЛС с хранилищами групп, входящих и комнат — то, что на iPhone делает `DMStore.handle` и шаг опроса
 * (`ios/Sonar/Core/DM/DMLive.swift`): `group.*` — в `GroupsStore.receive`, `inbox.item` — в `InboxStore.receive`, опрос без
 * сокета — в `GroupsStore.pollOpenChat`, `room.*` и `pong` — в `RoomLive.receive` (текстом кадра), открытие сокета — в
 * `RoomLive.onConnected`. Остальное (`friend.request`) на iPhone тоже никуда не уходит — здесь так же. Хуки зовутся не с
 * главного потока: комнатам они уходят как есть, на главный поток их переносит тот, кто подставляет лямбды (`SocialGraph`).
 * Чистый объект без хранилищ: приложение подставляет их методы (`SocialGraph.dm.hooks = LiveWiring(…)`), тест — свои.
 */
class LiveWiring(
    private val onGroup: (JsonObject) -> Unit,
    private val onInbox: (InboxItem) -> Unit,
    private val pollOpenChat: suspend () -> Unit,
    private val onRoom: (String) -> Unit = {},
    private val onOpened: () -> Unit = {},
    /** Хранилище комнат уже создано (его создают лениво, по первому обращению); пока нет — кадры комнат и открытие сокета ему не шлём. */
    private val roomsCreated: () -> Boolean = { true },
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

    /**
     * `room.*` и ответ на пинг часов — комнатам, кадром-текстом (его разбирает `RoomWire.parse`); остальное молча теряем.
     * Комнаты никто не открывал — кадры им не нужны, кроме приглашения: тост «зовёт тебя в комнату» должен выйти и без экрана
     * комнат (на iPhone `RoomLive.shared` создаётся первым кадром и показывает его так же).
     */
    override fun onOtherEvent(type: String, event: JsonObject) {
        if (!type.startsWith(ROOM_PREFIX) && type != PONG) return
        if (type != INVITE && !roomsCreated()) return
        onRoom(SonarJson.encodeToString(JsonObject.serializer(), event))
    }

    /** Сокет открылся: комнатам — только если они уже есть; сами они от открытия сокета не оживают. */
    override fun onLiveOpen() {
        if (roomsCreated()) onOpened()
    }

    private companion object {
        const val ROOM_PREFIX = "room."
        const val PONG = "pong"
        const val INVITE = "room.invite"
    }
}
