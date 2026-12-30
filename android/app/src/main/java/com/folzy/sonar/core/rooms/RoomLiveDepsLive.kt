package com.folzy.sonar.core.rooms

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.dm.DMLive
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.social.SocialErrors
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

// Боевые зависимости комнат (`RoomLive`) — порт iPhone `ios/Sonar/Core/Rooms/RoomLiveDeps.swift`: REST через `ApiClient`,
// сокет — `DMLive.sendRaw`, часы и таймеры — корутины в Main-scope. Менять вместе с iPhone.

/** Тост комнат («{name} зовёт тебя в комнату» с кнопкой «Войти»): его показывает корень приложения (`RoomToastHost`) и зовёт [RoomLiveDepsLive.dismissToast]. */
data class RoomToast(val text: String, val actions: List<RoomToastAction>, val id: Long)

/** Разбор ответов сервера комнат без сети — чистые функции (`RoomLiveDepsLiveTest`). */
object RoomRest {
    /** Битый элемент теряем, остальные оставляем (`Lossy` на iPhone); нет списков — пусто. */
    fun parseList(body: JsonObject): RoomList {
        val raw = body["rooms"] as? JsonArray
        val rooms = lossy(raw, Room.serializer())
        // Если часть списка не разобралась, отсутствие комнаты не доказывает выход.
        return RoomList(rooms, lossy(body["invites"], RoomInvite.serializer()), complete = raw?.size == rooms.size)
    }

