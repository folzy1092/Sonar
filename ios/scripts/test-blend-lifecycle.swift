import AVFoundation
import Combine
import MediaToolbox
import Synchronization

private let liveContexts = Atomic<Int>(0)
struct AudioTapParams {}
struct BlendDeckDSP {}
final class TapContext {
    init(params: AudioTapParams, leveler: Bool, blend: BlendDeckDSP?) {
        liveContexts.wrappingAdd(1, ordering: .relaxed)
    }
    deinit { liveContexts.wrappingSubtract(1, ordering: .relaxed) }
}
// ATTACH

@MainActor protocol BlendDeckControl: AnyObject {}
@MainActor final class BlendPlayerDeck: BlendDeckControl {
    let player: AVQueuePlayer
    let item: AVPlayerItem
    let hls: Bool
    init(_ player: AVQueuePlayer, _ item: AVPlayerItem, hls: Bool) {
        self.hls = hls
        self.player = player
        self.item = item
    }
    // Здесь оцениваем время жизни системной деки. DSP в этом стенде не запускается.
    func stop(cancelPendingPositioning: Bool) {}
}
enum Phase { case retiring }

@MainActor final class Host {
    var active = 0
    var decks = [AVQueuePlayer(), AVQueuePlayer()]
    var standby: AVQueuePlayer { decks[1 - active] }
    var player: AVQueuePlayer { decks[active] }
    var currentItem: AVPlayerItem? { player.currentItem }
    var timeControls = [Int: AnyCancellable]()
    var timeObservers = [Int: Any]()
    var blendDecks = [ObjectIdentifier: BlendPlayerDeck]()
    var traceDeckA = 0, traceReleased = [false, false], flightOldOp = 0
    var blend = (traceActive: false, generation: 0)
    var flightOldItem: AVPlayerItem?, flightNextItem: AVPlayerItem?, flightOldHLS = false
    var preloaded: BlendPlayerDeck?, preloadStatus: Int?, currentTrace: Int?
    func recordRelease(_ deck: BlendPlayerDeck, slot: Int) {}
 func testBluetoothHandoff() { preconditionFailure("unexpected live handoff") }
    func releaseRender(_ deck: any BlendDeckControl) -> Bool { false }
    func recordFlight(_ id: Int, _ phase: Phase, item: AVPlayerItem, deck: BlendPlayerDeck, hls: Bool, oldOp: Int) {}
    func outputSnapshot(_ label: String) {}
    func blendEvent(_ event: String, _ detail: String) {}
    func now() -> Double { 0 }
    let players = NSHashTable<AVQueuePlayer>.weakObjects()
    let mixes = NSHashTable<AVAudioMix>.weakObjects()
    let observers = NSHashTable<AnyObject>.weakObjects()
    func observePlayer(at index: Int) {
        let deck = decks[index]
        let token = deck.addPeriodicTimeObserver(forInterval: CMTime(value: 1, timescale: 4), queue: .main) { _ in }
        let control = deck.publisher(for: \.timeControlStatus).receive(on: DispatchQueue.main).sink { _ in }
        timeObservers[index] = token
        timeControls[index] = control
        observers.add(token as AnyObject)
        observers.add(control)
        players.add(deck)
    }
    // INSTALL
    // RELEASE

    func install(_ url: URL) async throws {
        let item = AVPlayerItem(url: url)
        let next = installBlendStandby(item, gain: 1)
        let peer = BlendPlayerDeck(next, item, hls: !url.isFileURL)
        blendDecks[ObjectIdentifier(item)] = peer
        for _ in 0..<500 where item.status == .unknown {
            try await Task.sleep(for: .milliseconds(10))
        }
        guard item.status == .readyToPlay else { throw Failure.notReady }
        if url.isFileURL {
            AudioTap.attach(to: item)
            guard let mix = item.audioMix, mix.inputParameters.first?.audioTapProcessor != nil else { throw Failure.noMix }
            mixes.add(mix)
        }
        let old = currentItem.flatMap { blendDecks[ObjectIdentifier($0)] }
        active = 1 - active
        if let old { release(old) }
        precondition(blendDecks.count == 1 && currentItem === item)
    }

    /// TRIAL01. Две установки после HLS, с обеих сторон одной и той же пары слотов.
    /// Проверяем позиционирование AVFoundation на паузе без замены микса и tap.
    func verifySeeks() async throws {
        guard let item = currentItem, let mix = item.audioMix,
              let tap = mix.inputParameters.first?.audioTapProcessor else { throw Failure.noMix }
        let deck = player
        for time in [9.504, 34.24, 34.24] {
            let target = CMTime(seconds: time, preferredTimescale: 48_000)
            let complete = await deck.seek(to: target, toleranceBefore: .zero, toleranceAfter: .zero)
            let actual = item.currentTime().seconds
            guard complete, actual.isFinite, abs(actual - time) <= 0.001, deck === player,
                  currentItem === item, let live = item.audioMix?.inputParameters.first?.audioTapProcessor,
                  live === tap else { throw Failure.positionOrTap }
            print("TRIAL01 slot=\(active) wanted=\(time) actual=\(actual) sameItemAndTap=true")
        }
    }

    enum Failure: Error { case notReady, noMix, retainedResources, positionOrTap }
    func snapshot(_ index: Int) -> [Int] {
        let counts = [observers.allObjects.count, players.allObjects.count,
                      mixes.allObjects.count, liveContexts.load(ordering: .relaxed)]
        print("cycles=\(index) observers/players/mixes/taps=\(counts)")
        return counts
    }
    func close() {
        if let item = currentItem, let final = blendDecks[ObjectIdentifier(item)] {
            active = 1 - active
            release(final)
        }
        for (slot, observer) in timeObservers { decks[slot].removeTimeObserver(observer) }
        timeObservers.removeAll()
        timeControls.removeAll()
        decks.removeAll()
    }
}

@main enum Probe {
    @MainActor static func main() async throws {
        let host = Host()
        let hls = URL(string: CommandLine.arguments[1])!
        let local = URL(fileURLWithPath: CommandLine.arguments[2])
        for cycle in 1...100 {
            for url in [hls, local, local] { try await host.install(url) }
            if cycle <= 2 { try await host.verifySeeks() }
            if cycle % 10 == 0 {
                try await Task.sleep(for: .milliseconds(100))
                _ = host.snapshot(cycle)
            }
        }
        host.close()
        for _ in 0..<40 {
            try await Task.sleep(for: .milliseconds(50))
            if host.players.allObjects.isEmpty && host.mixes.allObjects.isEmpty &&
                host.observers.allObjects.isEmpty && liveContexts.load(ordering: .relaxed) == 0 { break }
        }
        print("after close")
        guard host.snapshot(100) == [0,0,0,0] else { throw Host.Failure.retainedResources }
    }
}
