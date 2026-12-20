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
