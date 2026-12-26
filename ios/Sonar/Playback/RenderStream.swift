import AVFoundation
import Synchronization

/// Один producer декодирует, один consumer (AVAudioSourceNode) читает. Каждая
/// перемотка получает отдельное кольцо, включая переход на ту же позицию.
final class RenderStream: @unchecked Sendable {
    static let capacity = 65_536
    private let samples = UnsafeMutablePointer<SIMD2<Float>>.allocate(capacity: capacity)
    let origin: Int
    let end: Int
    private let head: Atomic<Int>
    private let tail: Atomic<Int>
    let failed = Atomic(false)
    let cancelled = Atomic(false)
    let position: Atomic<Double>
    let lastBlock = Atomic<UInt64>(0)
    let actualRate = Atomic<Double>(1)
    let underruns = Atomic<Int>(0)
    private var cursor: Double
    private var rate: Double = 1
    private var destination: Double = 1
    // Две секунды на выходных часах 48 кГц. Наклон выражен на всю длительность кривой.
    private static let rampFrames = 96_000
    private var remaining = 0
    private var rampOrigin = 0.0
    private var rampRate = 1.0
    private var tangent = 0.0
    private var rampTangent = 0.0
    private var inheritedRate = false
    private var hop = 0
    private var grain = 0
    private var previous = 0
    private var stretching = false

    init(origin: Int, end: Int) {
        self.origin = origin
        self.end = end
        head = Atomic(origin)
        tail = Atomic(origin)
        position = Atomic(Double(origin))
        cursor = Double(origin)
    }

    deinit { samples.deallocate() }

    var unavailable: Bool {
        failed.load(ordering: .acquiring) ||
            (underruns.load(ordering: .acquiring) > 0 && lastBlock.load(ordering: .acquiring) == 0)
    }

    var buffered: Int { tail.load(ordering: .acquiring) - Int(position.load(ordering: .acquiring)) }
    var writable: Int { Self.capacity - (tail.load(ordering: .relaxed) - head.load(ordering: .acquiring)) }

    @discardableResult
    func append(_ count: Int, sample: (Int) -> SIMD2<Float>) -> Bool {
        let start = tail.load(ordering: .relaxed)
        guard count > 0, count <= writable, count <= end - start else { return false }
        for i in 0..<count { samples[(start + i) & (Self.capacity - 1)] = sample(i) }
        tail.store(start + count, ordering: .releasing)
        return true
    }

    typealias File = DownloadStore.SingleOutputAuthorization

    static func prepare(_ file: File, seconds: Double) async throws -> RenderStream {
        guard file.isCurrent(), seconds.isFinite else { throw SingleOutputLocalDecoder.Failure.unavailableFile }
        let decoder = try await SingleOutputLocalDecoder.openAuthorizedDownload(at: file.url, expectedBytes: file.bytes)
        let end = Int(decoder.frameCount)
        let origin = Int(min(Double(end - 1), max(0, (seconds * 48_000).rounded())))
        if origin > 0 { try decoder.seek(to: Int64(origin)) }
        let stream = RenderStream(origin: origin, end: end)
        try stream.fill(decoder, file: file)
        return stream
    }

    // Одна независимая задача на источник. Никаких await B на пути пополнения A.
    private func fill(_ decoder: SingleOutputLocalDecoder, file: File) throws {
        while writable >= 4096, tail.load(ordering: .relaxed) < end {
            try Task.checkCancellation()
            guard !cancelled.load(ordering: .acquiring), file.isCurrent(),
                  let chunk = try decoder.read(), Int(chunk.startFrame) == tail.load(ordering: .relaxed),
                  let planes = chunk.buffer.floatChannelData, file.isCurrent(),
                  append(Int(chunk.buffer.frameLength), sample: { SIMD2(planes[0][$0], planes[1][$0]) })
            else { throw SingleOutputLocalDecoder.Failure.truncatedFile }
        }
        if tail.load(ordering: .relaxed) < end {
            Task.detached(priority: .userInitiated) { [weak self] in
                do {
                    try await Task.sleep(for: .milliseconds(40))
                    try self?.fill(decoder, file: file)
                } catch { self?.failed.store(true, ordering: .releasing) }
            }
        }
    }

    @inline(__always)
    private func read(_ i: Int) -> SIMD2<Float> { samples[i & (Self.capacity - 1)] }

    // WSOLA. Один сдвиг для обоих каналов, окно 20 мс с перекрытием 10 мс.
    // Сравниваем продолжение предыдущего зерна с окрестностью интеграла
    // скорости. Ошибка выбора фазы не накапливается в часах трека.
    private func align(_ expected: Int, continuation: Int, limit: Int) -> Int {
        let lo = max(origin, expected - 240)
        let hi = min(limit - 960, expected + 240)
        guard lo <= hi, continuation + 480 <= limit else { return expected }
        if rate == 1, remaining == 0, abs(continuation - expected) <= 240 { return continuation }
        var best = expected
        var score: Float = -.infinity
        func search(_ start: Int, _ stop: Int, _ step: Int) {
            for p in stride(from: start, through: stop, by: step) {
                var cross: Float = 0
                var energy: Float = 1e-10
                for j in stride(from: 0, to: 480, by: 12) {
                    let x = read(continuation + j), y = read(p + j)
                    let product = x * y, sum = x * x + y * y
                    cross += product.x + product.y
                    energy += sum.x + sum.y
                }
                let candidate = 2 * cross / energy - Float(abs(p - expected)) * 0.00001
                if candidate > score { best = p; score = candidate }
            }
        }
        search(lo, hi, 8)
        search(max(lo, best - 7), min(hi, best + 7), 1)
        return best
    }