    private fun <T> lossy(element: JsonElement?, item: KSerializer<T>): List<T> {
        val array = element as? JsonArray ?: return emptyList()
        return array.mapNotNull {
            try {
                SonarJson.decodeFromJsonElement(item, it)
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }

    /** `room_limit` из `GET /config`: нет блока или одного из чисел — `null` (остаётся стандартный лимит). */
    fun parseLimit(config: JsonObject): RoomLimit? {
        val block = config["room_limit"] as? JsonObject ?: return null
        val free = number(block["free"]) ?: return null
        val deep = number(block["deep"]) ?: return null
        return RoomLimit(free, deep, number(config["room_blend_version"]) == 1)
    }

    /** Целое число из JSON; строка «4» — не число (как `Int?` в Swift). */
    private fun number(element: JsonElement?): Int? = (element as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

    /**
     * Путь «позвать в комнату». Id в пути — только `[A-Za-z0-9_-]`, иначе `400 invalid` без запроса: `ApiClient` кодирует
     * сегменты пути сам, второе процентное кодирование (как `segment` на iPhone) испортило бы id.
     */
    fun invitePath(room: String): String = "rooms/${SocialErrors.pathId(room)}/invite"

    fun inviteBody(username: String): JsonObject = ApiClient.obj("username" to JsonPrimitive(username))

    fun removeBody(username: String, rev: Int): JsonObject =
        ApiClient.obj("username" to JsonPrimitive(username), "rev" to JsonPrimitive(rev))

    fun createBody(invite: List<String>): JsonObject = ApiClient.obj("invite" to JsonArray(invite.map(::JsonPrimitive)))
}

/** Карточки треков по ref: то, что уже есть на телефоне, потом — у сервисов. */
object RoomTracks {
    /** Из известных (Любимые, очередь плеера) — только те, что просили. */
    fun fromKnown(refs: List<String>, known: List<Track>): Map<String, Track> {
        val byRef = known.associateBy { it.ref }
        return refs.mapNotNull { ref -> byRef[ref]?.let { ref to it } }.toMap()
    }

    /** `ym:123:456` → `ym:123`: id трека без альбома. */
    fun ymKey(ref: String): String {
        val parts = ref.split(":", limit = 3)
        return if (parts.size > 2) "${parts[0]}:${parts[1]}" else ref
    }

    /** Часть ref после первого `:`. */
    private fun idOf(ref: String): String = ref.substringAfter(":")

    /**
     * Треки у сервисов пачками: SoundCloud и Яндекс. Прочие сервисы, промахи и ошибки — пропуск; офлайн — пусто
     * (`MusicCore.tracks(refs:)` на iPhone).
     */
    suspend fun fromServices(music: MusicCore, refs: List<String>): Map<String, Track> {
        if (OfflineFlag.isOn || refs.isEmpty()) return emptyMap()
        val out = HashMap<String, Track>()
        val yandexRefs = refs.filter { it.startsWith("ym:") }
        val ymGeneration = if (yandexRefs.isNotEmpty()) { music.ready(); music.currentYandexGeneration() } else null
        if (yandexRefs.isNotEmpty()) {
            // Яндекс отвечает `ym:<id>`, а спрашивали, бывает, `ym:<id>:<альбом>` — кладём под спрошенный ref
            val asked = yandexRefs.groupBy(::ymKey)
            val found = MusicCore.attempt { music.withYandex(generation = ymGeneration) { it.tracks(yandexRefs.map(::idOf)) } }.orEmpty()
            for (track in found) for (ref in asked[ymKey(track.ref)] ?: listOf(track.ref)) out[ref] = track
        }
        val soundCloudIds = refs.filter { it.startsWith("sc:") }.map(::idOf)
        if (soundCloudIds.isNotEmpty()) {
            MusicCore.attempt { music.withSoundCloud { it.tracksJson(soundCloudIds) } }
                ?.let { raw -> for (track in music.keep(raw)) out[track.ref] = track }
        }
        return music.withYandexGeneration(ymGeneration) { out }
    }
}

/**
 * Боевые [RoomLiveDeps]. Все вызовы — с главного потока (так их зовёт [RoomLive]); [scope] — Main-scope приложения.
 * Тосты комнат кладутся в [toasts] — последний показывает корень приложения (`RoomToastHost`, К3).
 */
class RoomLiveDepsLive(
    private val api: () -> ApiClient,
    private val dm: () -> DMLive,
    private val scope: CoroutineScope,
    /** Ник вошедшего; `null` — не вошли. */
    private val username: () -> String?,
    /** Есть сессия аккаунта. */
    private val hasSession: () -> Boolean,
    /** Карточки, что уже на телефоне: Любимые и очередь плеера. */
    private val knownTracks: () -> List<Track>,
    /** Остальные карточки — у сервисов ([RoomTracks.fromServices]). */
    private val serviceTracks: suspend (List<String>) -> Map<String, Track>,
    private val offline: () -> Boolean = { OfflineFlag.isOn },
    private val now: () -> Long = System::currentTimeMillis,
    private val sessionToken: () -> String? = { null },
    private val sessionGeneration: () -> Long = { 0L },
) : RoomLiveDeps {
    private val toastId = AtomicLong()
    private val toastFlow = MutableStateFlow<RoomToast?>(null)

    /** Последний тост комнат; `null` — показывать нечего. */
    val toasts: StateFlow<RoomToast?> get() = toastFlow.asStateFlow()

    /** Тост показан или закрыт: убираем, только если он ещё тот же (за это время мог прийти новый). */
    fun dismissToast(id: Long) {
        toastFlow.update { if (it?.id == id) null else it }
    }

    override fun me(): String = username().orEmpty()

    override fun ownerGeneration(): Long = sessionGeneration()

    override fun usable(): Boolean = !offline() && hasSession()

    override fun localNow(): Long = now()

    override suspend fun send(text: String) = dm().sendRaw(text)

    /** Клиент сервера; офлайн или без входа — та же ошибка, что у друзей и входящих. */
    private fun client(): ApiClient {
        if (offline()) throw SocialErrors.offline()
        if (!hasSession()) throw SocialErrors.signedOut()
        return api()
    }

    override suspend fun list(): RoomList = RoomRest.parseList(client().send("GET", "rooms", JsonObject.serializer()))

    override suspend fun limits(): RoomLimit? = RoomRest.parseLimit(client().send("GET", "config", JsonObject.serializer()))

    override suspend fun create(invite: List<String>): Room =
        client().send("POST", "rooms", Room.serializer(), body = RoomRest.createBody(invite))

    override suspend fun createFromQueue(seed: RoomSeed, current: () -> Boolean): Room? {
        val api = client()
        val session = sessionToken() ?: throw SocialErrors.signedOut()
        return seed.send(
            current = current,
            part = { api.sendForSession("POST", "rooms/queue/part", JsonObject.serializer(), session, body = it) },
            finish = { api.sendForSession("POST", "rooms/queue/create", Room.serializer(), session, body = it) },
        )
    }

    override suspend fun roomAccess(id: String, body: JsonObject?): RoomAccess {
        val session = sessionToken() ?: throw SocialErrors.signedOut()
        return client().sendForSession(if (body == null) "GET" else "POST", "rooms/${SocialErrors.pathId(id)}/access",
            RoomAccess.serializer(), session, body = body)
    }

    override suspend fun removeMember(id: String, username: String, rev: Int): Room {
        val session = sessionToken() ?: throw SocialErrors.signedOut()
        return client().sendForSession("POST", "rooms/${SocialErrors.pathId(id)}/remove",
            Room.serializer(), session, body = RoomRest.removeBody(username, rev))
    }

    override suspend fun enter(id: String, password: String, blend: Boolean): Room {
        val session = sessionToken() ?: throw SocialErrors.signedOut()
        return client().sendForSession("POST", "rooms/${SocialErrors.pathId(id)}/enter",
            Room.serializer(), session, body = entryBody(password, blend))
    }

    override suspend fun invite(room: String, username: String): Boolean {
        val path = RoomRest.invitePath(room)
        val reply = client().send("POST", path, InviteReply.serializer(), body = RoomRest.inviteBody(username))
        return reply.sent
    }

    @Serializable
    private class InviteReply(val sent: Boolean)

    override fun after(ms: Long, work: () -> Unit): () -> Unit {
        val job = scope.launch {
            delay(ms)
            work()
        }
        return { job.cancel() }
    }

    override suspend fun pause(ms: Long) = delay(ms)

    override suspend fun fetchTracks(refs: List<String>): Map<String, Track> {
        val known = RoomTracks.fromKnown(refs, knownTracks())
        val rest = refs.filter { it !in known }
        if (rest.isEmpty()) return known
        return serviceTracks(rest) + known
    }

    /** Как `RoomSocketKeeper` на iPhone: сокет держим и в фоне, иначе хост с погасшим экраном потеряет комнату (`HOST_GRACE_S`). */
    override fun keepSocket(on: Boolean) = dm().keep(on)

    override fun connected(): Boolean = dm().connected.value

    override fun say(text: String, actions: List<RoomToastAction>) {
        toastFlow.value = RoomToast(text, actions, toastId.incrementAndGet())
    }
}
