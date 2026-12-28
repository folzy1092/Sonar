package com.folzy.sonar.playback

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal enum class InterruptionMode(val raw: String) {
    Smooth("duck"), Pause("pause"), Immediate("none");

    companion object {
        const val KEY = "audio.on_interruption"
        fun read(raw: String?) = entries.firstOrNull { it.raw == raw } ?: Smooth
    }
}

/**
 * Фокус остаётся у Media3. Пока звук подавлен, устанавливаем начальный уровень на обеих деках.
 * Таймер меняет только множитель громкости, он никогда не запускает воспроизведение.
 */
internal class AudioInterruption(
    private val scope: CoroutineScope,
    private val clockMs: () -> Long,
    private val output: (Float) -> Unit,
) {
    private var waiting = false
    private var fade: Job? = null
    private var factor = 1f
        set(value) {
            if (field == value) return
            field = value
            output(baseGain * field)
        }

    // Сон, итоги и переход в офлайн работают со своим исходным уровнем и во время возврата фокуса.
    var baseGain = 1f
        set(value) {
            field = value.coerceIn(0f, 1f)
            output(field * factor)
        }

    /** true — снять намерение играть сразу, чтобы Media3 не запустил музыку при возврате фокуса. */
    fun suppressed(mode: InterruptionMode, wantsPlay: Boolean): Boolean {
        fade?.cancel()
        waiting = wantsPlay && mode == InterruptionMode.Smooth
        factor = if (waiting) START else 1f
        return wantsPlay && mode == InterruptionMode.Pause
    }

    fun playing() {
        if (!waiting) return
        waiting = false
        val start = clockMs()
        fade = scope.launch {
            while (true) {
                val elapsed = (clockMs() - start).coerceAtLeast(0)
                if (elapsed >= DURATION_MS) break
                factor = START + (1f - START) * (elapsed.toFloat() / DURATION_MS)
                delay(minOf(40L, DURATION_MS - elapsed))
            }
            factor = 1f
        }
    }

    fun reset() {
        waiting = false
        fade?.cancel()
        fade = null
        factor = 1f
    }

    private companion object {
        const val DURATION_MS = 2_000L
        const val START = 0.2f
    }
}

internal object GaplessPlayback {
    const val KEY = "audio.gapless"

    /** Сведение и кроссфейд подготавливают второй дек самостоятельно. */
    fun preload(enabled: Boolean, overlap: Boolean) = enabled && !overlap

    /** Если Exo уже перешёл на элемент 1, не вынимаем звучащий трек до onMediaItemTransition. */
    fun canDrop(currentIndex: Int, count: Int) = currentIndex == 0 && count > 1
}
