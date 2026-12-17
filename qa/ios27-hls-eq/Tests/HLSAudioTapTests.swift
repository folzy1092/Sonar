import AVFoundation
import XCTest

final class HLSAudioTapTests: XCTestCase {
    @MainActor
    func testNativeHLSEffectAcrossSegments() async throws {
        #if compiler(>=6.4)
        guard #available(iOS 27, *) else { throw XCTSkip("Native HLS tap requires iOS 27") }
        let (player, item, probe) = try await startHLS()
        defer { report(probe, label: "HLS default"); player.pause(); player.replaceCurrentItem(with: nil) }

        try await waitFor(player: player, item: item, timeout: 18) { player.currentTime().seconds > 0.25 }
        let maxStall = try await playbackStall(player: player, item: item)
        print("HLS maximum media time stall: \(maxStall) s")
        XCTAssertLessThan(maxStall, 0.35, "Playback timeline must not noticeably stall after starting")
        // Не сравниваем громкость динамика или микрофона: пары PCM взяты до и после
        // in-place обработки в том же callback AVFoundation, который отдаёт звук плееру.
        let stats = probe.snapshot()
        let rate = stats.sampleRate
        print("HLS output format: \(stats.format), prepares=\(stats.prepares), frames=\(stats.frames)")
        XCTAssertGreaterThan(stats.prepares, 0)
        XCTAssertGreaterThan(stats.frames, Int(rate * 7.50), "At least 7.5 s of decoded PCM")
        for (index, band) in stats.buckets.prefix(4).enumerated() {
            print("Segment \(index): 250 Hz \(band.gain250) dB, 4000 Hz \(band.gain4k) dB (\(band.count) frames)")
            XCTAssertGreaterThan(band.count, Int(rate * 0.8), "Segment \(index)")
            XCTAssertGreaterThan(band.amplitude250, 0.03, "Synthetic 250 Hz present")
            XCTAssertGreaterThan(band.amplitude4k, 0.03, "Synthetic 4 kHz present")
            XCTAssertEqual(band.gain250, 9, accuracy: 1.5)
            XCTAssertEqual(band.gain4k, -9, accuracy: 1.5)
        }

        for (index, boundary) in stats.buckets.dropFirst(4).enumerated() {
            print("Boundary \(index): in/out RMS \(boundary.rmsIn)/\(boundary.rmsOut), frames \(boundary.count)")
            XCTAssertGreaterThan(boundary.count, Int(rate * 0.145), "Continuous PCM at segment boundary \(index)")
            XCTAssertGreaterThan(boundary.rmsIn, 0.035)
            XCTAssertGreaterThan(boundary.rmsOut, 0.035)
            XCTAssertEqual(boundary.gain250, 9, accuracy: 2)
            XCTAssertEqual(boundary.gain4k, -9, accuracy: 2)
        }
        for (index, window) in stats.shortWindows.enumerated() {
            XCTAssertGreaterThan(window.count, Int(rate * 0.0083), "Missing PCM inside 10 ms window \(index)")
            XCTAssertGreaterThan(window.rmsIn, 0.03, "Decoded input is silent at 10 ms window \(index)")
            XCTAssertGreaterThan(window.rmsOut, 0.03, "Processed output is silent at 10 ms window \(index)")
        }
        XCTAssertTrue(player.currentItem === item, "No source switch")
        #else
        throw XCTSkip("Build without SDK 27: the native HLS symbol is not referenced.")
        #endif
    }

    @MainActor
    func testPauseAndSeekOnSameHLSItem() async throws {
        #if compiler(>=6.4)
        guard #available(iOS 27, *) else { throw XCTSkip("Native HLS tap requires iOS 27") }
        let (player, item, probe) = try await startHLS()
        defer { report(probe, label: "HLS pause/seek"); player.pause(); player.replaceCurrentItem(with: nil) }
        try await waitFor(player: player, item: item, timeout: 10) { player.currentTime().seconds > 0.7 }
        player.pause()
        let pausedAt = player.currentTime().seconds
        try await Task.sleep(for: .milliseconds(350))
        XCTAssertEqual(player.currentTime().seconds, pausedAt, accuracy: 0.15)
        let beforeSeek = probe.snapshot().frames
        XCTAssertGreaterThan(beforeSeek, 12_000)
        let didSeek = await player.seek(to: CMTime(seconds: 4.6, preferredTimescale: 600),
                                        toleranceBefore: .zero, toleranceAfter: .zero)
        XCTAssertTrue(didSeek)
        XCTAssertEqual(player.currentTime().seconds, 4.6, accuracy: 0.25)
        player.play()
        try await waitFor(player: player, item: item, timeout: 10) { player.currentTime().seconds > 5.25 }
        XCTAssertGreaterThan(probe.snapshot().frames, beforeSeek + 20_000, "PCM resumes after seek")
        XCTAssertTrue(player.currentItem === item, "Seek does not substitute the source")
        #else
        throw XCTSkip("Build without SDK 27: the native HLS symbol is not referenced.")
        #endif
    }

    @MainActor
    func testBaselineNativePlaybackWithoutTap() async throws {
        for name in ["tones.m3u8", "tones.m4a"] {
            let item = try fixtureItem(name)
            let player = AVPlayer(playerItem: item)
            defer { player.pause(); player.replaceCurrentItem(with: nil) }
            player.play()
            try await waitFor(player: player, item: item, timeout: 10) { player.currentTime().seconds > 0.7 }
            XCTAssertNil(item.audioMix)
        }
    }

