import Foundation

enum ProbeMode: String, Codable, CaseIterable, Identifiable {
    case cellular, wifi, cellularVPN, wifiVPN, other
    var id: String { rawValue }
    var title: String {
        switch self {
        case .cellular: return NSLocalizedString("Мобильная", comment: "Метка режима сети")
        case .wifi: return "Wi-Fi"
        case .cellularVPN: return NSLocalizedString("Мобильная с VPN", comment: "Метка выбрана вручную")
        case .wifiVPN: return NSLocalizedString("Wi-Fi с VPN", comment: "Метка выбрана вручную")
        case .other: return NSLocalizedString("Другое", comment: "")
        }
    }
}

struct ProbeNetwork: Codable, Equatable {
    let state: String
    let interfaces: [String]
    let expensive: Bool
    let constrained: Bool
    let ipv4: Bool
    let ipv6: Bool
}

// No SSID, local IP, account or persistent device identifier.
struct ProbeNetworkEvent: Codable {
    let utc: String
    let network: ProbeNetwork
}

struct ProbeRecord: Codable, Identifiable {
    let schema: Int
    let id: UUID
    let appVersion: String
    let osVersion: String
    let startedUTC: String
    let offsetSeconds: Int
    let mode: ProbeMode
    let carrier: String?
    let region: String?
    var state: String
    var paths: [ProbeNetworkEvent]
    var attempts: [ProbeAttempt]

    static func begin(mode: ProbeMode, network: ProbeNetwork, carrier: String, region: String,
                      appVersion: String, osVersion: String, now: Date = Date()) -> Self {
        let start = utcString(now)
        return .init(schema: 1, id: UUID(), appVersion: appVersion, osVersion: osVersion,
                     startedUTC: start, offsetSeconds: TimeZone.current.secondsFromGMT(for: now),
                     mode: mode, carrier: cleanLabel(carrier), region: cleanLabel(region),
                     state: "running", paths: [.init(utc: start, network: network)], attempts: [])
    }

    static func utcString(_ date: Date) -> String {
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        return formatter.string(from: date)
    }

    // Optional human labels are not a free-form incident note. Reject whole input rather than
    // cleaning a URL/credential into something that might still identify its owner.
    static func cleanLabel(_ text: String) -> String? {
        let s = text.trimmingCharacters(in: .whitespacesAndNewlines)
        let allowed = CharacterSet.letters.union(.decimalDigits).union(CharacterSet(charactersIn: " -"))
        guard (1...48).contains(s.count), s.unicodeScalars.allSatisfy(allowed.contains),
              s.unicodeScalars.contains(where: CharacterSet.letters.contains),
              !s.split(separator: " ").contains(where: { $0.count > 22 }),
              !["bearer ", "token ", "basic ", "password ", "secret "].contains(where: { s.lowercased().contains($0) })
        else { return nil }
        return s
    }
}

struct ProbeHistory {
    let directory: URL
    private var file: URL { directory.appendingPathComponent("runs-v1.json") }
    private var fm: FileManager { .default }

    init(directory: URL? = nil) {
        self.directory = directory ?? FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("SonarProbe", isDirectory: true)
    }

    func read() throws -> [ProbeRecord] {
        do {
            let data = try Data(contentsOf: file)
            return Array(try JSONDecoder().decode([ProbeRecord].self, from: data).prefix(20))
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile { return [] }
    }

    func loadInterrupted() throws -> [ProbeRecord] {
        var records = try read()
        var changed = false
        for i in records.indices where records[i].state == "running" {
            records[i].state = "interrupted"
            changed = true
        }
        if changed { try write(records) }
        return records
    }

    func write(_ records: [ProbeRecord]) throws {
        var dir = directory
        try fm.createDirectory(at: dir, withIntermediateDirectories: true)
#if os(iOS)
        try fm.setAttributes([.protectionKey: FileProtectionType.complete], ofItemAtPath: dir.path)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try dir.setResourceValues(values)
#endif
        let data = try JSONEncoder().encode(Array(records.prefix(20)))
#if os(iOS)
        try data.write(to: file, options: [.atomic, .completeFileProtection])
#else
        try data.write(to: file, options: .atomic)
#endif
    }

    func clear() throws {
        do { try fm.removeItem(at: file) }
        catch let error as CocoaError where error.code == .fileNoSuchFile { }
    }
}
