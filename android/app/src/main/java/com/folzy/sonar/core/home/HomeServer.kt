package com.folzy.sonar.core.home

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.AlbumRef
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.int
import com.folzy.sonar.core.model.long
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.net.OfflineFlag
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

// Android — core/home/HomeServer.kt, менять в обоих местах: порт `ios/Sonar/Core/Home/HomeServer.swift`, на ПК —
// `windows/src/lib/home-server.svelte.ts`. Главная с сервером: «Продолжить с другого устройства» (только предлагает: пауза на
// одном устройстве не запускает другое) и чарты Sonar. Пути и формат ответов — docs/API.md (`GET /charts`, `GET /player/elsewhere`).
// Разбор ответов — как `Decodable` на iPhone: обязательное поле не пришло — весь ответ «нет» (`null`), необязательное битое —
// пусто; битый элемент `tracks` в `elsewhere` пропускается. Не перенесено: сборка очереди «Продолжить» (`QueueHandoff`,
// `handoffQueue`, `MusicCore.tracks(refs:)`) — нужна, когда будет экран.

/** Трек в чартах Sonar (`week` / `rising` / `fresh`). */
@Serializable
data class ChartTrack(
    val ref: String,
    val title: String,
    val artist: String,
    @SerialName("cover_url") val coverUrl: String? = null,
    @SerialName("duration_ms") val durationMs: Int? = null,
    val plays: Int,
    val listeners: Int,
) {
    val id: String get() = ref

    fun toTrack(): Track = Track(ref = ref, title = title, artist = artist, durationMs = durationMs ?: 0, coverUrl = coverUrl)
}

/**
 * Исполнитель в чартах: аватара у сервера нет — обложка его самого слушаемого трека ([trackRef]), страницу открываем по
 * артисту этого трека ([HomeServerMath.artistRef]), как ПК `artistRefOf`.
 */
@Serializable
data class ChartArtist(
    val name: String,
    val plays: Int,
    val listeners: Int,
    @SerialName("cover_url") val coverUrl: String? = null,
    /** Сервер без карточки трека исполнителя не отдаёт, но старый ответ мог прислать `null` — тогда ряд не рисуем. */
    @SerialName("track_ref") val trackRef: String? = null,
)

/** Альбом в чартах: [ref] — `<сервис>alb:…` (присылает клиент в карточке «сейчас играет»). */
@Serializable
data class ChartAlbum(
    val ref: String,
    val title: String,
    val artist: String,
    @SerialName("cover_url") val coverUrl: String? = null,
    val plays: Int,
    val listeners: Int,
)

