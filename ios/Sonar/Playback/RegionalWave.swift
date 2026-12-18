import Foundation

/// Opt-in editorial scene selection. The raw values are local to this iPhone experiment, not a sync setting.
enum WaveDiscovery: String, CaseIterable, Hashable, Sendable, Identifiable {
    case taste, us, ru

    static let initial: Self = .taste

    /// This QA has no session-bound full-stream resolver. Scene selection must never enter playback.
    var canStartPlayback: Bool { self == .taste }

    static let unavailable = "Воспроизведение подборок США и России пока отключено"

    var id: Self { self }

    var title: String {
        switch self {
        case .taste: "По вкусу"
        case .us: "США"
        case .ru: "Россия"
        }
    }

    /// Display only. The title must never identify the security or playback policy of a queue.
    var context: String {
        switch self {
        case .taste: "Sonar Mix"
        case .us: "Sonar Mix · США"
        case .ru: "Sonar Mix · Россия"
        }
    }

    /// Canonical artist accounts, selected by scene, never guessed from their names or a search result.
    /// US includes collaborators on that scene (e.g. Drake/OVO), not a claim about nationality.
    var profiles: [String] {
        switch self {
        case .taste: []
        case .us: ["lil_peep", "octobersveryown", "jahseh-onfroy", "slayr", "sleepy-hallow-880571354", "user-915900202"]
        case .ru: ["gonefludda", "nesatyi", "icegergert-685473693", "boulevard_depo"]
        }
    }
}

struct RegionalWaveLease: Equatable, Sendable {
    let choice: WaveDiscovery
    let appAccount: String
    let queue: Int
    let intent: Int

    func canPublish(against current: Self, offline: Bool, inRoom: Bool, remote: Bool) -> Bool {
        self == current && choice != .taste && !offline && !inRoom && !remote
    }
}

struct RegionalWaveScope: Hashable, Sendable {
    let choice: WaveDiscovery
    let appAccount: String
    let providerAccount: String
}

struct RegionalWaveItem: Sendable {
    let profile: String
    let track: Track
    /// The provider's release-date field only. Not inferred from a new upload or proof of a first-ever release.
    let release: String?
    let upload: String?

    func rank(today: Int) -> Int {
        if WaveMath.isFresh(release, today: today) { return 0 }
        if release == nil, WaveMath.isFresh(upload, today: today) { return 1 }
        return 2
    }

    func reason(today: Int) -> String {
        switch rank(today: today) {
        case 0: "Недавняя дата релиза в каталоге SoundCloud"
        case 1: "Недавняя публикация на SoundCloud, без подтверждённой даты релиза"
        default: "Из каталога артиста в подборке сцены"
        }
    }
}

struct RegionalWaveCache {
    private var entries: [RegionalWaveScope: (at: Date, items: [RegionalWaveItem])] = [:]

    mutating func store(_ items: [RegionalWaveItem], scope: RegionalWaveScope, now: Date) {
        guard scope.choice != .taste, !items.isEmpty,
              items.allSatisfy({ scope.choice.profiles.contains($0.profile) && $0.track.ref.hasPrefix("sc:") }) else { return }
        // Small in-memory cache. Never keep entries from a different app/service account.
        entries = entries.filter {
            $0.key.appAccount == scope.appAccount && $0.key.providerAccount == scope.providerAccount
        }
        entries[scope] = (now, items)
    }

    func lookup(_ scope: RegionalWaveScope, now: Date, offline: Bool) -> [RegionalWaveItem]? {
        guard !offline, let entry = entries[scope] else { return nil }
        let age = now.timeIntervalSince(entry.at)
        return age >= 0 && age < 15 * 60 ? entry.items : nil
    }

    mutating func clear() { entries.removeAll() }
}

enum RegionalWavePlan {
    /// Interleave artist buckets within each tier. Never go outside the requested scene.
    static func lineup(
        _ candidates: [RegionalWaveItem], region: WaveDiscovery, today: Int,
        disliked: Set<String>, neverArtists: Set<String>, profileOrder: [String], limit: Int = 36
    ) -> [RegionalWaveItem] {
        guard region != .taste, limit > 0 else { return [] }
        var byProfile: [String: [RegionalWaveItem]] = [:]
        for row in candidates where region.profiles.contains(row.profile) && row.track.ref.hasPrefix("sc:")
            && row.track.available && !disliked.contains(row.track.ref)
            && !row.track.artistKeys.contains(where: { neverArtists.contains($0) }) {
            byProfile[row.profile, default: []].append(row)
        }
        var seen = Set<String>()
        var out: [RegionalWaveItem] = []
        let profiles = profileOrder.filter { region.profiles.contains($0) }
        for tier in 0...2 {
            let groups = profiles.map { profile in
                (byProfile[profile] ?? []).filter { $0.rank(today: today) == tier }
            }
            for index in 0..<(groups.map(\.count).max() ?? 0) {
                for group in groups where group.indices.contains(index) {
                    let row = group[index]
                    guard seen.insert(row.track.ref).inserted else { continue }
                    out.append(row)
                    if out.count == limit { return out }
                }
            }
        }
        return out
    }
}
