package com.folzy.sonar.playback

import com.folzy.sonar.playback.fx.EqMath
import java.security.MessageDigest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal enum class EqDevice(val title: String) { Headphones("Наушники"), Speaker("Колонка"), Car("Машина") }
internal enum class EqLayer { Track, Session, Device, Global }
internal data class EqOutput(val key: String, val label: String)

internal fun eqLocalId(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray()).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

@Serializable
internal data class EqSaved(
    val profiles: Map<EqDevice, List<Double>> = emptyMap(),
    val links: Map<String, EqDevice> = emptyMap(),
) {
    companion object {
        fun read(raw: String?): EqSaved {
            if (raw == null) return EqSaved()
            val valid = runCatching { Json.decodeFromString(serializer(), raw) }.getOrNull() ?: return EqSaved()
            val curves = valid.profiles.filterValues { values ->
                values.size == EqMath.BANDS && values.all { it.isFinite() && it in -EqMath.MAX_DB..EqMath.MAX_DB }
            }
            return EqSaved(curves, valid.links.filter { it.key.length == 64 && it.value in curves })
        }
    }
}

internal data class EqChoice(val name: String, val gains: List<Double>)

/** Оба конца сравнения неизменны при движении ползунка, округляем в пределах шага самого EQ. */
internal data class EqCompare(val token: Long, val a: EqChoice, val b: EqChoice, val pickB: Boolean = true, val percent: Int = 0) {
    fun curve(): List<Double> {
        if (percent <= 0) return a.gains
        if (percent >= 100) return b.gains
        return a.gains.indices.map { EqMath.clamp((a.gains[it] * (100 - percent) + b.gains[it] * percent) / 100) }
    }

    fun choose(item: EqChoice) = if (pickB) copy(b = item, percent = 100) else copy(a = item, percent = 0)
}

internal data class EqLayerState(
    val generation: Long = 0,
    val base: List<Double> = EqMath.flat,
    val saved: EqSaved = EqSaved(),
    val output: EqOutput? = null,
    val device: EqDevice? = null,
    val session: List<Double>? = null,
    val ref: String? = null,
    val track: List<Double>? = null,
    val bypassTrack: Boolean = false,
    val compare: EqCompare? = null,
) {
    val trackOn get() = track != null && !bypassTrack
    val layer get() = when {
        trackOn -> EqLayer.Track
        session != null -> EqLayer.Session
        device != null -> EqLayer.Device
        else -> EqLayer.Global
    }
    fun belowTrack() = session ?: saved.profiles[device] ?: base
    val gains get() = compare?.curve() ?: track?.takeUnless { bypassTrack } ?: belowTrack()
}

/** Профили и связи живут только в player, отдельно от переносимых audio.eq и пользовательских пресетов.
 * У каждого трека свой ключ, чтобы перетаскивание полосы не переписывало всю медиатеку. */
