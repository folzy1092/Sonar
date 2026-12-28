import AVFoundation
import XCTest
@testable import Sonar

/// Сохранённая пара после повторного открытия архива. Дек A звучит только слева, B только справа.
@MainActor
final class SetTransitionRenderTests: XCTestCase {
    private func fixture(_ dir: URL, track: Track, channel: Int, seconds: Int = 40) throws -> DownloadStore.Entry {
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 2))
        let pcm = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 48_000))
        pcm.frameLength = pcm.frameCapacity
        let channels = try XCTUnwrap(pcm.floatChannelData)
        for i in 0..<Int(pcm.frameLength) {
            channels[1 - channel][i] = 0
            channels[channel][i] = 0.2 * Float(sin(2 * .pi * Double(220 + channel * 220) * Double(i) / 48_000))
        }
        let name = DownloadStore.fileName(ref: track.ref, ext: "wav")
        let url = dir.appendingPathComponent(name)
        do {
            let file = try AVAudioFile(forWriting: url, settings: format.settings)
            for _ in 0..<seconds { try file.write(from: pcm) }
        }
        let bytes = try XCTUnwrap(url.resourceValues(forKeys: [.fileSizeKey]).fileSize)
        return .init(track: track, file: name, quality: "PCM", bytes: Int64(bytes))
    }

    func testSavedPairRendersBothAuthorizedFilesAfterReopening() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let tracks = [makeTrack("sc:1", "A"), makeTrack("sc:2", "B")]
        let entries = try tracks.enumerated().map { try fixture(dir, track: $0.element, channel: $0.offset) }
        try JSONEncoder().encode(entries).write(to: dir.appendingPathComponent("downloads.json"))
        let slots = [0, 0, 1].enumerated().map { index, source in
            SetTransition.Slot(tracks[source], index: index, sourceRef: tracks[source].ref, itemID: "id-\(index)")
        }
        var run = SetTransitionRun(source: nil, slots: slots)
        let plan = BlendFixtures.planOf(.bass) { $0.outMs = 14_000; $0.endAMs = 29_000 }
        let curves = BlendMix.curvesFor(plan, nyquist: 24_000)
        run.accepted(from: 1, to: 2, a: BlendFixtures.track(tracks[0].ref), b: BlendFixtures.track(tracks[1].ref),
                     plan: plan, curves: curves)
        let saved = try XCTUnwrap(run.pairs.first)
        _ = try SetTransitionArchive(directory: dir).change(saved, save: true)
        let pair = try XCTUnwrap(SetTransitionArchive(directory: dir).read().first)
        XCTAssertEqual(pair.a.itemID, "id-1")
        XCTAssertEqual(pair.curves, curves)
        let clip = try TransitionClip(pair.plan, curves: pair.curves, bpmA: pair.first.bpm, bpmB: pair.second.bpm,
                                      barA: pair.first.barMs, barB: pair.second.barMs)
        let store = DownloadStore(fetcher: CoreDownloadFetcher(), directory: dir)
        let a = try XCTUnwrap(store.singleOutputAuthorization(ref: pair.a.ref))
        let b = try XCTUnwrap(store.singleOutputAuthorization(ref: pair.b.ref))
        let data = try await clip.render(a, b)
        let rate = TransitionClip.rate
        XCTAssertEqual(data.count, 42 * rate)
        let before = data[(10 * rate)..<(11 * rate)]
        let after = data[(40 * rate)..<(41 * rate)]
        XCTAssertGreaterThan(before.map { abs($0.x) }.max() ?? 0, 0.16)
        XCTAssertLessThan(before.map { abs($0.y) }.max() ?? 1, 0.001)
        XCTAssertGreaterThan(after.map { abs($0.y) }.max() ?? 0, 0.16)
        XCTAssertLessThan(after.map { abs($0.x) }.max() ?? 1, 0.001)
    }

    func testIncomingSignalKeepsSyncAndReturnsOnTheSelectedTransport() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let tracks = [makeTrack("sc:17", "A"), makeTrack("sc:19", "B")]
        let entries = try tracks.enumerated().map { try fixture(dir, track: $0.element, channel: $0.offset) }
        try JSONEncoder().encode(entries).write(to: dir.appendingPathComponent("downloads.json"))
        let store = DownloadStore(fetcher: CoreDownloadFetcher(), directory: dir)
        let a = try XCTUnwrap(store.singleOutputAuthorization(ref: tracks[0].ref))
        let b = try XCTUnwrap(store.singleOutputAuthorization(ref: tracks[1].ref))
        let plan = BlendFixtures.planOf(.bass) {
            $0.outMs = 14_000; $0.endAMs = 30_000; $0.tempoA = 120; $0.tempoB = 126
        }
        let rate = TransitionClip.rate
        for direct in [false, true] {
            let clip = try TransitionClip(plan, a: BlendFixtures.track(tracks[0].ref, bpm: 120),
                                          b: BlendFixtures.track(tracks[1].ref, bpm: 126), directReturn: direct)
            let pcm = try await clip.render(a, b)
            XCTAssertEqual(pcm.count, 43 * rate)
            // Канал B — 440 Гц без коррекции тона. В середине и конце наложения
            // частота измеряет фактическую скорость, а не только метаданные.
            func hz(_ second: Int) -> Double {
                let start = second * rate
                var count = 0
                for i in start..<(start + rate) where pcm[i].y <= 0 && pcm[i + 1].y > 0 { count += 1 }
                return Double(count)
            }
            let sync = 440.0 * 120 / 126
            XCTAssertEqual(hz(24), sync, accuracy: 2)
            XCTAssertEqual(hz(26), sync, accuracy: 2)
            XCTAssertEqual(hz(29), direct ? 440 : sync, accuracy: 2)
            XCTAssertEqual(hz(31), 440, accuracy: 2)
        }
    }

    /// IOS-02/06. Два полных перехода, повтор одного и смена выхода в паузе.
    /// До завершения замены не отдаём очередь MainActor задачам старых перемоток.
    func testRenderLateSeekAndReleaseOnABARepeatAndRouteRestart() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let tracks = [makeTrack("sc:4", "A"), makeTrack("sc:7", "B")]
        let entries = try tracks.enumerated().map { try fixture(dir, track: $0.element, channel: $0.offset, seconds: 2) }
        try JSONEncoder().encode(entries).write(to: dir.appendingPathComponent("downloads.json"))
        let store = DownloadStore(fetcher: CoreDownloadFetcher(), directory: dir)
        let output = RenderOutput()
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 2))
        try output.engine.enableManualRenderingMode(.offline, format: format, maximumFrameCount: 480)
        try output.start()
        defer { output.stop() }
        func pull() throws -> SIMD2<Float> {
            let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 480))
            XCTAssertEqual(try output.engine.renderOffline(480, to: buffer), .success)
            let plane = try XCTUnwrap(buffer.floatChannelData)
            var peaks = SIMD2<Float>.zero
            for i in 0..<480 {
                for k in 0..<2 { peaks[k] = max(peaks[k], abs(plane[k][i])) }
            }
            return peaks
        }
        var decks = [RenderDeck]()
        for slot in [0, 1, 0, 0] {
            let file = try XCTUnwrap(store.singleOutputAuthorization(ref: tracks[slot].ref))
            let stream = try await RenderStream.prepare(file, seconds: 0)
            decks.append(RenderDeck(output: output, slot: slot, file: file, stream: stream, quality: "PCM", leveler: false))
        }
        var completions = [Int]()
        for (i, deck) in decks.prefix(3).enumerated() {
            output.install(deck)
            deck.play()
            let peaks = try pull()
            XCTAssertGreaterThan(peaks[deck.slot], 0)
            XCTAssertEqual(peaks[1 - deck.slot], 0)
            deck.position(0.75) { latency in
                XCTAssertNil(latency)
                completions.append(i)
            }
            output.release(deck)
        }
        let now = decks[3]
        output.install(now)
        now.play()
        _ = try pull()
        now.pause()
        output.pause()
        let pausedAt = now.currentTime
        for deck in decks.prefix(3) {
            output.release(deck)
            deck.play()
            deck.position(1) { XCTAssertNil($0) }
        }
        for _ in 0..<200 where completions.count < 3 { await Task.yield() }
        XCTAssertEqual(completions.sorted(), [0, 1, 2])
        XCTAssertTrue(output.slots[0] === now)
        XCTAssertNil(output.slots[1])
        try output.start()
        XCTAssertTrue(now.isPaused)
        XCTAssertEqual(try pull(), .zero)
        XCTAssertEqual(now.currentTime, pausedAt)
        now.play()
        XCTAssertGreaterThan(try pull().x, 0)
        XCTAssertEqual(now.currentTime, pausedAt + 0.01, accuracy: 1 / 48_000)
    }
}

