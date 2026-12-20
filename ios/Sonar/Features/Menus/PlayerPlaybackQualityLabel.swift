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
