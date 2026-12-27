package com.folzy.sonar.playback

/** Label the decoder's input stream, never the container or an unverified provider preference. */
internal object PlaybackAudioQuality {
    fun label(
        trackRef: String?,
        decoderRef: String?,
        loading: Boolean,
        sampleMimeType: String?,
        averageBitrate: Int?,
    ): String? {
        if (loading || trackRef == null || decoderRef != trackRef) return null
        val codec = when (sampleMimeType) {
            "audio/mp4a-latm", "audio/aac" -> "AAC"
            "audio/mpeg" -> "MP3"
            "audio/flac" -> "FLAC"
            "audio/opus" -> "Opus"
            "audio/vorbis" -> "Vorbis"
            "audio/alac" -> "ALAC"
            "audio/raw" -> "PCM"
            else -> return null
        }
        // Format.NO_VALUE is -1. Do not invent a typical rate for adaptive or unknown streams.
        val kbps = (averageBitrate ?: 0) / 1000
        return if (kbps > 0) "$codec $kbps" else codec
    }
}

/** Снимок для меню. Ссылки на поток, имя системного устройства и имена файлов не сохраняются. */
data class AudioSignal(
    val local: Boolean,
    val service: com.folzy.sonar.core.model.ServiceID?,
    val requestedKbps: Int?,
    val high: Boolean?,
    val hls: Boolean,
    val sampleRate: Int? = null,
    val container: String? = null,
    val rate: Float? = null,
    val eq: Boolean = false,
    val pitch: Boolean = false,
    val blend: Boolean = false,
    val original: Boolean = true,
    val effectChannels: Int? = null,
) {
    fun decoded(hz: Int, mime: String?, speed: Float, pitched: Boolean, equalized: Boolean, mixing: Boolean) =
        copy(sampleRate = hz.takeIf { it > 0 }, rate = speed.takeIf { it.isFinite() && it > 0 },
            pitch = pitched, eq = equalized, blend = mixing,
            container = when (mime?.substringBefore(';')?.trim()?.lowercase()) {
                "audio/mp4", "video/mp4" -> "MP4"
                "audio/flac", "audio/x-flac" -> "FLAC"
                "audio/ogg", "application/ogg" -> "Ogg"
                "audio/mpeg" -> "MPEG Audio"
                "audio/webm", "video/webm" -> "WebM"
                "audio/wav", "audio/x-wav" -> "WAV"
                "audio/aac" -> "AAC"
                "video/mp2t" -> "MPEG-TS"
                else -> null
            })
}