extension SetTransitionRenderTests {
    func testSavedFractionalPreviewRendersADifferentMixOnTheSameClock() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let tracks = [makeTrack("sc:11", "A"), makeTrack("sc:22", "B")]
        let entries = try tracks.enumerated().map { try fixture(dir, track: $0.element, channel: $0.offset) }
        try JSONEncoder().encode(entries).write(to: dir.appendingPathComponent("downloads.json"))
        let local = DownloadStore(fetcher: CoreDownloadFetcher(), directory: dir)
        let a = try XCTUnwrap(local.singleOutputAuthorization(ref: tracks[0].ref))
        let b = try XCTUnwrap(local.singleOutputAuthorization(ref: tracks[1].ref))
        let plan = BlendFixtures.planOf(.bass) { $0.outMs = 14_000; $0.endAMs = 29_000; $0.bassSwapBar = 4 }
        let tool = BlendPreview(plan: plan, bpmA: 128, bpmB: 128, durationA: 40000, durationB: 40000,
                                stableA: true, stableB: true)
        let address = BlendPreviewStore.Address(owner: "guest", context: "L",
            a: .init(ref: a.ref, index: 1, playlist: "L", occurrence: "i1"),
            b: .init(ref: b.ref, index: 2, playlist: "L", occurrence: "i2"))
        let first = try await BlendRecipe.fileDigest(a.url, bytes: a.bytes)
        let second = try await BlendRecipe.fileDigest(b.url, bytes: b.bytes)
        let key = BlendRecipe.edition(tool, first: first, second: second)
        let marks = BlendPreview.Marks(start: 0, end: 24.125, swap: 7.015625)
        _ = try BlendPreviewStore(address, directory: dir).change(tool, edition: key, expected: nil, save: marks)
        let archive = try BlendPreviewStore(address, directory: dir)
        let saved = try archive.change(tool, edition: key, expected: archive.snapshot(), save: nil)
        let original = try XCTUnwrap(tool.clip(nil))
        let variant = try XCTUnwrap(tool.clip(saved))
        XCTAssertEqual(original.cue, variant.cue)
        XCTAssertEqual(variant.cue, 12 * TransitionClip.rate)
        let left = try await original.render(a, b)
        let right = try await variant.render(a, b)
        XCTAssertGreaterThan(left.count, right.count)
        let rate = TransitionClip.rate
        XCTAssertTrue(left[rate..<(10 * rate)].elementsEqual(right[rate..<(10 * rate)]))
        XCTAssertFalse(left[(19 * rate)..<(20 * rate)].elementsEqual(right[(19 * rate)..<(20 * rate)]))
        XCTAssertTrue(try ClipComparison(left, right).hasAlternative)
    }
}

