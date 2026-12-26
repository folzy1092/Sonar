import Foundation

/// Portable, account-free preferences. Keep the v1 grammar in sync with shared/settings-profile.ts.
struct SettingsProfile: Equatable, Sendable {
    enum Field: String, CaseIterable, Sendable {
        case mode, discovery, language, genre, lyricsSize, lyricsMode, lyricsStyle, animations

        var key: String {
            switch self {
            case .mode: "wave.mode"
            case .discovery: "wave.discovery"
            case .language: "wave.track_language"
            case .genre: "wave.genre"
            case .lyricsSize: "lyrics.size"
            case .lyricsMode: "lyrics.mode"
            case .lyricsStyle: "lyrics.style"
            case .animations: "appearance.animations"
            }
        }

        fileprivate var allowed: Set<String> {
            switch self {
            case .mode: ["own", "fun", "calm", "sad", "hard", "night", "sleep", "popular", "focus", "fresh"]
            case .discovery: ["low", "medium", "high"]
            case .language: ["any", "en", "ru"]
            case .genre: ["any", "rap"]
            case .lyricsSize: ["S", "M", "L", "XL"]
            case .lyricsMode: ["words", "lines"]
            case .lyricsStyle: ["normal", "scale", "blur", "cinema", "shift"]
            case .animations: ["on", "off"]
            }
        }

        fileprivate func wireValue(_ value: SettingValue?) -> String? {
            switch value {
            case let .bool(enabled) where self == .animations: enabled ? "on" : "off"
            case let .string(raw) where self != .animations && allowed.contains(raw): raw
            default: nil
            }
        }

        fileprivate func value(_ raw: String) -> SettingValue {
            self == .animations ? .bool(raw == "on") : .string(raw)
        }
    }

    static let maxBytes = 2048
    static let fileExtension = "sonarprefs"
    static let typeIdentifier = "com.folzy.sonar.settings-profile"
    static let appPrefix = "sonar://settings/"
    private static let webPrefix = "https://try-sonar.ru/settings-share/#"
    private static let wirePrefix = "v1.ios."

    let values: [Field: String]
    private(set) var local: [String: SettingValue]?
    private(set) var portable: SettingsFileV3.Extras?

    private init(values: [Field: String]) { self.values = values }

    init?(_ raw: String) {
        guard raw.utf8.count <= Self.maxBytes, raw.hasPrefix(Self.wirePrefix),
              raw.utf8.allSatisfy({ (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0)
                  || $0 == 46 || $0 == 61 || $0 == 126 }) else { return nil }
        var values: [Field: String] = [:]
        for pair in raw.dropFirst(Self.wirePrefix.count).split(separator: "~", omittingEmptySubsequences: false) {
            let kv = pair.split(separator: "=", omittingEmptySubsequences: false)
            guard kv.count == 2, let field = Field(rawValue: String(kv[0])), values[field] == nil,
                  field.allowed.contains(String(kv[1])) else { return nil }
            values[field] = String(kv[1])
        }
        guard !values.isEmpty else { return nil }
        self.init(values: values)
    }

    init?(appURL: URL) {
        let rawURL = appURL.absoluteString
        guard rawURL.hasPrefix(Self.appPrefix) else { return nil }
        self.init(String(rawURL.dropFirst(Self.appPrefix.count)))
    }

    init?(file: Data) {
        if let portable = SettingsFileV3.decode(file) {
            self.init(values: [:])
            self.local = portable.local
            self.portable = portable.extras
            return
        }
        if let local = SettingsFileV2.decode(file) {
            self.init(values: [:])
            self.local = local
            return
        }
        guard file.count <= Self.maxBytes + 2 else { return nil }
        var content = file[...]
        if content.last == 10 {
            content.removeLast()
            if content.last == 13 { content.removeLast() }
        }
        guard let raw = String(data: Data(content), encoding: .utf8) else { return nil }
        self.init(raw)
    }

    @MainActor
    static func snapshot(_ store: SettingsStore) -> Self {
        var values: [Field: String] = [:]
        for field in Field.allCases {
            if let value = field.wireValue(store.value(field.key)) ??
                field.wireValue(SettingsStore.defaults[field.key]) { values[field] = value }
        }
        return Self(values: values)
    }

    var raw: String {
        Self.wirePrefix + Field.allCases.compactMap { field in
            values[field].map { field.rawValue + "=" + $0 }
        }.joined(separator: "~")
    }

    var link: String { Self.webPrefix + raw }
    var fileData: Data { Data((raw + "\n").utf8) }
    var updates: [String: SettingValue] {
        local ?? Dictionary(uniqueKeysWithValues: values.map { ($0.key.key, $0.key.value($0.value)) })
    }

    static func readLocal(from url: URL) throws -> Self {
        guard url.isFileURL, url.pathExtension.lowercased() == fileExtension else {
            throw CocoaError(.fileReadUnsupportedScheme)
        }
        #if os(iOS)
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        #endif
        guard try url.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile == true else {
            throw CocoaError(.fileReadCorruptFile)
        }
        let file = try FileHandle(forReadingFrom: url)
        defer { try? file.close() }
        // Read one byte beyond the limit; never decode an allowed-looking prefix of a larger file.
        var data = Data()
        let limit = SettingsFileV2.limit + 1
        while data.count < limit, let next = try file.read(upToCount: limit - data.count), !next.isEmpty {
            data.append(next)
        }
        guard let profile = Self(file: data) else { throw CocoaError(.fileReadCorruptFile) }
        return profile
    }
}
