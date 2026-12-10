package com.folzy.sonar.core.remote

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.RepeatMode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

// Что играет на ПК (`state`). Порт `RemoteState` из `ios/Sonar/Core/Remote/RemoteProtocol.swift`. Позицию телефон двигает
// сам от момента получения — часы ПК не нужны. Разбор терпим к старым и будущим ПК: чего нет — по умолчанию, неизвестный
// повтор — «выкл», битый трек в очереди пропускаем, а не теряем всё состояние.

data class RemoteState(
    val track: Track? = null,
    val positionMs: Int = 0,
    val durationMs: Int = 0,
    val playing: Boolean = false,
    val volume: Double = 1.0,
    val repeatMode: RepeatMode = RepeatMode.Off,
    val shuffle: Boolean = false,
    val liked: Boolean = false,
    val queue: List<Track> = emptyList(),
    val contextTitle: String? = null,
    val device: Device? = null,
) {
    data class Device(val id: String, val name: String, val kind: String? = null)

    /** Секунды: где сейчас трек, если с получения `state` прошло [elapsed] секунд. */
    fun position(elapsed: Double): Double {
        val start = positionMs / 1000.0
        val end = if (durationMs > 0) durationMs / 1000.0 else Double.POSITIVE_INFINITY
        if (!playing) return minOf(start, end)
        return minOf(end, start + maxOf(0.0, elapsed))
    }

    val duration: Double get() = durationMs / 1000.0

    companion object {
        /** Не длиннее суток: больше — ПК врёт. */
        private const val MAX_MS = 24.0 * 60 * 60 * 1000

        fun fromJson(body: JsonObject): RemoteState = RemoteState(
            track = (body["track"] as? JsonObject)?.let(::track),
            positionMs = millis(body["position_ms"]),
            durationMs = millis(body["duration_ms"]),
            playing = body.bool("playing") ?: false,
            volume = number(body["volume"])?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 1.0,
            repeatMode = text(body["repeat"])?.let { raw -> RepeatMode.entries.firstOrNull { it.raw == raw } } ?: RepeatMode.Off,
            shuffle = body.bool("shuffle") ?: false,
            liked = body.bool("liked") ?: false,
            queue = ((body["queue"] as? JsonArray) ?: JsonArray(emptyList()))
                .mapNotNull { (it as? JsonObject)?.let(::track) }
                .take(RemoteProtocol.QUEUE_LIMIT),
            contextTitle = text(body["context_title"]),
            device = (body["device"] as? JsonObject)?.let(::device),
        )

        private fun track(json: JsonObject): Track? = runCatching { SonarJson.decodeFromJsonElement(Track.serializer(), json) }.getOrNull()

        private fun device(json: JsonObject): Device? {
            val id = text(json["id"]) ?: return null
            val name = text(json["name"]) ?: return null
            return Device(id, name, text(json["kind"]))
        }

        private fun text(element: Any?): String? = (element as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun number(element: Any?): Double? = (element as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull

        /** Миллисекунды: только конечные и неотрицательные, не больше суток. */
        private fun millis(element: Any?): Int {
            val raw = number(element) ?: return 0
            return if (raw.isFinite() && raw > 0) minOf(raw, MAX_MS).toInt() else 0
        }
    }
}