    /// До установки кольца публикуем для интерфейса последнюю фактическую скорость.
    /// Между двумя перемотками на паузе декодер ещё не сдвинулся от origin.
    @MainActor
    func inheritRate(beforeInstall old: RenderStream) {
        guard old.inheritedRate || old.position.load(ordering: .acquiring) > Double(old.origin) else { return }
        let actual = old.actualRate.load(ordering: .acquiring)
        guard (0.25...4).contains(actual) else { return }
        inheritedRate = true
        rate = actual
        destination = actual
        actualRate.store(actual, ordering: .releasing)
    }

    /// Состояние огибающей переносится только на потоке микшера, в том же голосе.
    /// Позиция и буферы WSOLA остаются у своего декодера.
    struct RatePath {
        fileprivate let rate, destination, rampRate, tangent, rampTangent, distance: Double
        fileprivate let remaining: Int
    }

    var ratePath: RatePath {
        RatePath(rate: rate, destination: destination, rampRate: rampRate, tangent: tangent,
                 rampTangent: rampTangent, distance: cursor - rampOrigin, remaining: remaining)
    }

    func continueRate(_ path: RatePath?) -> Bool {
        guard inheritedRate, cursor == Double(origin), let path else { return false }
        rate = path.rate
        destination = path.destination
        remaining = path.remaining
        rampRate = path.rampRate
        tangent = path.tangent
        rampTangent = path.rampTangent
        // Новый отсчёт позиции — от места перемотки, ход возврата остаётся прежним.
        rampOrigin = cursor - path.distance
        return true
    }

    /// Кубическая кривая Эрмита. При смене цели продолжаем из реальной точки
    /// и с тем же наклоном. В конце производная равна нулю. Позиция берётся
    /// из точного интеграла, без накопления ошибки между блоками разной длины.
    @inline(__always)
    private func advance() {
        guard remaining > 0 else {
            cursor = min(Double(end), cursor + rate)
            return
        }
        remaining -= 1
        let elapsed = Double(Self.rampFrames - remaining)
        let x = elapsed / Double(Self.rampFrames)
        let delta = destination - rampRate
        let a = 3 * delta - 2 * rampTangent
        let b = rampTangent - 2 * delta
        let average = rampRate + x * (rampTangent / 2 + x * (a / 3 + x * b / 4))
        cursor = min(Double(end), rampOrigin + elapsed * average)
        rate = remaining == 0 ? destination : rampRate + x * (rampTangent + x * (a + x * b))
        tangent = remaining == 0 ? 0 : rampTangent + x * (2 * a + 3 * x * b)
    }

    /// Только render thread. Фаза и ramp останавливаются вместе с потоком.
    func render(_ left: UnsafeMutablePointer<Float>, _ right: UnsafeMutablePointer<Float>,
                count: Int, target: Double, preserve: Bool) -> Int {
        let limit = tail.load(ordering: .acquiring)
        if target != destination {
            destination = target
            if cursor == Double(origin), !inheritedRate {
                rate = target
                remaining = 0
            } else {
                rampOrigin = cursor
                rampRate = rate
                // Вторая контрольная точка Безье остаётся в допустимом диапазоне скоростей.
                rampTangent = min(3 * (4 - rate), max(3 * (0.25 - rate), tangent))
                remaining = Self.rampFrames
            }
        }
        var n = 0
        while n < count, cursor < Double(end) {
            let i = Int(cursor)
            guard limit == end || i + 2048 < limit else {
                underruns.wrappingAdd(1, ordering: .relaxed)
                break
            }
            let value: SIMD2<Float>
            if preserve && (rate != 1 || remaining > 0 || stretching) {
                if !stretching {
                    grain = i
                    previous = i
                    stretching = true
                    hop = 0
                } else if hop == 480 {
                    previous = grain + 480
                    grain = align(i, continuation: previous, limit: limit)
                    hop = 0
                }
                let a = previous + hop, b = grain + hop
                if a < limit, b < limit {
                    let x = read(a)
                    value = x + (read(b) - x) * (Float(hop) / 480)
                } else { value = read(i) }
                hop += 1
            } else {
                stretching = false
                let x = read(i)
                value = x + (read(min(limit - 1, i + 1)) - x) * Float(cursor - Double(i))
            }
            left[n] = value.x
            right[n] = value.y
            advance()
            n += 1
        }
        head.store(max(origin, Int(cursor) - 4096), ordering: .releasing)
        position.store(cursor, ordering: .releasing)
        actualRate.store(rate, ordering: .releasing)
        return n
    }
}
