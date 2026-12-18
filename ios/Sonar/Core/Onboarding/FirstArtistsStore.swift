import Foundation
import Observation

struct StarterArtist: Codable, Equatable, Sendable {
    var ref: String
    var name: String
    var source: ServiceID
}

struct StarterArtistOption: Equatable, Sendable, Identifiable {
    var artist: StarterArtist
    var avatar: String?
    var example: String
    var id: String { artist.ref }
}

enum StarterArtistCatalog {
    private static func option(_ ref: ArtistRef, source: ServiceID, example: String = "") -> StarterArtistOption? {
        let name = ref.name.trimmingCharacters(in: .whitespacesAndNewlines)
        let prefix = source.rawValue + "a:"
        guard !name.isEmpty, ref.ref.hasPrefix(prefix), ref.ref.count > prefix.count, ref.ref != prefix + "0" else { return nil }
        return StarterArtistOption(artist: StarterArtist(ref: ref.ref, name: name, source: source), avatar: ref.avatarURL, example: example)
    }

    static func liked(_ tracks: [Track], source: ServiceID) -> [StarterArtistOption] {
        var seenTracks = Set<String>(), order: [String] = [], artists: [String: StarterArtistOption] = [:], counts: [String: Int] = [:]
        for track in tracks where track.available && seenTracks.insert(track.ref).inserted {
            var credited = Set<String>()
            for credit in track.artists where credited.insert(credit.ref).inserted {
                guard let match = option(credit, source: source, example: track.title) else { continue }
                if artists[match.id] == nil { order.append(match.id); artists[match.id] = match }
                counts[match.id, default: 0] += 1
            }
        }
        let sorted = order.enumerated().sorted {
            let lhs = counts[$0.element, default: 0], rhs = counts[$1.element, default: 0]
            return lhs == rhs ? $0.offset < $1.offset : lhs > rhs
        }
        return sorted.prefix(8).compactMap { artists[$0.element] }
    }

    static func matches(_ artists: [Artist], tracks: [Track], source: ServiceID) -> [StarterArtistOption] {
        let tracks = tracks.filter(\.available)
        var examples: [String: String] = [:], shown = Set<String>()
        for track in tracks {
            for a in track.artists where examples[a.ref] == nil { examples[a.ref] = track.title }
        }
        let refs = artists.map { ArtistRef(ref: $0.ref, name: $0.name, avatarURL: $0.avatarURL) } + tracks.flatMap(\.artists)
        return Array(refs.compactMap { a in
            guard let item = option(a, source: source, example: examples[a.ref] ?? ""), shown.insert(item.id).inserted else { return nil }
            return item
        }.prefix(16))
    }

    static func search(_ query: String, source: ServiceID) async throws -> [StarterArtistOption] {
        async let artists = try? artistResults(query, source: source)
        async let tracks = try? trackResults(query, source: source)
        let (found, tracksFound) = await (artists, tracks)
        guard found != nil || tracksFound != nil else { throw APIError.serverOff }
        let results = matches(found ?? [], tracks: tracksFound ?? [], source: source)
        let byName = Dictionary(grouping: results, by: { $0.artist.name.lowercased() })
        return await withTaskGroup(of: (Int, StarterArtistOption).self) { group in
            for (index, option) in results.enumerated() {
                let item = option
                guard option.example.isEmpty, byName[option.artist.name.lowercased(), default: []].count > 1 else { continue }
                group.addTask {
                    var enriched = item
                    let page = try? await MusicCore.shared.artist(item.id)
                    enriched.example = page?.tracks.first(where: { $0.available })?.title ?? ""
                    return (index, enriched)
                }
            }
            var enriched = results
            for await (index, value) in group { enriched[index] = value }
            return enriched
        }
    }

    private static func artistResults(_ query: String, source: ServiceID) async throws -> [Artist] {
        if source == .sp { return try await SpotifyCore.shared.searchMore(query, limit: 12).artists }
        guard let service = Service(id: source) else { return [] }
        return try await MusicCore.shared.searchMore(query, in: service, limit: 12).artists
    }

    private static func trackResults(_ query: String, source: ServiceID) async throws -> [Track] {
        if source == .sp { return try await SpotifyCore.shared.search(query, limit: 24) }
        // SoundCloud track results credit the uploader; dedicated artist search gives actual profiles.
        guard source != .sc, let service = Service(id: source) else { throw APIError.serverOff }
        return try await MusicCore.shared.search(query, in: service, limit: 24)
    }
}

@MainActor
@Observable
final class FirstArtistsStore {
    static let shared = FirstArtistsStore()

