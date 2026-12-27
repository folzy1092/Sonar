import AVFoundation
import Observation

/// Два изолированных импульса. Частота отсчётов не меняет ни их длительность, ни громкость.
enum StereoCheck {
    enum Channel { case left, right }
    enum Failure: Error { case format }
    enum Access: Equatable {
        case busy, muted, ready(Float)

        static func evaluate(occupied: Bool, muted: Bool, volume: Float, outputVolume: Float) -> Self {
            if occupied { return .busy }
            guard !muted, volume.isFinite, volume > 0, outputVolume.isFinite, outputVolume > 0 else { return .muted }
            // Уровень выхода уже применяет iOS. Повторно умножать на него нельзя.
            return .ready(min(volume, 1))
        }
    }

    static func channel(at seconds: Double) -> Channel? {
        if (0.25..<0.5).contains(seconds) { return .left }
        if (1.25..<1.5).contains(seconds) { return .right }
        return nil
    }

    static func signal(rate: Int, gain: Float) throws -> AVAudioPCMBuffer {
        guard rate == 44_100 || rate == 48_000, gain.isFinite, (0...1).contains(gain),
              let format = AVAudioFormat(standardFormatWithSampleRate: Double(rate), channels: 2),
              let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(2 * rate)),
              let planes = buffer.floatChannelData else { throw Failure.format }
        buffer.frameLength = buffer.frameCapacity
        for c in 0..<2 {
            planes[c].update(repeating: 0, count: 2 * rate)
            for i in 0..<(rate / 4) {
                let t = Double(i) / Double(rate)
                let envelope = sin(.pi * t / 0.25)
                let sample = Float(0.035 * sin(2 * .pi * 440 * t) * envelope * envelope) * gain
                planes[c][c * rate + rate / 4 + i] = StereoPeakLimiter.soft(sample)
            }
        }
        return buffer
    }

    /// В приложении и при автономном рендере используются одни и те же буфер, узел и микшер.
    @MainActor final class Graph {
        let engine = AVAudioEngine()
        let player = AVAudioPlayerNode()
        let buffer: AVAudioPCMBuffer

        init(rate: Int, gain: Float) throws {
            buffer = try StereoCheck.signal(rate: rate, gain: gain)
            engine.attach(player)
            engine.connect(player, to: engine.mainMixerNode, format: buffer.format)
        }

        func start() throws {
            player.scheduleBuffer(buffer)
            engine.prepare()
            try engine.start()
            player.play()
        }

        func stop() {
            player.stop()
            engine.stop()
        }

        var currentTime: Double? {
            guard let time = player.lastRenderTime, let position = player.playerTime(forNodeTime: time),
                  position.sampleRate > 0 else { return nil }
            return Double(position.sampleTime) / position.sampleRate
        }
    }
}

/// Не меняет настройки плеера, категорию аудиосессии или громкость устройства.
@MainActor @Observable
final class StereoCheckPlayer {
    private var graph: StereoCheck.Graph?
    @ObservationIgnored private var monitor: Task<Void, Never>?
    private(set) var channel: StereoCheck.Channel?
    private(set) var failed = false
    var running: Bool { graph != nil }

    func start(rate: Double, access: @escaping @MainActor () -> StereoCheck.Access) {
        guard !running, case let .ready(gain) = access() else { return }
        failed = false
        do {
            let output = try StereoCheck.Graph(rate: rate == 44_100 ? 44_100 : 48_000, gain: gain)
            guard access() == .ready(gain) else { return }
            graph = output
            try output.start()
            let deadline = ContinuousClock.now.advanced(by: .seconds(2))
            monitor = Task { @MainActor [weak self, weak output] in
                while !Task.isCancelled, let self, let output, self.graph === output {
                    guard .now < deadline, output.engine.isRunning, case let .ready(current) = access(), current >= gain
                    else { self.stop(); return }
                    let playing = StereoCheck.channel(at: output.currentTime ?? 0)
                    if playing != self.channel { self.channel = playing }
                    do { try await Task.sleep(for: .milliseconds(20)) } catch { return }
                }
            }
        } catch {
            stop()
            failed = true
        }
    }

    func stop() {
        monitor?.cancel()
        monitor = nil
        graph?.stop()
        graph = nil
        channel = nil
    }
}
