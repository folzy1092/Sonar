import Foundation

/// Раскладка карточки строк «как Genius» (docs/PACK_2.md §5): каждая выбранная строка — своей белой плашкой; кегль
/// по длине, перенос по словам, слово шире строки (и сплошной CJK) — по знакам; не влезло даже мелким кеглем —
/// хвост с «…». Ширину меряет вызывающий (`measure`, на устройстве — UIFont). Тот же алгоритм — ПК
/// `windows/src/lib/lyric-card-layout.ts`, общий пример — `site/src/lib/lyric-card.fixture.json` (менять вместе).
enum LyricCardLayout {
    enum Format: String, CaseIterable, Codable, Sendable {
        case feed, story

        var spec: Spec {
            switch self {
            case .feed: Spec(width: 1080, height: 1350, maxSize: 64, minSize: 36, maxRows: 9)
            case .story: Spec(width: 1080, height: 1920, maxSize: 72, minSize: 40, maxRows: 12)
            }
        }
    }

    struct Spec: Equatable, Sendable {
        let width: Double
        let height: Double
        let maxSize: Double
        let minSize: Double
        let maxRows: Int
    }

    struct Result: Equatable, Codable, Sendable {
        let size: Double
        /// По плашке на выбранную строку, внутри — строки после переноса.
        let plates: [[String]]
        /// Строк больше четырёх или текст обрезан «…».
        let truncated: Bool
    }

    /// Ширина текста внутри плашки, px карточки.
    static let textWidth: Double = 832
    static let maxLines = 4
    static let sizeStep: Double = 4
    private static let ellipsis = "…"

    typealias Measure = (String, Double) -> Double

    static func wrap(_ text: String, size: Double, width: Double, measure: Measure) -> [String] {
        func fits(_ s: String) -> Bool { measure(s, size) <= width }
        var rows: [String] = []
        var line = ""
        for word in text.split(whereSeparator: \.isWhitespace).map(String.init) {
            let next = line.isEmpty ? word : "\(line) \(word)"
            if fits(next) {
                line = next
                continue
            }
            if fits(word) {
                rows.append(line)
                line = word
                continue
            }
            // слово шире строки (или сплошной CJK) — продолжаем текущую строку по знакам
            var cur = line.isEmpty ? "" : "\(line) "
            for ch in word {
                let grown = cur + String(ch)
                if !cur.trimmingCharacters(in: .whitespaces).isEmpty, !fits(grown) {
                    rows.append(trimEnd(cur))
                    cur = String(ch)
                } else {
                    cur = grown
                }
            }
            line = cur
        }
        if !line.isEmpty { rows.append(line) }
        return rows
    }

    static func layout(_ lines: [String], format: Format, measure: Measure) -> Result {
        let spec = format.spec
        let picked = lines.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
        let kept = Array(picked.prefix(maxLines))
        let over = picked.count > maxLines
        func wrapAt(_ size: Double) -> [[String]] { kept.map { wrap($0, size: size, width: textWidth, measure: measure) } }
        var size = spec.maxSize
        while size >= spec.minSize {
            let plates = wrapAt(size)
            if plates.reduce(0, { $0 + $1.count }) <= spec.maxRows {
                return Result(size: size, plates: plates, truncated: over)
            }
            size -= sizeStep
        }
        let plates = cut(wrapAt(spec.minSize), budget: spec.maxRows, size: spec.minSize, measure: measure)
        return Result(size: spec.minSize, plates: plates, truncated: true)
    }

    private static func cut(_ plates: [[String]], budget: Int, size: Double, measure: Measure) -> [[String]] {
        var out: [[String]] = []
        var left = budget
        for plate in plates {
            guard left > 0 else { break }
            if plate.count <= left {
                out.append(plate)
                left -= plate.count
                continue
            }
            var kept = Array(plate.prefix(left))
            kept[kept.count - 1] = ellipsize(kept[kept.count - 1], size: size, measure: measure)
            out.append(kept)
            left = 0
        }
        return out
    }

    private static func ellipsize(_ text: String, size: Double, measure: Measure) -> String {
        var chars = Array(text)
        while !chars.isEmpty, measure(trimEnd(String(chars)) + ellipsis, size) > textWidth { chars.removeLast() }
        return trimEnd(String(chars)) + ellipsis
    }

    private static func trimEnd(_ s: String) -> String {
        var out = s
        while out.last?.isWhitespace == true { out.removeLast() }
        return out
    }
}