    struct Decision: Decodable, Sendable {
        enum Status: String, Decodable, Sendable { case legacy, pending, selected, skipped }
        var status: Status
        var pendingService: ServiceID?
        var connectionGeneration: Int?
        var serviceGenerations: [String: Int]?
        var artists: [StarterArtist]
    }

    private struct ServiceEvent: Codable, Equatable, Sendable {
        var source: ServiceID
        var connected: Bool
        var expectedGeneration: Int
    }
    struct ServiceChange: Sendable { let id: String; let source: ServiceID; let revision: Int; let serial: Int }

    private struct Save: Encodable, Sendable {
        var artists: [StarterArtist]
        var connectionGeneration: Int? = nil
    }

    private(set) var accountID: String?
    private(set) var decision: Decision?
    private(set) var requested = false
    private(set) var pendingSkip = false
    private(set) var saving = false
    private(set) var failed = false
    private var connected: Set<ServiceID> = []
    private var events: [ServiceEvent] = []
    @ObservationIgnored private var request: Task<Void, Never>?
    @ObservationIgnored private var epoch = 0
    @ObservationIgnored private var eventSerial = 0
    @ObservationIgnored private var changes: [ServiceID: Int] = [:]

    var source: ServiceID? {
        guard decision?.status == .pending, decision?.connectionGeneration != nil, !pendingSkip,
              let source = decision?.pendingService, connected.contains(source),
              !events.contains(where: { $0.source == source }) else { return nil }
        return source
    }

    var generation: Int? { source == nil ? nil : decision?.connectionGeneration }

    var selected: [StarterArtist] {
        guard accountID == AccountStore.shared.user?.id, decision?.status == .selected else { return [] }
        return decision?.artists ?? []
    }

    var selectedKey: String? {
        guard let accountID, !selected.isEmpty else { return nil }
        return accountID + ":" + selected.map(\.ref).joined(separator: "|")
    }

    func samples(for artists: [StarterArtist], disliked: Set<String>) async -> [(artist: StarterArtist, track: Track)] {
        let start = selectedKey
        let distinct = Array(Set(artists.map(\.source)))
        var byService: [ServiceID: [Track]] = [:]
        await withTaskGroup(of: (ServiceID, [Track]).self) { group in
            for source in distinct {
                group.addTask { (source, (try? await MusicCore.shared.starterLikes(source)) ?? []) }
            }
            for await (key, tracks) in group { byService[key] = tracks }
        }
        guard !Task.isCancelled, !OfflineMode.shared.isOn, start == selectedKey else { return [] }
        var result: [(artist: StarterArtist, track: Track)] = []
        for artist in artists {
            let eligible: (Track) -> Bool = { $0.available && !disliked.contains($0.ref) && $0.artists.contains { $0.ref == artist.ref } }
            if let liked = byService[artist.source]?.first(where: eligible) {
                result.append((artist, liked))
            } else if let top = try? await MusicCore.shared.artist(artist.ref).tracks, let next = top.first(where: eligible) {
                result.append((artist, next))
            }
        }
        return !Task.isCancelled && !OfflineMode.shared.isOn && start == selectedKey ? result : []
    }

    private func key(_ id: String, _ field: String) -> String { "sonar.firstArtists.\(id).\(field)" }

    func selectAccount(_ id: String?) {
        guard id != accountID else { return }
        epoch &+= 1
        changes.removeAll()
        request?.cancel()
        request = nil
        decision = nil
        connected = []
        saving = false
        failed = false
        accountID = id
        let defaults = UserDefaults.standard
        requested = id.map { defaults.bool(forKey: key($0, "requested")) } ?? false
        pendingSkip = id.map { defaults.bool(forKey: key($0, "skip")) } ?? false
        events = id.flatMap { defaults.data(forKey: key($0, "events")) }
            .flatMap { try? JSONDecoder().decode([ServiceEvent].self, from: $0) } ?? []
    }

    func beginServiceChange(_ id: String?, _ source: ServiceID) -> ServiceChange? {
        guard let id, id == AccountStore.shared.user?.id else { return nil }
        selectAccount(id)
        eventSerial &+= 1
        changes[source] = eventSerial
        let latest = decision?.serviceGenerations?[source.rawValue] ?? 0
        let pending = events.filter { $0.source == source }.map { $0.expectedGeneration + 1 }.max() ?? 0
        return ServiceChange(id: id, source: source, revision: max(latest, pending), serial: eventSerial)
    }

    func cancelServiceChange(_ change: ServiceChange?) {
        guard let change, change.id == accountID, changes[change.source] == change.serial else { return }
        changes[change.source] = nil
    }

    func serviceEvent(_ change: ServiceChange?, connected: Bool) {
        guard let change, change.id == AccountStore.shared.user?.id, change.id == accountID,
              changes[change.source] == change.serial else { return }
        changes[change.source] = nil
        let event = ServiceEvent(source: change.source, connected: connected, expectedGeneration: change.revision)
        if events.last != event { events = Array((events + [event]).suffix(16)); persist(change.id) }
        refresh()
    }