    @MainActor
    func testPreferredFormatHLSReceivesPCM() async throws {
        #if compiler(>=6.4)
        guard #available(iOS 27, *) else { throw XCTSkip("Native HLS tap requires iOS 27") }
        let (player, item, probe) = try await startHLS(preferred: true)
        defer { report(probe, label: "HLS preferred"); player.pause(); player.replaceCurrentItem(with: nil) }
        try await waitFor(player: player, item: item, timeout: 18) { player.currentTime().seconds > 1.2 }
        XCTAssertGreaterThan(probe.snapshot().frames, 24_000)
        #else
        throw XCTSkip("Build without SDK 27")
        #endif
    }

    @MainActor
    func testFileTrackTapControl() async throws {
        #if compiler(>=6.4)
        guard #available(iOS 27, *) else { throw XCTSkip("Control is built only with the SDK 27 probe") }
        let (data, _) = try await URLSession.shared.data(from: fixtureURL("tones.m4a"))
        let local = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString + ".m4a")
        try data.write(to: local)
        defer { try? FileManager.default.removeItem(at: local) }
        let asset = AVURLAsset(url: local)
        let track = try await asset.loadTracks(withMediaType: .audio).first
        let item = AVPlayerItem(asset: asset)
        let probe = ProbeTap()
        try probe.install(on: item, track: try XCTUnwrap(track))
        let player = AVPlayer(playerItem: item)
        defer { report(probe, label: "File control"); player.pause(); player.replaceCurrentItem(with: nil) }
        player.play()
        try await waitFor(player: player, item: item, timeout: 10) { player.currentTime().seconds > 1.2 }
        let stats = probe.snapshot()
        XCTAssertGreaterThan(stats.frames, 24_000)
        XCTAssertEqual(stats.buckets[0].gain250, 9, accuracy: 1.5)
        XCTAssertEqual(stats.buckets[0].gain4k, -9, accuracy: 1.5)
        #else
        throw XCTSkip("Build without SDK 27")
        #endif
    }

    #if compiler(>=6.4)
    @MainActor @available(iOS 27, *)
    private func startHLS(preferred: Bool = false) async throws -> (AVPlayer, AVPlayerItem, ProbeTap) {
        let item = try fixtureItem("tones.m3u8")
        let player = AVPlayer(playerItem: item)
        try await waitFor(player: player, item: item, timeout: 18) { item.status == .readyToPlay }
        let probe = ProbeTap()
        try probe.install(on: item, preferred: preferred)
        player.play()
        return (player, item, probe)
    }

    @available(iOS 27, *)
    private func report(_ probe: ProbeTap, label: String) {
        let data = probe.snapshot()
        print("HLS probe diagnostics (\(label)): prepare=\(data.prepares), callbacks=\(data.callbacks), PCM frames=\(data.frames), format=\(data.format)")
    }

    @MainActor
    private func playbackStall(player: AVPlayer, item: AVPlayerItem) async throws -> Double {
        var lastPosition = player.currentTime().seconds
        var lastAdvance = ProcessInfo.processInfo.systemUptime
        let deadline = lastAdvance + 15
        var longest = 0.0
        while ProcessInfo.processInfo.systemUptime < deadline {
            try await Task.sleep(for: .milliseconds(25))
            if let error = item.error ?? player.error { throw error }
            let now = ProcessInfo.processInfo.systemUptime
            let position = player.currentTime().seconds
            if position > lastPosition + 0.005 {
                longest = max(longest, now - lastAdvance)
                lastPosition = position
                lastAdvance = now
            }
            if position > 7.60 { return longest }
        }
        throw NSError(domain: "HLSEQProbe.playbackStall", code: 1)
    }
    #endif

    @MainActor
    private func fixtureURL(_ name: String) throws -> URL {
        let fixtureHost = ProcessInfo.processInfo.environment["HLS_EQ_FIXTURE_ORIGIN"] ?? "http://127.0.0.1:18767"
        let origin = try XCTUnwrap(URL(string: fixtureHost))
        let host = origin.host?.lowercased() ?? ""
        guard origin.scheme == "http", origin.user == nil, origin.password == nil, origin.query == nil,
              origin.fragment == nil, host == "127.0.0.1" || host.hasSuffix(".local") else {
            throw NSError(domain: "HLSEQProbe.localFixtureOnly", code: 1)
        }
        return origin.appending(path: name)
    }

    @MainActor
    private func fixtureItem(_ name: String) throws -> AVPlayerItem {
        let item = AVPlayerItem(url: try fixtureURL(name))
        try AVAudioSession.sharedInstance().setCategory(.playback)
        try AVAudioSession.sharedInstance().setActive(true)
        return item
    }

    @MainActor
    private func waitFor(player: AVPlayer, item: AVPlayerItem, timeout: Double,
                         condition: () -> Bool) async throws {
        let deadline = ProcessInfo.processInfo.systemUptime + timeout
        repeat {
            if let error = item.error ?? player.error { throw error }
            if condition() { return }
            try await Task.sleep(for: .milliseconds(25))
        } while ProcessInfo.processInfo.systemUptime < deadline
        throw NSError(domain: "HLSEQProbe.timeout", code: 1, userInfo: [
            NSLocalizedDescriptionKey: "Timed out: time=\(player.currentTime().seconds), item=\(item.status.rawValue), player=\(player.timeControlStatus.rawValue)"
        ])
    }
}
