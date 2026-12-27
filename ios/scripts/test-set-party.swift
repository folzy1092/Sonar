// Для test-set-versions.py. Очередь и обработчики берём из приложения.
// Здесь имитируем только недоступные сервисы, ход часов и ручное продвижение.
import XCTest
@testable import Sonar

struct ListeningSession: Equatable {
    @MainActor static var current = ListeningSession(account: 1)
    var account: Int
}

@MainActor final class RemoteControl {
    static let shared = RemoteControl()
    var isActive = false
}

@MainActor final class OfflineMode {
    static let shared = OfflineMode()
    var isOn = false
    func isAvailable(_ ref: String) -> Bool { true }
}

@MainActor final class BlendAnalysisHub {
    enum Status { case waiting, failed }
    static let shared = BlendAnalysisHub()
    var maps: [String: BlendAnalysis] = [:]
    func peek(_ ref: String) -> BlendAnalysis? { maps[ref] }
    func state(_ ref: String) -> Status { .waiting }
    func party(_ refs: [String]) {}
    func endParty(_ refs: Set<String>) {}
}

func t(_ key: String, _ values: [String: String]) -> String { key + (values["name"] ?? "") }

@MainActor final class PlaybackEngine {
    enum Phase { case idle, prerolling, running }
    struct Blend { var phase = Phase.idle }
    struct Playlist { func edited(_ ids: [Int], removed: Bool) {} }

    static let shared = PlaybackEngine()
    var playlistQueue: Playlist?
    var blend = Blend()
    var inRoom = false, playbackBlocked = false, pitchLinked = false
    var roomQueueGeneration = 0, tempoQueueRevision = 0
    var pos = 0, duration = 180.0, position = 0.0, rate: Float = 1
    var contextTitle = ""
    struct QueueMarks { var manual = Set<Int>() }
    var queueMarks = QueueMarks()
    var autoIndices = Set<Int>()
    var waveSlots = Set<Int>()
    var tracks = [Track]()
    var order = [Int]()
    var current: Track? { order.indices.contains(pos) ? tracks[order[pos]] : nil }
    var upcoming: [Track] { order.dropFirst(pos + 1).map { tracks[$0] } }
    var preloadDrops = 0
    func touch() {}
    func dropPreload() { preloadDrops += 1 }
    func saveSnapshot(force: Bool) {}
    var preferences = BlendSettings.defaults
    var rates = [String: Double]()
    var singing = [String: BlendVocalTiming]()
    func settings() -> BlendSettings { preferences }
    func sound(_ ref: String) -> (rate: Double, linked: Bool) { (rates[ref] ?? 1, false) }
    func vocals(_ ref: String, durationMs: Double) -> (revision: Int, timing: BlendVocalTiming)? {
        singing[ref].map { (1, $0) }
    }
    func play(_ list: [Track], at index: Int, context: String) {
        contextTitle = context
        roomQueueGeneration += 1
        tracks = list
        order = Array(tracks.indices)
        pos = index
        blend.phase = .idle
    }
    func add(_ item: Track, next: Bool) {
        let index = tracks.count
        tracks.append(item)
        order = QueueMath.enqueue(order: order, pos: protectingPartyNext ? pos + 1 : pos, newIndex: index, next: next)
    }
    // ENGINE_ACTIONS
}

final class PartyHostTests: XCTestCase {
    @MainActor func testScoreUsesIncomingSpeedLyricsAndHeldTempo() throws {
        let player = PlaybackEngine.shared, hub = BlendAnalysisHub.shared, party = BlendPartyStore.shared
        defer { party.end(); hub.maps = [:]; player.preferences = .defaults; player.rates = [:]; player.singing = [:] }
        let a = BlendFixtures.track("sc:1", bpm: 120), b = BlendFixtures.track("sc:2", bpm: 120)
        hub.maps[a.ref] = a
        player.preferences.timing = .auto
        let settings = player.preferences
        for speed in [1.0, 1.04, 0.85, 1.0] {
            player.rates[b.ref] = speed
            player.singing[a.ref] = speed == 1 ? nil : .init(confidence: 0.95, spans: [
                .init(startMs: a.durationMs - 24_000, endMs: a.durationMs - 600, role: .main)])
            player.singing[b.ref] = speed == 1 ? nil : .init(confidence: 0.95, spans: [
                .init(startMs: 200, endMs: 10_000, role: .main)])
            let opts = PlanOpts(type: settings.type, lengthSec: settings.lengthSec, cutSec: settings.cutSec,
                tempoTolPct: settings.tempoTolPct, keyShift: settings.keyShift, rateA: Double(player.rate),
                rateB: speed, linkedA: player.pitchLinked, linkedB: false, ratings: settings.ratings,
                timing: settings.timing, vocalsA: player.singing[a.ref], vocalsB: player.singing[b.ref], heldTempo: true)
            let expected = BlendPlanner.plan(a, b, opts: opts).first?.score ?? 0
            XCTAssertEqual(party.inspectScore(a.ref, b), expected)
        }
    }