/** Чарты Sonar (`GET /charts`). `artists` и `albums` — с 2026-12-02; старый сервер их не отдаёт — пусто. */
data class SonarCharts(
    val week: List<ChartTrack>,
    val rising: List<ChartTrack>,
    val fresh: List<ChartTrack>,
    val artists: List<ChartArtist> = emptyList(),
    val albums: List<ChartAlbum> = emptyList(),
) {
    companion object {
        /** Ответ сервера → чарты; не JSON, нет `week` / `rising` / `fresh` или в них не те элементы — `null`. */
        fun parse(body: ByteArray): SonarCharts? {
            val json = parseJson(body) ?: return null
            return try {
                SonarCharts(
                    week = required(json["week"], ChartTrack.serializer()),
                    rising = required(json["rising"], ChartTrack.serializer()),
                    fresh = required(json["fresh"], ChartTrack.serializer()),
                    artists = optional(json["artists"], ChartArtist.serializer()),
                    albums = optional(json["albums"], ChartAlbum.serializer()),
                )
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        private fun <T> required(json: JsonElement, item: KSerializer<T>): List<T> =
            SonarJson.decodeFromJsonElement(ListSerializer(item), json)

        /** Нет поля или `null` — пусто (`decodeIfPresent`); не список — ошибка. */
        private fun <T> optional(json: JsonElement, item: KSerializer<T>): List<T> =
            if (json is JsonNull) emptyList() else required(json, item)
    }
}

/** «Продолжить с …»: состояние плеера на другом устройстве (`GET /player/elsewhere`, 204 — нечего предлагать). */
data class Elsewhere(
    val state: State,
    val updatedAt: Long,
    val device: Device,
    /** Старый сервер их не шлёт, битую карточку пропускаем — пусто. */
    val tracks: List<QueueCard> = emptyList(),
) {
    data class State(
        val ref: String,
        val positionMs: Int? = null,
        val track: Card? = null,
        /**
         * Окно очереди (до 200 ref) и её полная длина — с 2026-12-02. Не список строк или не число — `null`: тогда
         * продолжаем один текущий трек, а не роняем весь ответ.
         */
        val queue: List<String>? = null,
        val queueIndex: Int? = null,
        val queueTotal: Int? = null,
    )

    @Serializable
    data class Card(
        val title: String? = null,
        val artist: String? = null,
        @SerialName("cover_url") val coverUrl: String? = null,
        @SerialName("duration_ms") val durationMs: Int? = null,
    )

    /** Карточка трека очереди из кэша сервера (`tracks` в ответе) — у сервера есть не все. */
    @Serializable
    data class QueueCard(
        val ref: String,
        val title: String? = null,
        val artist: String? = null,
        @SerialName("duration_ms") val durationMs: Int? = null,
        @SerialName("cover_url") val coverUrl: String? = null,
        val album: Album? = null,
    ) {
        @Serializable
        data class Album(val ref: String, val title: String)

        fun toTrack(): Track = Track(
            ref = ref, title = title.orEmpty(), artist = artist.orEmpty(),
            album = album?.let { AlbumRef(it.ref, it.title) }, durationMs = durationMs ?: 0, coverUrl = coverUrl,
        )
    }

    @Serializable
    data class Device(val name: String? = null, val platform: String? = null)

    /** Текущий трек из карточки состояния — его играем, даже если остальная очередь не собралась. */
    val currentTrack: Track
        get() = Track(
            ref = state.ref, title = state.track?.title.orEmpty(), artist = state.track?.artist.orEmpty(),
            durationMs = state.track?.durationMs ?: 0, coverUrl = state.track?.coverUrl,
        )

    companion object {
        /** Ответ сервера → «Продолжить»; пустое тело (204), нет `state.ref` / `updated_at` / `device` — `null`. */
        fun parse(body: ByteArray): Elsewhere? {
            val json = parseJson(body) ?: return null
            val state = json["state"]
            val ref = state["ref"].string ?: return null
            val updatedAt = json["updated_at"].long ?: return null
            val device = lenient(json["device"], Device.serializer()) ?: return null
            return Elsewhere(
                state = State(
                    ref = ref,
                    positionMs = state["position_ms"].int,
                    track = lenient(state["track"], Card.serializer()),
                    queue = stringList(state["queue"]),
                    queueIndex = state["queue_index"].int,
                    queueTotal = state["queue_total"].int,
                ),
                updatedAt = updatedAt,
                device = device,
                tracks = (json["tracks"] as? JsonArray).orEmpty()
                    .mapNotNull { lenient(it, QueueCard.serializer()) },
            )
        }

        private fun stringList(json: JsonElement): List<String>? {
            val array = json as? JsonArray ?: return null
            val out = ArrayList<String>(array.size)
            for (element in array) out += element.string ?: return null
            return out
        }
    }
}

/** Разбор элемента, который не валит весь ответ, если сам не разобрался (`Lenient` на iPhone). */
private fun <T> lenient(json: JsonElement, serializer: KSerializer<T>): T? {
    if (json !is JsonObject) return null
    return try {
        SonarJson.decodeFromJsonElement(serializer, json)
    } catch (_: IllegalArgumentException) {
        null
    }
}

private fun parseJson(body: ByteArray): JsonElement? = try {
    SonarJson.parseToJsonElement(body.decodeToString())
} catch (_: IllegalArgumentException) {
    null
}

object HomeServerMath {
    /** «Продолжить» предлагаем, пока состояние моложе суток. */
    const val FRESH_MS: Long = 24 * 3_600_000L

    /** Как ПК `shouldOffer`: свежее суток, другой трек, есть название. [now] и `updatedAt` — мс Unix. */
    fun shouldOffer(elsewhere: Elsewhere?, currentRef: String?, now: Long): Boolean {
        if (elsewhere == null) return false
        return now - elsewhere.updatedAt < FRESH_MS && elsewhere.state.ref != currentRef &&
            !elsewhere.state.track?.title.isNullOrEmpty()
    }

    /** Ref исполнителя из его трека: совпавший по имени (без регистра), иначе первый с ref — как ПК `artistRefOf`. */
    fun artistRef(track: Track?, name: String): String? {
        val list = track?.artists.orEmpty().filter { it.ref.isNotEmpty() }
        fun fold(s: String) = s.trim().lowercase()
        return (list.firstOrNull { fold(it.name) == fold(name) } ?: list.firstOrNull())?.ref
    }

    /** Как называть устройство в подписи «Продолжить с …». */
    fun deviceName(device: Elsewhere.Device): String = when (device.platform) {
        "windows" -> device.name?.takeIf { it.isNotBlank() } ?: t("ПК")
        "macos" -> device.name?.takeIf { it.isNotBlank() } ?: "Mac"
        "android" -> "Android"
        "ios" -> "iPhone"
        else -> device.name ?: t("другого устройства")
    }
}

/**
 * Главная с сервером (iOS `HomeServerStore`): чарты и «Продолжить». [signedIn] — есть ли сессия Sonar (без неё не
 * спрашиваем: сервер ответил бы 401); [offline] — офлайн-режим, тогда ничего нет.
 */
class HomeServer(
    private val api: ApiClient,
    private val signedIn: () -> Boolean,
    private val offline: () -> Boolean = { OfflineFlag.isOn },
) {
    private val chartsFlow = MutableStateFlow<SonarCharts?>(null)
    private val elsewhereFlow = MutableStateFlow<Elsewhere?>(null)
    private val dismissed = MutableStateFlow(0L)

    val charts: StateFlow<SonarCharts?> = chartsFlow.asStateFlow()
    val elsewhere: StateFlow<Elsewhere?> = elsewhereFlow.asStateFlow()

    /** Когда закрыли карточку «Продолжить» (`updated_at` закрытого состояния): то же состояние повторно не предлагаем. */
    val dismissedAt: StateFlow<Long> = dismissed.asStateFlow()

    fun dismiss(updatedAt: Long) {
        dismissed.value = updatedAt
    }

    /** Обновить оба блока; сервер не ответил — блока нет (прошлый не держим, как iOS). Отмену не глотаем. */
    suspend fun load() {
        if (offline() || !signedIn()) {
            chartsFlow.value = null
            elsewhereFlow.value = null
            return
        }
        chartsFlow.value = fetch("charts")?.let(SonarCharts::parse)
        // 204 — нечего предлагать: пустое тело не разбирается, это и есть «нет»
        elsewhereFlow.value = fetch("player/elsewhere")?.let(Elsewhere::parse)
    }

    private suspend fun fetch(path: String): ByteArray? = try {
        api.data("GET", path)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: ApiError) {
        null
    }
}