    func next() {
        guard let accountID else { return }
        requested = true
        UserDefaults.standard.set(true, forKey: key(accountID, "requested"))
        refresh()
    }

    private func persist(_ id: String) {
        UserDefaults.standard.set(try? JSONEncoder().encode(events), forKey: key(id, "events"))
    }

    private func accept(_ state: Decision, account id: String) {
        decision = state
        if state.status != .pending {
            requested = false
            pendingSkip = false
            UserDefaults.standard.removeObject(forKey: key(id, "requested"))
            UserDefaults.standard.removeObject(forKey: key(id, "skip"))
        }
    }

    private func active(_ id: String, _ epoch: Int) -> Bool {
        self.epoch == epoch && id == AccountStore.shared.user?.id && !OfflineMode.shared.isOn && !Task.isCancelled
    }

    func refresh() {
        guard let id = accountID, request == nil, !saving, active(id, epoch) else { return }
        let generation = epoch
        request = Task {
            defer { if generation == epoch { request = nil } }
            do {
                let api = try AccountStore.shared.api().client
                let state = try await api.send("GET", "onboarding/artists", as: Decision.self)
                let services = await MusicCore.shared.status()
                let spotify = await SpotifyCore.shared.account
                guard active(id, generation) else { return }
                var present = Set<ServiceID>()
                if services.soundCloud != nil { present.insert(.sc) }
                if services.yandex != nil { present.insert(.ym) }
                if services.youtube != nil { present.insert(.yt) }
                if spotify != nil { present.insert(.sp) }
                connected = present
                accept(state, account: id)
                while let event = events.first, active(id, generation) {
                    if decision?.status == .pending {
                        do {
                            let after = try await api.send("PUT", "onboarding/artists/service", body: event, as: Decision.self)
                            guard active(id, generation) else { return }
                            accept(after, account: id)
                        } catch let error as APIError where error.status == 409 {
                            guard active(id, generation) else { return }
                            events.removeAll { $0.source == event.source }
                            persist(id)
                            let synced = try await api.send("GET", "onboarding/artists", as: Decision.self)
                            guard active(id, generation) else { return }
                            accept(synced, account: id)
                            continue
                        }
                    }
                    events.removeFirst()
                    persist(id)
                }
                if pendingSkip && decision?.status == .pending && active(id, generation) {
                    let after = try await api.send("PUT", "onboarding/artists", body: Save(artists: []), as: Decision.self)
                    if active(id, generation) { accept(after, account: id) }
                }
            } catch {
                // На старом сервере, офлайн или при временном сбое обычный плеер не запираем.
            }
        }
    }

    func remove(_ artist: StarterArtist) async -> Bool {
        guard let id = accountID, !saving, active(id, epoch) else { return false }
        let generation = epoch
        saving = true
        defer { if generation == epoch { saving = false } }
        await request?.value
        guard active(id, generation) else { return false }
        do {
            let result = try await AccountStore.shared.api().client.send("DELETE", "onboarding/artists/\(artist.source.rawValue)",
                query: [("ref", artist.ref)], as: Decision.self)
            guard active(id, generation) else { return false }
            accept(result, account: id)
            return true
        } catch { return false }
    }

    /// Persist the explicit action before network access; refresh verifies the server is still pending.
    func skipForAccount() {
        guard let id = accountID, id == AccountStore.shared.user?.id, !saving,
              decision == nil || decision?.status == .pending else { return }
        pendingSkip = true
        UserDefaults.standard.set(true, forKey: key(id, "skip"))
        refresh()
    }

    func submit(_ options: [StarterArtistOption], expected: Int? = nil) async {
        guard let id = accountID, !saving, active(id, epoch) else { return }
        let pending = source
        if !options.isEmpty {
            guard let pending, expected != nil, expected == self.generation, changes[pending] == nil else { return }
        }
        let generation = epoch
        saving = true
        failed = false
        if options.isEmpty {
            pendingSkip = true
            UserDefaults.standard.set(true, forKey: key(id, "skip"))
        }
        defer {
            if generation == epoch {
                saving = false
                if failed { refresh() }
            }
        }
        await request?.value
        guard active(id, generation), options.isEmpty || (pending == source && expected == self.generation) else { return }
        do {
            let result = try await AccountStore.shared.api().client.send("PUT", "onboarding/artists",
                body: Save(artists: options.map(\.artist), connectionGeneration: expected), as: Decision.self)
            if active(id, generation) { accept(result, account: id) }
        } catch {
            if active(id, generation) { failed = !options.isEmpty }
        }
    }
}
