import AVFoundation
import XCTest
@testable import Sonar

/// TRIAL14. Сеть заменена на три синусоиды во временной папке. После включения
/// offline даже обращение за источником считается попыткой независимо от его URL.
private actor TripTransport: DownloadFetcher {
    let files: [String: URL]
    private(set) var requested: [String] = []
    private(set) var copies: [URL] = []
    private(set) var denied = 0

    init(files: [String: URL]) { self.files = files }

    func source(for track: Track) async throws -> DownloadSource {
        requested.append(track.ref)
        guard !OfflineFlag.isOn, let file = files[track.ref], file.isFileURL else {
            denied += 1
            throw URLError(.notConnectedToInternet)
        }
        return .init(url: file, fileExtension: "wav", quality: "PCM")
    }

    func fetch(_ url: URL, to destination: URL, progress: @escaping @Sendable (Double) -> Void) async throws {
        copies.append(url)
        guard !OfflineFlag.isOn, files.values.contains(url), url.isFileURL else {
            denied += 1
            throw URLError(.notConnectedToInternet)
        }
        try FileManager.default.copyItem(at: url, to: destination)
        progress(1)
    }
}

@MainActor
final class TripPlaybackTests: XCTestCase {
    private func fixture(_ url: URL, channel: Int) throws {
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: 48000, channels: 2))
        let pcm = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 48000))
        pcm.frameLength = pcm.frameCapacity
        let data = try XCTUnwrap(pcm.floatChannelData)
        for i in 0..<48000 {
            data[1 - channel][i] = 0
            data[channel][i] = Float(0.12 * sin(Double(i) * 2 * .pi * Double(220 + 220 * channel) / 48000))
        }
        let file = try AVAudioFile(forWriting: url, settings: format.settings)
        for _ in 0..<32 { try file.write(from: pcm) }
    }

    private func until(_ ready: () -> Bool) async throws {
        for _ in 0..<400 {
            if ready() { return }
            try await Task.sleep(for: .milliseconds(10))
        }
        throw URLError(.timedOut)
    }

    func testDiskFullSelectiveCleanupRetryOfflineSetAndAudio() async throws {
        let fm = FileManager.default, root = tempDirectory()
        let originalOffline = OfflineFlag.isOn
        defer { OfflineFlag.set(originalOffline); try? fm.removeItem(at: root) }
        OfflineFlag.set(false)
        let files = root.appendingPathComponent("tracks")
        let cacheDir = root.appendingPathComponent("cache")
        let maps = root.appendingPathComponent("maps")
        try fm.createDirectory(at: cacheDir, withIntermediateDirectories: true)
        try fm.createDirectory(at: maps, withIntermediateDirectories: true)
        let tracks = (0..<3).map { makeTrack("sc:\($0)", "Tone", durationMs: 32000) }
        var sources = [String: URL]()
        for (i, track) in tracks.enumerated() {
            let url = root.appendingPathComponent("tone-\(i).wav")
            try fixture(url, channel: i % 2)
            sources[track.ref] = url
            let analysis = BlendFixtures.track(track.ref, bpm: 120, nBars: 16, tailMs: 0)
            XCTAssertTrue(BlendAnalysisFiles.write(analysis, in: maps))
        }
        let transport = TripTransport(files: sources)
        let keep = Set(tracks.prefix(2).map { TrackCachePlan.key($0.ref) })
        for track in tracks {
            let name = TrackCachePlan.key(track.ref) + ".wav"
            try fm.copyItem(at: XCTUnwrap(sources[track.ref]), to: cacheDir.appendingPathComponent(name))
        }
        let cache = TrackCache(directory: cacheDir, fetcher: transport, protectedKeys: { keep })
        let removable = try XCTUnwrap(cache.localURL(tracks[2].ref))
        let removableBytes = try DownloadBody.size(removable)
        let nextName = DownloadStore.fileName(ref: tracks[1].ref, ext: "wav")
        let io = DownloadStore.CommitIO(move: { source, target in
            if target.lastPathComponent == nextName && FileManager.default.fileExists(atPath: removable.path) {
                throw POSIXError(.ENOSPC)
            }
            try FileManager.default.moveItem(at: source, to: target)
        })
        let store = DownloadStore(fetcher: transport, directory: files, commitIO: io)
        store.scheduling = { (true, nil) }
        for track in tracks { store.download(track) }
        try await until { !store.noSpace.isEmpty }
        XCTAssertEqual(store.downloaded.map(\.ref), ["sc:0"])
        XCTAssertTrue(store.isQueued("sc:2"))
        let original = try XCTUnwrap(store.singleOutputAuthorization(ref: "sc:0"))
        let estimate = await cache.preview()
        let before = await cache.usage()
        XCTAssertEqual(estimate.bytes, removableBytes)
        let freed = await cache.clear(estimate)
        let after = await cache.usage()
        XCTAssertEqual(freed, estimate.bytes)
        XCTAssertEqual(before.bytes - after.bytes, freed)
        XCTAssertNotNil(cache.localURL("sc:0"))
        XCTAssertNotNil(cache.localURL("sc:1"))
        XCTAssertNil(cache.localURL("sc:2"))
        XCTAssertTrue(original.isCurrent())
        store.setPaused(true)
        store.retryAfterCleanup()
        store.resume()
        XCTAssertTrue(store.paused)
        let stalled = await transport.requested
        XCTAssertEqual(stalled, ["sc:0", "sc:1"])
        store.setPaused(false)
        try await until { store.progress.isEmpty }
        XCTAssertTrue(store.noSpace.isEmpty)
        XCTAssertTrue(original.isCurrent())
        let online = await transport.requested
        XCTAssertEqual(online, ["sc:0", "sc:1", "sc:1", "sc:2"])
        OfflineFlag.set(true)
        let blocked = OfflineFlag.blocked
        let disk = DownloadStore(fetcher: transport, directory: files)
        disk.resume()
        let input = tracks.map { SetInput(ref: $0.ref, bpm: 120, key: 0, loudness: -10) }
        let slots = SetSlots.order(input, slots: [0, 1, 2], pins: [0], curve: .flat, rebuild: false)
        XCTAssertEqual(slots, [0, 1, 2])
        let report = try XCTUnwrap(SetOffline.check(slots, tracks: tracks, excluding: [], suggest: false,
                                                   files: [disk.fileSnapshot], maps: maps))
        XCTAssertTrue(report.missing.isEmpty)
        XCTAssertEqual(report.ready, tracks.count)
        XCTAssertEqual(report.analyzed, tracks.count)
        XCTAssertEqual(report.bytes, disk.totalBytes)
        let analysis = BlendAnalysisFiles.read(tracks.map(\.ref), in: maps)
        for (i, j) in zip(slots, slots.dropFirst()) {
            let a = try XCTUnwrap(disk.singleOutputAuthorization(ref: tracks[i].ref))
            let b = try XCTUnwrap(disk.singleOutputAuthorization(ref: tracks[j].ref))
            let plan = BlendFixtures.planOf(.smooth) {
                $0.tempoA = 120; $0.tempoB = 120; $0.bars = 4; $0.outMs = 14000; $0.endAMs = 22000
            }
            let clip = try TransitionRenderFixture(plan, a: XCTUnwrap(analysis[a.ref]), b: XCTUnwrap(analysis[b.ref]))
            let mix = try await clip.render(a, b)
            XCTAssertEqual(mix.count, 35 * TransitionRenderFixture.rate)
            XCTAssertGreaterThan(abs(mix[TransitionRenderFixture.rate + 13][i % 2]), 0.01)
            XCTAssertGreaterThan(abs(mix[30 * TransitionRenderFixture.rate + 13][j % 2]), 0.01)
        }
        XCTAssertTrue(original.isCurrent())
        XCTAssertEqual(OfflineFlag.blocked, blocked)
        let final = await transport.requested, denied = await transport.denied, copies = await transport.copies
        XCTAssertEqual(final, online)
        XCTAssertEqual(copies.count, online.count)
        XCTAssertEqual(denied, 0)
    }
}
