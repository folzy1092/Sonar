/// Подпись текущего источника может включать имя сервиса или только
/// транспорт. В меню качества показываем только известный аудиоформат.
enum PlayerPlaybackQualityLabel {
    private static let codecs = ["AAC", "MP3", "FLAC", "ALAC", "OPUS", "VORBIS", "WAV", "AIFF", "PCM"]

    static func display(_ raw: String?) -> String? {
        guard let raw, let source = raw.split(separator: "·").first else { return nil }
        let words = source.split(whereSeparator: \.isWhitespace)
        guard let codec = words.first?.uppercased(), codecs.contains(codec) else { return nil }
        guard words.count > 1, let bitrate = Int(words[1]), bitrate > 0 else { return codec }
        return "\(codec) \(bitrate)"
    }
}

extension PlayerPlaybackQualityLabel {
    static func container(_ ext: String?) -> String? {
        switch ext?.lowercased() {
        case "m4a", "mp4", "m4b": "MP4"
        case "mp3": "MP3"
        case "flac": "FLAC"
        case "wav": "WAV"
        case "ogg", "opus": "Ogg"
        case "webm": "WebM"
        case "aiff", "aif": "AIFF"
        case "aac": "AAC"
        default: nil
        }
    }

    static func frequency(_ hz: Double?) -> Int? {
        guard let hz, hz.isFinite, (1...999_999).contains(hz) else { return nil }
        return Int(hz.rounded())
    }
}

struct PlaybackSignalRow: Identifiable {
    let id: String
    let value: String
}