#if DEBUG
import SwiftUI

extension SetTransitionRenderTests {
    private func window<Screen: View>(_ view: Screen, engine: PlaybackEngine) throws -> UIWindow {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        let router = Router()
        router.playerOpen = true
        let host = UIHostingController(rootView: view
            .environment(router)
            .environment(engine)
            .environment(ChromeState())
            .environment(PlaylistMenuPresenter())
            .environment(SettingsStore.shared)
            .environment(LibraryStore.shared)
            .environment(OfflineMode.shared)
            .environment(\.scenePhase, .active)
            .environment(\.colorScheme, .dark))
        window.rootViewController = host
        window.makeKeyAndVisible()
        window.layoutIfNeeded()
        return window
    }

    private func capture(_ window: UIWindow, _ name: String) async throws {
        try await Task.sleep(for: .milliseconds(430))
        window.layoutIfNeeded()
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let image = UIGraphicsImageRenderer(bounds: window.bounds, format: format).image { _ in
            window.drawHierarchy(in: window.bounds, afterScreenUpdates: true)
        }
        let attachment = XCTAttachment(image: image)
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    private func until(_ predicate: () -> Bool) async throws {
        for _ in 0..<250 {
            if predicate() { return }
            try await Task.sleep(for: .milliseconds(20))
        }
        XCTAssertTrue(predicate())
    }

    func testMapPresentsOnceOnEndOfLastOccurrence() async throws {
        let dir = tempDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let a = makeTrack("local:1", "Море", title: "Плавание")
        let b = makeTrack("local:2", "Сад", title: "Ночная электричка")
        let list = [a, a, b]
        let slots = list.enumerated().map { index, track in
            SetTransition.Slot(track, index: index, sourceRef: track.ref, itemID: "item-\(index)")
        }
        var run = SetTransitionRun(source: nil, slots: slots)
        let plan = BlendFixtures.planOf(.bass) { $0.outMs = 14_000; $0.endAMs = 29_000 }
        run.accepted(from: 1, to: 2, a: BlendFixtures.track(a.ref), b: BlendFixtures.track(b.ref),
                     plan: plan, curves: BlendMix.curvesFor(plan, nyquist: 24_000))
        let entry = try fixture(dir, track: b, channel: 1)
        let item = AVPlayerItem(url: dir.appendingPathComponent(entry.file))
        let events = NotificationCenter()
        let engine = PlaybackEngine(previewingSet: list, run: run, last: item, events: events)
        XCTAssertEqual(engine.playedTransitions.first?.a.itemID, "item-1")
        XCTAssertNil(engine.finishedSet)
        let source = FakeLyricsProvider()
        let lyrics = LyricsStore(provider: source, cache: LyricsCache(directory: dir.appendingPathComponent("lyrics")),
                                 pinned: LyricsCache(directory: dir.appendingPathComponent("pinned")),
                                 offsetsFile: dir.appendingPathComponent("offsets.json"))
        let window = try window(FullPlayerView(lyricsStore: lyrics), engine: engine)
        defer { window.isHidden = true }
        try await capture(window, "G08-before")
        let host = try XCTUnwrap(window.rootViewController)
        XCTAssertNil(host.presentedViewController)
        events.post(name: AVPlayerItem.didPlayToEndTimeNotification, object: AVPlayerItem(asset: item.asset))
        XCTAssertFalse(engine.queueEnded)
        events.post(name: AVPlayerItem.didPlayToEndTimeNotification, object: item)
        XCTAssertTrue(engine.queueEnded)
        try await until { host.presentedViewController != nil && engine.finishedSet == nil }
        try await capture(window, "G08-automatically-presented")
        XCTAssertEqual(engine.playedTransitions.count, 1)
        host.dismiss(animated: false)
        try await until { host.presentedViewController == nil }
        events.post(name: AVPlayerItem.didPlayToEndTimeNotification, object: item)
        try await Task.sleep(for: .milliseconds(200))
        XCTAssertNil(engine.finishedSet)
        XCTAssertNil(host.presentedViewController)
        XCTAssertEqual(engine.playedTransitions.count, 1)
    }

    func testPinnedOfflineSubstitutionVersionAndLocalStereoPlayback() async throws {
        let dir = tempDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        func track(_ index: Int, _ title: String) -> Track {
            makeTrack("sc:\(100 + index)", "Море", title: title, durationMs: 40_000)
        }
        let a = track(1, "Набережная"), c = track(2, "Вечер"), missing = track(3, "Отлив"), b = track(4, "Маяк")
        let list = [a, c, a, missing, c, a, c]
        let source = SetVersion.Source(key: "fixture", tracks: list, itemIds: list.indices.map { "slot-\($0)" })
        let entries = try [a, c, b].map { try fixture(dir, track: $0, channel: $0 == b ? 1 : 0) }
        try JSONEncoder().encode(entries).write(to: dir.appendingPathComponent("downloads.json"))
        let downloads = DownloadStore(fetcher: CoreDownloadFetcher(), directory: dir)
        let maps = Dictionary(uniqueKeysWithValues: [a, b, c, missing].map {
            ($0.ref, BlendFixtures.track($0.ref, bpm: 120, nBars: 20, tailMs: 0))
        })
        for map in maps.values { XCTAssertTrue(BlendAnalysisFiles.write(map, in: dir)) }
        var requests = [String]()
        let store = BlendSetStore(ownerRoot: dir, maps: dir, files: { [downloads.fileSnapshot] },
                                  request: { ref, done in requests.append(ref); done(maps[ref]) },
                                  cancel: { _ in })
        let token = try XCTUnwrap(store.start(list, name: "Вечерний маршрут", owner: .current,
                                              service: nil, source: source))
        defer { store.close(token) }
        XCTAssertEqual(requests.count, 3)
        let initial = try XCTUnwrap(store.result).rows.compactMap(\.slot)
        for slot in [0, 2] { store.toggle(slot, in: token) }
        let energy = SetEnergy(25, 95, 30)
        store.select(token, energy: energy)
        let positions = try XCTUnwrap(store.result).rows.compactMap(\.slot)
        for slot in [0, 2] { XCTAssertEqual(initial.firstIndex(of: slot), positions.firstIndex(of: slot)) }
        store.checkOffline(token)
        try await until { !store.checking }
        XCTAssertEqual(store.report?.ready, 6)
        XCTAssertEqual(store.report?.missing, [3])
        XCTAssertEqual(store.report?.choice?.track, b)
        XCTAssertEqual(store.report?.bytes, entries[0].bytes + entries[1].bytes)
        let builder = SetBuilderSheet(session: token, currentSource: { source }, currentTracks: { list }, store: store)
        let screen = try window(builder, engine: .shared)
        defer { screen.isHidden = true }
        try await capture(screen, "G03-G05-before-substitution")
        store.changeOffline(token, undo: false, current: { list })
        try await until { !store.replacing && !store.checking }
        XCTAssertEqual(store.report?.ready, 7)
        XCTAssertEqual(store.report?.analyzed, 7)
        XCTAssertEqual(store.report?.bytes, entries.reduce(0) { $0 + $1.bytes })
        try await capture(screen, "G05-ready")
        let version = try await store.saveVersion(token, restoring: nil, current: { source })
        XCTAssertEqual(version.order, positions)
        XCTAssertEqual(version.transitions.count, 6)
        XCTAssertEqual(version.replacement?.slot, 3)
        let archive = try XCTUnwrap(token.archive)
        XCTAssertEqual(try archive.read(version.id), version)
        store.changeOffline(token, undo: true, current: { list })
        try await until { !store.replacing && !store.checking }
        XCTAssertEqual(store.report?.ready, 6)
        store.select(token, curve: .flat)
        let copy = try await store.saveVersion(token, restoring: version, current: { source })
        try await until { !store.checking }
        XCTAssertTrue(copy.beforeRestore)
        XCTAssertNil(copy.replacement)
        XCTAssertEqual(store.draft.energy, energy)
        XCTAssertEqual(store.draft.pins, [0, 2])
        XCTAssertEqual(store.draft.restoredTransitions, version.transitions)
        XCTAssertEqual(store.report?.ready, 7)
        let panel = SetVersionsPanel(session: token, currentSource: { source }, dragging: false,
                                     expanded: true, showPoints: true, store: store)
        let versions = try window(ScrollView { panel.padding() }.background(Theme.background), engine: .shared)
        defer { versions.isHidden = true }
        try await capture(versions, "G07-archive-and-points")
        let rows = store.rows(try XCTUnwrap(store.result))
        let ix = try XCTUnwrap(rows.firstIndex { $0.track == b })
        let left = max(0, ix - 1)
        let first = rows[left].track, second = rows[left + 1].track
        let plan = BlendFixtures.planOf(.bass) { $0.outMs = 14_000; $0.endAMs = 30_000; $0.tempoA = 120; $0.tempoB = 120 }
        let clip = try TransitionClip(plan, a: XCTUnwrap(maps[first.ref]), b: XCTUnwrap(maps[second.ref]))
        let data = try await clip.render(XCTUnwrap(downloads.singleOutputAuthorization(ref: first.ref)),
                                         XCTUnwrap(downloads.singleOutputAuthorization(ref: second.ref)))
        let rate = TransitionClip.rate
        let before = data[(10 * rate)..<(11 * rate)], after = data[(40 * rate)..<(41 * rate)]
        let channel = first == b ? 1 : 0
        XCTAssertGreaterThan(before.map { abs($0[channel]) }.max() ?? 0, 0.16)
        XCTAssertLessThan(before.map { abs($0[1 - channel]) }.max() ?? 1, 0.001)
        XCTAssertGreaterThan(after.map { abs($0[1 - channel]) }.max() ?? 0, 0.16)
        XCTAssertLessThan(after.map { abs($0[channel]) }.max() ?? 1, 0.001)
        try FileManager.default.removeItem(at: dir.appendingPathComponent(entries[2].file))
        store.checkOffline(token)
        try await until { !store.checking }
        XCTAssertEqual(store.report?.ready, 6)
        XCTAssertEqual(store.report?.missing, [3])
        XCTAssertNotNil(store.issue(token, current: list, shuffle: false))
        do {
            _ = try await store.saveVersion(token, restoring: version, current: { source })
            XCTFail("После удаления файла версия не должна приниматься")
        } catch BlendSetStore.VersionFailure.changed {}
        XCTAssertEqual(try archive.history().count, 2)
    }
}
#endif

extension SetTransitionRenderTests {
    /// Два синтетических канала на одном выходе. Смена плана приходится
    /// на середину слышимого A → B, второй слот уже не должен сдвигаться.
    func testAutomaticManualAutomaticOnOneMixerDuringRebuild() throws {
        let refs = (0..<6).map { "sc:\(350 + $0)" }
        let party = PartyOrder(refs: refs, rnd: { 0 })
        XCTAssertEqual(party.first, refs[0])
        func suggest() -> String? {
            party.suggest(elapsedMs: 5_000,
                          look: { PartyLook(analysis: BlendFixtures.an($0, -11), failed: false) },
                          planScore: { _ in 0.75 })
        }
        party.commit(refs[0], energy: 0.5, elapsedMs: 0)
        let first = try XCTUnwrap(suggest())
        XCTAssertEqual(first, refs[1])
        let output = RenderOutput()
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 2))
        try output.engine.enableManualRenderingMode(.offline, format: format, maximumFrameCount: 4096)
        try output.start()
        defer { output.stop() }
        func input(_ id: Int) -> RenderBus.Input {
            let stream = RenderStream(origin: 0, end: 48_000)
            XCTAssertTrue(stream.append(48_000) { i in
                let phase = Double(i) * Double(4 + id) * 2 * Double.pi / 480
                return SIMD2(Float(0.12 * sin(phase)), Float(0.12 * cos(phase)))
            })
            let voice = RenderVoice(leveler: false, params: AudioTapParams())
            voice.playing.store(true, ordering: .releasing)
            return .init(voice, stream)
        }
        let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 4096))
        var total = 0
        func render(_ frames: Int, expected: Int? = nil) throws {
            XCTAssertEqual(try output.engine.renderOffline(AVAudioFrameCount(frames), to: buffer), .success)
            total += frames
            XCTAssertEqual(output.engine.manualRenderingSampleTime, Int64(total))
            let planes = try XCTUnwrap(buffer.floatChannelData)
            for channel in 0..<2 {
                let data = UnsafeBufferPointer(start: planes[channel], count: frames)
                XCTAssertTrue(data.allSatisfy { $0.isFinite && abs($0) < 1 })
                XCTAssertGreaterThan(data.reduce(0) { $0 + $1 * $1 } / Float(frames), 0.0001)
                if let expected {
                    let cycles = (1..<frames).filter { data[$0 - 1] <= 0 && data[$0] > 0 }.count
                    XCTAssertEqual(Double(cycles), Double(frames * (4 + expected)) / 480, accuracy: 1.1)
                }
            }
        }
        var current = input(0)
        output.bus.install(current, at: 0)
        try render(3840, expected: 0)
        var pending = [0, 1, 2, 3]
        for (turn, id) in [1, 3, 4].enumerated() {
            if turn == 2 {
                XCTAssertEqual(suggest(), refs[4])
                pending.append(4)
            }
            XCTAssertEqual(pending[turn + 1], id)
            let next = input(id)
            let slot = (turn + 1) % 2
            output.bus.install(next, at: slot)
            current.voice.fadeOut(frames: 4096)
            next.voice.fadeIn(frames: 4096)
            try render(2048)
            if turn == 0 {
                XCTAssertNil(QueueBatchEdit(queue: 9, order: pending, pos: 0, hold: true, selected: [1], action: .remove))
                let manual = try XCTUnwrap(QueueBatchEdit(queue: 9, order: pending, pos: 0, hold: true, selected: [3], action: .first))
                XCTAssertEqual(manual.updated, [0, 1, 3, 2])
                let inputs = refs.map { SetInput(ref: $0, bpm: 120, key: 4, loudness: -11) }
                let rebuilt = SetSlots.order(inputs, slots: manual.updated + [4, 5], pins: [0, 1, 3], curve: .fall, rebuild: true)
                XCTAssertEqual(Array(rebuilt.prefix(3)), [0, 1, 3])
                let removal = try XCTUnwrap(QueueBatchEdit(queue: 9, order: manual.updated, pos: 0, hold: true, selected: [2], action: .remove))
                for index in removal.deleted { party.exclude(refs[index]) }
                pending = removal.updated
            }
            try render(2048)
            output.bus.install(nil, at: 1 - slot)
            let prior = current.stream.position.load(ordering: .acquiring)
            try render(3840, expected: id)
            XCTAssertEqual(current.stream.position.load(ordering: .acquiring), prior)
            XCTAssertEqual(next.stream.underruns.load(ordering: .acquiring), 0)
            party.commit(refs[id], energy: 0.5, elapsedMs: Double(total) / 48)
            _ = party.refill { _ in false }
            XCTAssertFalse(party.pool.contains(refs[2]))
            current = next
        }
        XCTAssertEqual(pending, [0, 1, 3, 4])
        XCTAssertEqual(suggest(), refs[5])
    }
}
