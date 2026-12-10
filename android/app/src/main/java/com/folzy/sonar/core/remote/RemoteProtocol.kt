package com.folzy.sonar.core.remote

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

// Пульт (docs/API.md «Пульт»): телефон управляет Sonar на ПК по Wi‑Fi. Здесь — чистая часть без сети: конверт
// `{v, type, id, re?, body}`, что телефон шлёт (hello / pair / ping / команды), что приходит от ПК (welcome / paired /
// state / error / pong / bye). Порт `ios/Sonar/Core/Remote/RemoteProtocol.swift`; сервер на ПК —
// `windows/src-tauri/src/remote/protocol.rs`. **Протокол менять во всех местах: ПК (protocol.rs, files.rs), iPhone
// (ios/Sonar/Core/Remote), Android (android/.../core/remote)** — версия `VERSION` растёт при несовместимой правке.
// Сеть — `RemoteConnection`, поиск — `RemoteBrowser`, состояние пульта — `RemoteController`.
// Ключ привязки в журнал и в `toString` не попадает: у `Hello` / `Paired` он спрятан.

object RemoteProtocol {
    const val VERSION = 1

    /** Bonjour / mDNS: так ПК объявляет себя в сети (`mdns.rs`). */
    const val SERVICE_TYPE = "_sonar._tcp"
    const val DEFAULT_PORT = 53120

    /** Столько треков «Далее» присылает ПК. */
    const val QUEUE_LIMIT = 50
    const val CODE_LENGTH = 6

    /** Сервер ПК рвёт связь после 60 с тишины — пингуем чаще. */
    const val PING_INTERVAL_MS = 20_000L
    const val MAX_DEVICE_NAME = 64
    private const val KEY_MIN = 16
    private const val KEY_MAX = 128
    private const val MAX_DEVICE_ID = 64

    /** Пульту хватает 64 КБ (как `MAX_MESSAGE` на ПК); синку нужно больше (`RemoteSync.MAX_MESSAGE`). */
    const val MAX_MESSAGE = 64 * 1024

    /** 6 цифр с экрана ПК. */
    fun isCode(s: String): Boolean = s.length == CODE_LENGTH && s.all { it in '0'..'9' }

    /** Что набрали в поле кода: только цифры, не длиннее шести (пробелы и дефисы из буфера — долой). */
    fun cleanCode(s: String): String = s.filter { it in '0'..'9' }.take(CODE_LENGTH)

    /** Ключ от ПК: base64url, 16–128 символов (`pairing.rs` `new_key` — 43). */
    fun isKey(s: String): Boolean = s.length in KEY_MIN..KEY_MAX && s.all { it.isAsciiLetterOrDigit() || it == '-' || it == '_' }

    /** id телефона: 1–64 символа `[A-Za-z0-9-_.]` (UUID подходит). */
    fun isDeviceId(s: String): Boolean =
        s.length in 1..MAX_DEVICE_ID && s.all { it.isAsciiLetterOrDigit() || it == '-' || it == '_' || it == '.' }

    /** Имя в списке устройств: без управляющих символов, до 64 знаков; пустое — [fallback]. */
    fun cleanName(s: String, fallback: String = "iPhone"): String {
        val plain = buildString { s.codePoints().filter { Character.getType(it) != Character.CONTROL.toInt() }.forEach { appendCodePoint(it) } }
        val trimmed = plain.trim()
        val cut = trimmed.offsetByCodePoints(0, minOf(MAX_DEVICE_NAME, trimmed.codePointCount(0, trimmed.length)))
        return trimmed.substring(0, cut).ifEmpty { fallback }
    }

