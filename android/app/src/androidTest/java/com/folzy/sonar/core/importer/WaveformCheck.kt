package com.folzy.sonar.core.importer

import android.content.Context
import com.folzy.sonar.playback.waveform.WaveformCache
import com.folzy.sonar.playback.waveform.WaveformSource
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.system.measureTimeMillis

/** mode=waveform. Проверка системного извлечения WAV и декодирования FLAC, без воспроизведения и записи в очередь. */
internal suspend fun checkWaveform(test: Context, directory: File): String {
    val rate = 48_000
    val frames = 2 * rate
    val pcm = ByteBuffer.allocate(44 + frames * 4).order(ByteOrder.LITTLE_ENDIAN)
    pcm.put("RIFF".toByteArray()).putInt(36 + frames * 4).put("WAVEfmt ".toByteArray())
        .putInt(16).putShort(1).putShort(2).putInt(rate).putInt(rate * 4).putShort(4).putShort(16)
        .put("data".toByteArray()).putInt(frames * 4)
    // Тот же тестовый сигнал в assets/waveform-check.flac. Записать bytes[44..] как signal.pcm и выполнить:
    // ffmpeg -f s16le -ar 48000 -ac 2 -i signal.pcm -frame_size 1000 -metadata_header_padding 0 -bitexact waveform-check.flac
    repeat(frames) { i ->
        val stereo = i in 24_000..<48_000
        pcm.putShort(if (stereo) 8192 else if (i == 0) Short.MIN_VALUE else 0)
        pcm.putShort(if (stereo) -8192 else if (i == frames - 1) 24576 else 0)
    }
    val cache = WaveformCache()
    val times = mutableListOf<String>()
    for (type in listOf("wav", "flac")) {
        val file = File.createTempFile("test-waveform", ".$type", directory)
        try {
            if (type == "wav") file.writeBytes(pcm.array())
            else test.assets.open("waveform-check.flac").use { input -> file.outputStream().use { input.copyTo(it) } }
            val source = WaveformSource(0, 1, "check:$type", 2000)
            val elapsed = measureTimeMillis {
                val peaks = checkNotNull(cache.load(source, file))
                for (width in listOf(4, 100, 400, 8000)) {
                    val expected = FloatArray(width)
                    expected[0] = 1f
                    expected.fill(0.25f, width / 4, width / 2)
                    expected[width - 1] = 0.75f
                    check(peaks.columns(width).contentEquals(expected))
                }
                check(cache.load(source.copy(epoch = 2), file) === peaks)
            }
            times.add("$type ${elapsed}ms")
        } finally {
            file.delete()
        }
    }
    return "waveform stereo 48000Hz, 4/100/400/8000 columns, cache hit, ${times.joinToString()}"
}