internal class EqProfiles(
    private val store: SoundStore, base: List<Double>,
    private val writeBase: (List<Double>) -> Unit,
    private val publish: (List<Double>) -> Unit,
) {
    private val mutable = MutableStateFlow(EqLayerState(base = base))
    val state = mutable.asStateFlow()
    private val now get() = mutable.value
    private var scope = "eq.local.default"
    private var lastToken = 0L

    private fun show(next: EqLayerState) {
        mutable.value = next
        publish(next.gains)
    }

    @Synchronized
    fun owner(server: String?, user: String?) {
        scope = "eq.local." + eqLocalId(server.orEmpty() + "\u0000" + (user?.let { "u:$it" } ?: "guest"))
        val saved = EqSaved.read(store.getString(scope))
        show(EqLayerState(now.generation + 1, now.base, saved, now.output, saved.links[now.output?.key]))
    }

    @Synchronized
    fun reload(gains: List<Double>) {
        show(now.copy(base = gains, compare = null))
    }

    private fun trackKey(ref: String) = "$scope.track." + eqLocalId(ref)

    private fun read(ref: String): List<Double>? = store.getString(trackKey(ref))?.let { raw ->
        EqMath.parse(raw).takeIf { EqMath.encode(it) == raw }
    }

    @Synchronized
    fun playing(ref: String?) {
        if (now.ref == ref) return
        show(now.copy(ref = ref, track = ref?.let(::read), bypassTrack = false, compare = null))
    }

    /** У подготовленного дека B другой трек. Примерка на A к нему не относится. */
    @Synchronized
    fun forDeck(ref: String?): List<Double> =
        if (ref == null || ref == now.ref) now.gains else read(ref) ?: now.belowTrack()

    @Synchronized
    fun route(output: EqOutput?) {
        if (now.output == output) return
        val device = now.saved.links[output?.key] ?: now.device?.takeIf { now.output == null }
        show(now.copy(output = output, device = device, compare = null))
    }

    private fun commit(saved: EqSaved, device: EqDevice?) {
        store.putString(scope, Json.encodeToString(EqSaved.serializer(), saved))
        show(now.copy(saved = saved, device = device, compare = null))
    }

    @Synchronized
    fun saveDevice(device: EqDevice, shown: EqLayerState) {
        if (shown != now || now.compare != null) return
        commit(now.saved.copy(profiles = now.saved.profiles + (device to now.gains)), device)
    }

    @Synchronized
    fun useDevice(device: EqDevice?, shown: EqLayerState) {
        if (shown != now || device != null && device !in now.saved.profiles) return
        show(now.copy(device = device, compare = null))
    }

    @Synchronized
    fun link(device: EqDevice?, shown: EqLayerState) {
        val key = now.output?.key ?: return
        if (shown != now || device != null && device !in now.saved.profiles) return
        val links = if (device == null) now.saved.links - key else now.saved.links + (key to device)
        commit(now.saved.copy(links = links), device)
    }

    @Synchronized
    fun unlinkAll(shown: EqLayerState) {
        if (shown == now) commit(now.saved.copy(links = emptyMap()), null)
    }

    @Synchronized
    fun toggleSession(shown: EqLayerState) {
        if (shown != now) return
        show(now.copy(session = if (now.session == null) now.gains else null, compare = null))
    }

    @Synchronized
    fun toggleTrack(shown: EqLayerState) {
        val ref = now.ref ?: return
        if (shown != now) return
        val curve = now.track ?: now.gains.also { store.putString(trackKey(ref), EqMath.encode(it)) }
        show(now.copy(track = curve, bypassTrack = now.trackOn, compare = null))
    }

    @Synchronized
    fun edit(values: List<Double>) {
        val gains = EqMath.normalize(values)
        when (now.layer) {
            EqLayer.Track -> {
                store.putString(trackKey(checkNotNull(now.ref)), EqMath.encode(gains))
                show(now.copy(track = gains, compare = null))
            }
            EqLayer.Session -> show(now.copy(session = gains, compare = null))
            EqLayer.Device -> {
                val device = checkNotNull(now.device)
                commit(now.saved.copy(profiles = now.saved.profiles + (device to gains)), device)
            }
            EqLayer.Global -> {
                writeBase(gains)
                show(now.copy(base = gains, compare = null))
            }
        }
    }

    @Synchronized
    fun compare(name: String, shown: EqLayerState) {
        if (now != shown || now.compare != null) return
        val choice = EqChoice(name, now.gains.toList())
        show(now.copy(compare = EqCompare(++lastToken, choice, choice)))
    }

    @Synchronized
    fun preview(token: Long, change: (EqCompare) -> EqCompare) {
        val mix = now.compare?.takeIf { it.token == token } ?: return
        show(now.copy(compare = change(mix)))
    }

    @Synchronized
    fun finish(token: Long, save: Boolean) {
        if (now.compare?.token != token) return
        if (save) edit(now.gains) else show(now.copy(compare = null))
    }
}