    private fun Char.isAsciiLetterOrDigit(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

    /** Конверт сообщения от ПК: версия проверена, тело — всегда объект (нет — пустой). */
    internal class Envelope(val type: String, val re: String?, val body: JsonObject)

    internal fun envelope(text: String): Envelope {
        val root = runCatching { SonarJson.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: throw RemoteDecodeError.BadJson
        val type = (root["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw RemoteDecodeError.BadJson
        val v = (root["v"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: -1
        if (v != VERSION) throw RemoteDecodeError.BadVersion(v)
        val re = (root["re"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.ifEmpty { null }
        return Envelope(type, re, root["body"] as? JsonObject ?: JsonObject(emptyMap()))
    }

    /** Конверт `{v, type, id, body}` строкой JSON; ключи по алфавиту — стабильно для тестов. Пустое тело не пишется. */
    internal fun encode(type: String, id: String, body: JsonObject): String {
        val envelope = buildJsonObject {
            put("v", VERSION)
            put("type", type)
            put("id", id)
            if (body.isNotEmpty()) put("body", body)
        }
        return SonarJson.encodeToString(JsonElement.serializer(), sortedKeys(envelope))
    }

    private fun sortedKeys(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.toSortedMap().mapValues { sortedKeys(it.value) })
        is JsonArray -> JsonArray(element.map { sortedKeys(it) })
        else -> element
    }

    /** Сообщение от ПК → `(re, что пришло)`. */
    fun decode(text: String): Decoded {
        val envelope = envelope(text)
        return Decoded(envelope.re, message(envelope.type, envelope.body))
    }

    class Decoded(val re: String?, val message: RemoteIncoming)

    private fun message(type: String, body: JsonObject): RemoteIncoming = when (type) {
        "welcome" -> RemoteIncoming.Welcome(pc(body))
        "paired" -> {
            val key = (body["key"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(::isKey)
                ?: throw RemoteDecodeError.BadBody("key")
            RemoteIncoming.Paired(pc(body), key)
        }
        "state" -> RemoteIncoming.State(RemoteState.fromJson(body))
        "error" -> RemoteIncoming.Error((body["code"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "unknown")
        "pong" -> RemoteIncoming.Pong
        "bye" -> RemoteIncoming.Bye((body["reason"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "")
        else -> throw RemoteDecodeError.Unknown(type.take(32))
    }

    private fun pc(body: JsonObject): RemotePCInfo {
        val pc = body["pc"] as? JsonObject ?: throw RemoteDecodeError.BadBody("pc")
        val id = (pc["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.ifEmpty { null } ?: throw RemoteDecodeError.BadBody("pc")
        val name = (pc["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        return RemotePCInfo(id, name?.let { cleanName(it, fallback = "PC") } ?: "PC")
    }
}

/** Этот телефон в `hello` / `pair`. */
data class RemoteDevice(val id: String, val name: String)

/** ПК из `welcome` / `paired` и из `state.device`. */
data class RemotePCInfo(val id: String, val name: String)

// MARK: - Телефон → ПК

sealed interface RemoteCommand {
    val type: String
    val body: JsonObject

    data object Toggle : RemoteCommand {
        override val type get() = "toggle"
        override val body get() = JsonObject(emptyMap())
    }

    data object Next : RemoteCommand {
        override val type get() = "next"
        override val body get() = JsonObject(emptyMap())
    }

    data object Prev : RemoteCommand {
        override val type get() = "prev"
        override val body get() = JsonObject(emptyMap())
    }

    /** Миллисекунды от начала трека. */
    data class Seek(val ms: Int) : RemoteCommand {
        override val type get() = "seek"
        override val body get() = buildJsonObject { put("ms", maxOf(0, ms)) }
    }

    /** 0…1. */
    data class Volume(val value: Double) : RemoteCommand {
        override val type get() = "volume"
        override val body get() = buildJsonObject { put("value", (if (value.isFinite()) value else 0.0).coerceIn(0.0, 1.0)) }
    }

    /** `ref` нет — текущий трек ПК; `value` нет — переключить. */
    data class Like(val ref: String? = null, val value: Boolean? = null) : RemoteCommand {
        override val type get() = "like"
        override val body
            get() = buildJsonObject {
                ref?.let { put("ref", it) }
                value?.let { put("value", it) }
            }
    }

    data object PlayWave : RemoteCommand {
        override val type get() = "play"
        override val body get() = buildJsonObject { put("wave", true) }
    }

    data class Play(val ref: String, val track: Track? = null) : RemoteCommand {
        override val type get() = "play"
        override val body get() = withTrack(buildJsonObject { put("wave", false); put("ref", ref) }, ref, track)
    }

    data class QueueAdd(val ref: String, val track: Track? = null, val next: Boolean = false) : RemoteCommand {
        override val type get() = "queue_add"
        override val body get() = withTrack(buildJsonObject { put("ref", ref); put("next", next) }, ref, track)
    }

    /** Номер в очереди из последнего `state` (0 — ближайший). */
    data class QueuePlayIndex(val index: Int) : RemoteCommand {
        override val type get() = "queue_play_index"
        override val body get() = buildJsonObject { put("index", index) }
    }
}

/** Трек целиком — ПК сыграет его, даже если не видел в своём кэше. Чужой ref не прикладываем. */
private fun withTrack(base: JsonObject, ref: String, track: Track?): JsonObject {
    if (track == null || track.ref != ref) return base
    return JsonObject(base + ("track" to SonarJson.encodeToJsonElement(Track.serializer(), track)))
}

sealed interface RemoteOutgoing {
    val type: String
    val body: JsonObject

    data class Hello(val device: RemoteDevice, val key: String) : RemoteOutgoing {
        override val type get() = "hello"
        override val body get() = buildJsonObject { put("device", deviceJson(device)); put("key", key) }

        override fun toString() = "Hello(device=$device, key=***)"
    }

    data class Pairing(val device: RemoteDevice, val code: String) : RemoteOutgoing {
        override val type get() = "pair"
        override val body get() = buildJsonObject { put("device", deviceJson(device)); put("code", code) }
    }

    data object Ping : RemoteOutgoing {
        override val type get() = "ping"
        override val body get() = JsonObject(emptyMap())
    }

    data class Command(val command: RemoteCommand) : RemoteOutgoing {
        override val type get() = command.type
        override val body get() = command.body
    }

    /** Конверт `{v, type, id, body}` строкой JSON. */
    fun encoded(id: String): String = RemoteProtocol.encode(type, id, body)
}

private fun deviceJson(device: RemoteDevice): JsonObject = buildJsonObject {
    put("id", device.id)
    put("name", RemoteProtocol.cleanName(device.name))
}

// MARK: - ПК → телефон

sealed interface RemoteIncoming {
    data class Welcome(val pc: RemotePCInfo) : RemoteIncoming

    /** Ключ приходит один раз — сразу в [RemoteVault]. В `toString` не попадает. */
    data class Paired(val pc: RemotePCInfo, val key: String) : RemoteIncoming {
        override fun toString() = "Paired(pc=$pc, key=***)"
    }

    data class State(val state: RemoteState) : RemoteIncoming

    data class Error(val code: String) : RemoteIncoming

    data object Pong : RemoteIncoming

    /** `unpaired` — телефон отвязали на ПК, `disabled` — пульт на ПК выключили. */
    data class Bye(val reason: String) : RemoteIncoming
}

/** Почему сообщение от ПК не разобрано. */
sealed class RemoteDecodeError(message: String) : Exception(message) {
    data object BadJson : RemoteDecodeError("bad_json")

    data class BadVersion(val version: Int) : RemoteDecodeError("bad_version")

    data class Unknown(val type: String) : RemoteDecodeError("unknown_type")

    data class BadBody(val what: String) : RemoteDecodeError("bad_body")
}

/** Булево поле или `null` — для разбора `state`. */
internal fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
