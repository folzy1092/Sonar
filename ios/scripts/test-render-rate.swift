import Foundation

/// Один и тот же тестовый сигнал подаётся в оба режима реального RenderStream.
private final class Probe {
    let stream = RenderStream(origin: 0, end: 500_000)
    var supplied = 0
    var left = [Float]()
    var right = [Float]()
    var rate: Double { stream.actualRate.load(ordering: .acquiring) }
    var cursor: Double { stream.position.load(ordering: .acquiring) }

    func render(_ frames: Int, target: Double, block: Int = 480, preserve: Bool = false) {
        var l = [Float](repeating: 0, count: block)
        var r = l
        var pending = frames
        while pending > 0 {
            if stream.writable >= 16_384 {
                let added = stream.append(16_384) { i in SyntheticVoice.sample(self.supplied + i) }
                precondition(added)
                supplied += 16_384
            }
            let want = min(pending, block)
            let n = stream.render(&l, &r, count: want, target: target, preserve: preserve)
            precondition(n == want)
            left.append(contentsOf: l.prefix(n))
            right.append(contentsOf: r.prefix(n))
            pending -= n
        }
    }
}

@main
private enum Studio {
    static func measure(_ initial: Double, preserve: Bool) -> Bool {
        let p = Probe()
        p.render(96_000, target: initial, preserve: preserve)
        return SyntheticVoice.compare(initial, preserve: preserve, left: p.left, right: p.right, position: p.cursor, source: "RenderStream")
    }

    static func main() async throws {
        var failures = 0
        for initial in [0.90, 0.935, 0.962, 0.999, 1.0, 1.001, 1.035, 1.08, 1.083] {
            for mode in [false, true] where !measure(initial, preserve: mode) { failures += 1 }
            #if APPLE_COMPARISON
            let native = try await AppleTimeDomain.render(rate: initial, sample: SyntheticVoice.sample)
            if !SyntheticVoice.compare(initial, preserve: true, left: native.left, right: native.right,
                        position: initial * 96_000, source: "AVAssetReader.timeDomain") {
                print("Контрольный алгоритм .timeDomain вне допуска RenderStream")
                failures += 1
            }
            #endif
            let p = Probe()
            p.render(2400, target: initial)
            var maxPositionError = 0.0
            var maxRateError = 0.0
            for step in 1...200 {
                p.render(480, target: 1)
                let x = Double(step) / 200
                let reference = initial + (1 - initial) * x * x * (3 - 2 * x)
                let integral = initial * (2400 + x * 96_000) + (1 - initial) * 96_000 * (x * x * x - 0.5 * pow(x, 4))
                maxPositionError = max(maxPositionError, abs(integral - p.cursor))
                maxRateError = max(maxRateError, abs(reference - p.rate))
            }
            print("rate=\(initial) maxRateError=\(maxRateError) maxFrameError=\(maxPositionError)")
            if maxPositionError > 0.00001 || maxRateError > 1e-9 { failures += 1 }
            for quantum in [128, 256, 512, 1024, 2048, 4096] {
                let other = Probe()
                other.render(2400, target: initial, block: quantum)
                other.render(96_000, target: 1, block: quantum)
                precondition(other.left == p.left && other.right == p.right && other.cursor == p.cursor)
            }
        }
        // Exact requested returns with pitch preservation through the real PCM path.
        for initial in [0.90, 1.0, 1.08] {
            let p = Probe()
            p.render(2400, target: initial, preserve: true)
            var previous = p.rate
            for _ in 1...200 {
                p.render(480, target: 1, preserve: true)
                precondition(initial < 1 ? previous <= p.rate && p.rate <= 1 : previous >= p.rate && p.rate >= 1)
                previous = p.rate
            }
            precondition(abs(p.rate - 1) < 1e-10)
            precondition(p.stream.underruns.load(ordering: .acquiring) == 0)
            if !SyntheticVoice.compare(initial, preserve: true, left: p.left, right: p.right,
                position: p.cursor, source: "RenderStream", returning: true) { failures += 1 }
        }
        // Новая цель не меняет скорость или наклон в момент команды.
        for offset in [0, 24_000, 48_000, 91_200, 96_000] {
            let p = Probe()
            p.render(2400, target: 0.935)
            p.render(offset, target: 1)
            let before = p.rate
            p.render(1, target: 1)
            let delta = p.rate - before
            let anchor = p.cursor
            let prior = p.rate
            p.render(1, target: 0.962)
            if abs((p.rate - prior) - delta) > 1e-9 || abs(p.cursor - anchor - prior) > 0.00001 { failures += 1 }
            p.render(95_999, target: 0.962)
            precondition(abs(p.rate - 0.962) < 1e-10)
        }
        print("Digital signal failures=\(failures). PCM before DSP. Physical output unknown.")
        if failures > 0 { exit(1) }
    }
}