    @MainActor func testManualOverrideProtectedPairRemovalAndReturn() throws {
        let player = PlaybackEngine.shared
        let hub = BlendAnalysisHub.shared
        let party = BlendPartyStore.shared
        defer { party.end(); hub.maps = [:] }
        let tracks = (0..<6).map { makeTrack("sc:\($0)", "T\($0)") }
        party.start(tracks, name: "X")
        party.step()
        let first = try XCTUnwrap(player.current)
        let automatic = try XCTUnwrap(player.upcoming.first)
        let manual = try XCTUnwrap(tracks.first { $0.ref != first.ref && $0.ref != automatic.ref })
        player.add(manual, next: false)
        hub.maps[manual.ref] = BlendFixtures.an(manual.ref, -10)
        party.step()
        XCTAssertEqual(player.upcoming.map(\.ref), [automatic.ref, manual.ref])
        player.blend.phase = .prerolling
        let drops = player.preloadDrops
        player.removeUpcoming(0)
        XCTAssertEqual(player.preloadDrops, drops)
        XCTAssertEqual(player.upcoming.first?.ref, automatic.ref)
        player.blend.phase = .idle
        player.removeUpcoming(0)
        party.step()
        XCTAssertEqual(player.upcoming.map(\.ref), [manual.ref])
        hub.maps[automatic.ref] = BlendFixtures.an(automatic.ref, -8)
        player.pos += 1
        party.step()
        XCTAssertEqual(player.current?.ref, manual.ref)
        XCTAssertEqual(player.upcoming.count, 1)
        for _ in 0..<tracks.count where !player.upcoming.isEmpty {
            player.pos += 1
            party.step()
        }
        let refs = player.order.map { player.tracks[$0].ref }
        XCTAssertFalse(refs.contains(automatic.ref))
        XCTAssertEqual(refs.count, tracks.count - 1)
        XCTAssertEqual(Set(refs), Set(tracks.map(\.ref)).subtracting([automatic.ref]))
    }

    @MainActor func testManualCopyBeforeAutomaticAfterRoomAndExplicitRepeat() throws {
        let player = PlaybackEngine.shared
        let party = BlendPartyStore.shared
        defer { party.end() }
        let tracks = (0..<4).map { makeTrack("sc:\($0)", "T\($0)") }
        party.start(tracks, name: "X")
        party.step()
        let automatic = try XCTUnwrap(player.upcoming.first)
        player.add(automatic, next: true)
        let duplicate = player.order[1]
        party.enteringRoom()
        player.roomQueueGeneration += 2
        party.returnedFromRoom()
        XCTAssertEqual(party.automaticOffset(for: automatic.ref), 1)
        player.moveUpcoming(1, toEnd: false)
        XCTAssertNil(party.automaticOffset(for: automatic.ref))
        XCTAssertEqual(player.order[2], duplicate)
        player.removeUpcoming(0)
        party.step()
        XCTAssertEqual(player.upcoming.map(\.ref), [automatic.ref])
        player.pos += 1
        party.step()
        XCTAssertEqual(player.current?.ref, automatic.ref)
        XCTAssertNotEqual(player.upcoming.first?.ref, automatic.ref)
        ListeningSession.current.account += 1
        party.step()
        XCTAssertFalse(party.isActive)
    }
}

extension BlendPartyStore {
    func inspectScore(_ current: String, _ next: BlendAnalysis) -> Double { score(current, next) }
}
