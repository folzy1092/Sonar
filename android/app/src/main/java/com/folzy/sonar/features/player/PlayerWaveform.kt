package com.folzy.sonar.features.player

import androidx.compose.runtime.collectAsState
import com.folzy.sonar.core.share.LocalSettings
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.playback.waveform.WaveformCache
import com.folzy.sonar.playback.waveform.WaveformPeaks
import com.folzy.sonar.playback.waveform.WaveformSource
import com.folzy.sonar.ui.theme.Theme
import kotlin.math.sqrt

internal object WaveformSetting {
    private const val KEY = "player.waveform"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun set(context: Context, enabled: Boolean) {
        LocalSettings.drop(KEY)
        prefs(context).edit().putBoolean(KEY, enabled).apply()
    }

    @Composable
    fun rememberIsOn(): Boolean {
        val prefs = prefs(LocalContext.current)
        var on by remember(prefs) { mutableStateOf(prefs.getBoolean(KEY, false)) }
        DisposableEffect(prefs) {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { shared, key ->
                if (key == KEY || key == null) on = shared.getBoolean(KEY, false)
            }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        val local by LocalSettings.values.collectAsState()
        return local[KEY] as? Boolean ?: on
    }
}

private val cache by lazy { WaveformCache() }

@Composable
internal fun rememberPlayerWaveform(state: PlaybackState): WaveformPeaks? {
    val source = WaveformSource.from(state, WaveformSetting.rememberIsOn()) ?: return null
    var peaks by remember(source) { mutableStateOf<WaveformPeaks?>(null) }
    LaunchedEffect(source) {
        val player = PlaybackCommands.handoffService() ?: return@LaunchedEffect
        val file = player.waveformFile(source) ?: return@LaunchedEffect
        val result = cache.load(source, file) ?: return@LaunchedEffect
        if (player === PlaybackCommands.handoffService() && player.waveformFile(source) == file) peaks = result
    }
    return peaks
}

@Composable
internal fun WaveformTrack(peaks: WaveformPeaks, fraction: Float, height: Dp) {
    val progress = rememberUpdatedState(fraction)
    val color = Theme.text
    // Паузу, скраббирование и тики позиции показываем отсечением уже построенного контура.
    val drawing = remember(peaks, color) {
        Modifier.drawWithCache {
            val columns = peaks.columns((size.width / 3.dp.toPx()).toInt())
            val dx = size.width / columns.size
            val width = minOf(1.8.dp.toPx(), dx * 0.7f)
            val center = size.height / 2
            val bars = Path()
            columns.forEachIndexed { index, level ->
                val x = (index + 0.5f) * dx
                val half = maxOf(0.5f, sqrt(level) * (size.height - width) / 2)
                bars.moveTo(x, center - half)
                bars.lineTo(x, center + half)
            }
            val stroke = Stroke(width, cap = StrokeCap.Round)
            onDrawBehind {
                val edge = size.width * progress.value
                clipRect(right = edge) { drawPath(bars, color, style = stroke) }
                clipRect(left = edge) { drawPath(bars, color, alpha = 0.28f, style = stroke) }
            }
        }
    }
    Spacer(Modifier.fillMaxWidth().height(height).then(drawing))
}
