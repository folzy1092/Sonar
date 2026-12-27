package com.folzy.sonar.playback.fx

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.net.OfflineFlag
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.pow

@Serializable
data class HeadphoneFilter(
    val type: String, val fc: Double, val q: Double, @SerialName("gain_db") val gain: Double,
) {
    fun coefficients(rate: Double): Biquad = when {
        !EqMath.available(fc, rate) -> Biquad.IDENTITY
        type == "PK" -> Biquad.peaking(fc, gain, q, rate)
        type == "LSC" -> Biquad.lowShelf(fc, gain, rate)
        type == "HSC" -> Biquad.highShelf(fc, gain, rate)
        else -> Biquad.IDENTITY
    }
}

/** Контракт HeadphoneEQ.swift и headphones.ts. Профиль остаётся на этом устройстве. */
@Serializable
data class HeadphoneProfile(
    val id: String, val name: String, val source: String, val form: String? = null,
    @SerialName("preamp_db") val preamp: Double, val filters: List<HeadphoneFilter>,
) {
    val gain: Float get() = 10.0.pow(preamp / 20).toFloat()
    fun encode(): String = SonarJson.encodeToString(serializer(), this)

    companion object {
        const val KEY = "audio.headphones"
        const val ON = "audio.headphones_on"

        fun stored(text: String?): HeadphoneProfile? = if (text.isNullOrBlank()) null else try {
            (SonarJson.parseToJsonElement(text) as? JsonObject)?.let(::parse)
        } catch (_: IllegalArgumentException) { null }

        fun parse(raw: JsonObject): HeadphoneProfile? {
            fun JsonObject.number(key: String, limits: ClosedFloatingPointRange<Double>) =
                (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.takeIf { it in limits }
            val preamp = raw.number("preamp_db", -30.0..10.0) ?: return null
            val filters = (raw["filters"] as? JsonArray)?.take(SoundEffects.MAX_FILTERS)?.map {
                val filter = it as? JsonObject ?: return null
                val type = filter.text("type")?.takeIf { t -> t == "PK" || t == "LSC" || t == "HSC" } ?: return null
                HeadphoneFilter(type, filter.number("fc", 10.0..24000.0) ?: return null,
                    filter.number("q", 0.05..20.0) ?: return null, filter.number("gain_db", -30.0..30.0) ?: return null)
            }?.takeIf { it.isNotEmpty() } ?: return null
            return HeadphoneProfile(raw.text("id") ?: return null, raw.text("name") ?: return null,
                raw.text("source") ?: return null, raw.text("form"), preamp, filters)
        }
    }
}

private fun JsonObject.text(key: String) =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

internal data class HeadphoneHit(val id: String, val name: String, val source: String)

internal class HeadphoneCatalog(private val fetch: suspend (String, List<Pair<String, String>>) -> JsonObject) {
    constructor(api: ApiClient) : this({ path, params -> api.send("GET", path, JsonObject.serializer(), query = params) })
    private val key = Regex("[0-9a-f]{12}")

    suspend fun search(input: String): List<HeadphoneHit> {
        val query = input.trim().take(80)
        if (OfflineFlag.isOn || query.isBlank()) return emptyList()
        val found = fetch("eq/headphones", listOf("q" to query))["items"] as? JsonArray ?: return emptyList()
        return found.mapNotNull {
            val row = it as? JsonObject ?: return@mapNotNull null
            HeadphoneHit(row.text("id")?.takeIf(key::matches) ?: return@mapNotNull null,
                row.text("name") ?: return@mapNotNull null, row.text("source") ?: return@mapNotNull null)
        }.distinctBy { it.id }
    }

    suspend fun load(hit: HeadphoneHit): HeadphoneProfile? {
        if (OfflineFlag.isOn || !key.matches(hit.id)) return null
        return HeadphoneProfile.parse(fetch("eq/headphones/${hit.id}", emptyList()))?.takeIf {
            it.id == hit.id && it.name == hit.name && it.source == hit.source
        }
    }
}
