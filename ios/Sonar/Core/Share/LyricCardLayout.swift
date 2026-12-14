import Foundation

/// Раскладка карточки строк (docs/PACK_2.md §5): выбранные строки идут крупным набором, каждая — своим абзацем;
/// кегль подбирается по длине, длинное переносится по словам, слово шире строки (и сплошной CJK) — по знакам;
/// не влезло даже мелким кеглем — хвост с «…». Перенос выровнен: строки примерно одной длины, без висящего
/// короткого слова в конце, а предлоги и союзы в 1–2 буквы не остаются в конце строки. Ширину меряет
/// вызывающий (`measure`, на устройстве — UIFont). Тот же алгоритм — ПК `windows/src/lib/lyric-card-layout.ts`,
/// общий пример — `site/src/lib/lyric-card.fixture.json` (менять вместе с примером).
enum LyricCardLayout {
    enum Format: String, CaseIterable, Codable, Sendable {
        case feed, story

        var spec: Spec {
            switch self {
            case .feed: Spec(width: 1080, height: 1350, maxSize: 76, minSize: 44, maxRows: 7)
            case .story: Spec(width: 1080, height: 1920, maxSize: 88, minSize: 48, maxRows: 10)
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
        /// По абзацу на выбранную строку, внутри — строки после переноса.
        let verses: [[String]]
        /// Строк больше четырёх или текст обрезан «…».
        let truncated: Bool
    }

    /// Ширина набора, px карточки.
    static let textWidth: Double = 880
    static let maxLines = 4
    static let sizeStep: Double = 4
    private static let ellipsis = "…"

    typealias Measure = (String, Double) -> Double

    /// Слово в 1–2 буквы (знаки Unicode L*, как `\p{L}{1,2}` на ПК).
    private static func isShort(_ word: String) -> Bool {
        let scalars = word.unicodeScalars
        guard !scalars.isEmpty, scalars.count <= 2 else { return false }
        return scalars.allSatisfy { scalar in
            switch scalar.properties.generalCategory {
            case .uppercaseLetter, .lowercaseLetter, .titlecaseLetter, .modifierLetter, .otherLetter: true
            default: false
            }
        }
    }

    /// Слова без пробелов; слово в 1–2 буквы («в», «на», «я») склеено со следующим, чтобы не висело в конце строки.
    /// `glue == false` — без склейки (запасной ход, когда склеенная цепочка не влезла в строку).
    private static func tokens(_ text: String, glue: Bool) -> [String] {
        var out: [String] = []
        var held = ""
        for word in text.split(whereSeparator: \.isWhitespace).map(String.init) {
            let token = held.isEmpty ? word : "\(held) \(word)"
            if glue, isShort(word) {
                held = token
            } else {
                out.append(token)
                held = ""
            }
        }
        if !held.isEmpty { out.append(held) }
        return out
    }

    /// Жадный перенос слов в ширину `width`.
    private static func greedy(_ words: [String], size: Double, width: Double, measure: Measure) -> [String] {
        func fits(_ s: String) -> Bool { measure(s, size) <= width }
        var rows: [String] = []
        var line = ""
        for word in words {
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
                if !isBlank(cur), !fits(grown) {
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

    /// Перенос `text` в ширину `width`: столько же строк, сколько даёт жадный, но самая узкая ширина, при которой
    /// их столько же, — так последняя строка не остаётся одним словом.
    static func wrap(_ text: String, size: Double, width: Double, measure: Measure) -> [String] {
        var words = tokens(text, glue: true)
        // цепочка коротких слов шире строки — не склеиваем, иначе слово порвётся посреди
        if words.contains(where: { measure($0, size) > width }) { words = tokens(text, glue: false) }
        let rows = greedy(words, size: size, width: width, measure: measure)
        if rows.count < 2 { return rows }
        let widest = (words.map { measure($0, size) }.max() ?? 0).rounded(.up)
        if widest > width { return rows }
        var lo = widest
        var hi = width.rounded(.down)
        while lo < hi {
            let mid = ((lo + hi) / 2).rounded(.down)
            if greedy(words, size: size, width: mid, measure: measure).count <= rows.count {
                hi = mid
            } else {
                lo = mid + 1
            }
        }
        return greedy(words, size: size, width: lo, measure: measure)
    }

    static func layout(_ lines: [String], format: Format, measure: Measure) -> Result {
        let spec = format.spec
        let picked = lines.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
        let kept = Array(picked.prefix(maxLines))
        let over = picked.count > maxLines
        func wrapAt(_ size: Double) -> [[String]] { kept.map { wrap($0, size: size, width: textWidth, measure: measure) } }
        var size = spec.maxSize
        while size >= spec.minSize {
            let verses = wrapAt(size)
            if verses.reduce(0, { $0 + $1.count }) <= spec.maxRows {
                return Result(size: size, verses: verses, truncated: over)
            }
            size -= sizeStep
        }
        let verses = cut(wrapAt(spec.minSize), budget: spec.maxRows, size: spec.minSize, measure: measure)
        return Result(size: spec.minSize, verses: verses, truncated: true)
    }

    /// Оставить первые `budget` строк; последняя оставшаяся — с «…».
    private static func cut(_ verses: [[String]], budget: Int, size: Double, measure: Measure) -> [[String]] {
        var out: [[String]] = []
        var left = budget
        for verse in verses {
            guard left > 0 else { break }
            if verse.count <= left {
                out.append(verse)
                left -= verse.count
                continue
            }
            var kept = Array(verse.prefix(left))
            kept[kept.count - 1] = ellipsize(kept[kept.count - 1], size: size, measure: measure)
            out.append(kept)
            left = 0
        }
        return out
    }

    /// Срезать с конца, пока строка с «…» не влезет.
    private static func ellipsize(_ text: String, size: Double, measure: Measure) -> String {
        var chars = Array(text)
        while !chars.isEmpty, measure(trimEnd(String(chars)) + ellipsis, size) > textWidth { chars.removeLast() }
        return trimEnd(String(chars)) + ellipsis
    }

    private static func isBlank(_ s: String) -> Bool {
        s.allSatisfy(\.isWhitespace)
    }

    private static func trimEnd(_ s: String) -> String {
        var out = s
        while out.last?.isWhitespace == true { out.removeLast() }
        return out
    }
}
