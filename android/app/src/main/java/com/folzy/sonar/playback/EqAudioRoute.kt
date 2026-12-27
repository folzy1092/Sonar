package com.folzy.sonar.playback

import android.media.AudioDeviceInfo
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.DefaultAudioSink
import java.lang.ref.WeakReference

/** Имя устройства для показа не участвует в сравнении. Для внешних устройств с неизвестным
 * адресом не подставляем тип или временный id, одинаковые у разных пар наушников. */
internal fun eqOutput(type: Int, raw: String?, name: String): EqOutput? {
    val port = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "port"
        else -> raw?.trim()?.takeUnless {
            it.isEmpty() || it == "00:00:00:00:00:00" || it == "02:00:00:00:00:00"
        } ?: return null
    }
    return EqOutput(eqLocalId("$type/$port"), name)
}

/** Фактический маршрут AudioTrack, а не перечень подключённых устройств.
 * Ссылку на системный вывод не удерживаем. Media3 сам управляет его временем жизни. */
@UnstableApi
internal class EqAudioRoute {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var latest = WeakReference<AudioTrack>(null)
    var changed: (() -> Unit)? = null
    private val routing = AudioRouting.OnRoutingChangedListener { if (latest.get() === it) changed?.invoke() }

    @Suppress("DEPRECATION")
    val provider = DefaultAudioSink.AudioTrackProvider { config, attributes, session, context ->
        val track = DefaultAudioSink.AudioTrackProvider.DEFAULT.getAudioTrack(config, attributes, session, context)
        latest = WeakReference(track)
        track.addOnRoutingChangedListener(routing, main)
        track
    }

    fun current(): EqOutput? = runCatching {
        val route = latest.get()?.routedDevice ?: return null
        val address = if (Build.VERSION.SDK_INT >= 28) route.address else null
        eqOutput(route.type, address, route.productName?.toString().orEmpty())
    }.getOrNull()

    fun close() {
        changed = null
        latest.clear()
    }
}
