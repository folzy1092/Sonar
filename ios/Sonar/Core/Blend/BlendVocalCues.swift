import Foundation

// Где в треке A поют — по синхронному тексту (зеркало Windows `player/blend/vocal-cues.ts`, общие векторы —
// `windows/src/player/blend/vocal-cues.fixture.json`). Нужно сведению «Авто» («После вокала», docs/BLEND.md):
// переход начинается, когда отзвучала последняя строка, а не просто в конце трека. Берётся только уже
// загруженный текст; длительность строки на экране может тянуться на весь аутро, поэтому конец строки
// оценивается по словам или по числу слов.

/// Снимок вокала текущего трека для плана: `revision` меняется, когда меняется сам снимок (пришёл текст,
/// сдвинули его время), — так ещё не начатый план пересчитывается.
struct BlendVocalSnapshot: Equatable, Sendable {
    var revision: Int
    var timing: BlendVocalTiming
}

enum BlendVocalCues {
    /// Строка текста в секундах трека, как в Windows: начало, длительность, слова.
    struct Line: Equatable, Sendable {
        struct Word: Equatable, Sendable {
            var time: Double
            var duration: Double
            var isBackground: Bool
        }

        var time: Double
        var duration: Double
        var text: String
        var isBackground: Bool
        var words: [Word]
    }

    /// Текст телефона → строки Windows: время — начало, длительность — конец минус начало.
    static func lines(of lyrics: Lyrics) -> [Line] {
        lyrics.lines.map { line in
            Line(time: line.start, duration: line.duration, text: line.text, isBackground: line.isBackground,
                 words: line.words.map { .init(time: $0.start, duration: $0.duration, isBackground: $0.isBackground) })
        }
    }

    /// Вокал по тексту `lyrics` при сдвиге текста `offsetSec` (с) и длине трека `durationMs`; `nil` — текст
    /// без времени, неполный или явно не от этой записи.
    static func timing(_ lyrics: Lyrics?, offsetSec: Double, durationMs: Double) -> BlendVocalTiming? {
        guard let lyrics, lyrics.synced else { return nil }
        return timing(lines: lines(of: lyrics), offsetSec: offsetSec, durationMs: durationMs)
    }

    static func timing(lines input: [Line], offsetSec: Double, durationMs: Double) -> BlendVocalTiming? {
        guard durationMs > 0, durationMs.isFinite, offsetSec.isFinite else { return nil }
        // сортировка устойчивая, как в JS: при равном времени — порядок текста
        let lines = input.enumerated()
            .compactMap { item -> (index: Int, line: Line, tokens: [String])? in
                let words = Self.tokens(item.element.text)
                return item.element.time.isFinite && !words.isEmpty ? (item.offset, item.element, words) : nil
            }
            .sorted { $0.line.time != $1.line.time ? $0.line.time < $1.line.time : $0.index < $1.index }
        var spans: [BlendVocalTiming.Span] = []
        var timed = 0
        for i in lines.indices {
            let line = lines[i].line
            let tokens = lines[i].tokens
            let before = i > 0 ? lines[i - 1].line.time : -Double.infinity
            let after = i + 1 < lines.count ? lines[i + 1].line.time : Double.infinity
            let rawStart = (line.time - offsetSec) * 1000
            if rawStart < -2000 || rawStart >= durationMs { continue }
            let startMs = max(0, rawStart)
            var wordEnd = -Double.infinity
            for word in line.words {
                if word.isBackground || !word.time.isFinite || !(word.duration > 0) ||
                    word.time < line.time - 0.4 || word.time > min(after + 0.25, line.time + 12) { continue }
                wordEnd = max(wordEnd, word.time + min(word.duration, 1.8))
            }
            let lineEstimate = max(0.75, min(4.5, Double(tokens.count) * 0.37))
            let reported = line.duration > 0 ? min(line.duration, lineEstimate) : lineEstimate
            let sourceEnd = wordEnd.isFinite ? max(line.time + 0.2, wordEnd) : line.time + reported
            let endMs = min(durationMs, (min(sourceEnd, after) - offsetSec) * 1000)
            if !(endMs > startMs) { continue }
            // короткий повторяющийся припев или короткий ответ между строками — не выбрасываем
            let short = tokens.count <= 2 && tokens.joined().utf16.count <= 9 && endMs - startMs <= 1300
            let nearby = line.time - before <= 2.5 || after - line.time <= 2.5
            let role: BlendVocalTiming.Role = line.isBackground || (short && !nearby) ? .adlib : .main
            if role == .main && wordEnd.isFinite { timed += 1 }
            spans.append(.init(startMs: startMs, endMs: endMs, role: role))
        }
        let main = spans.filter { $0.role == .main }
        guard let first = main.first, let last = main.last, main.count >= 6,
              (last.endMs - first.startMs) / durationMs >= 0.25, last.endMs >= durationMs * 0.6 else { return nil }
        return BlendVocalTiming(confidence: Double(timed) / Double(main.count) >= 0.6 ? 0.88 : 0.78, spans: spans)
    }

    /// Слова строки, как `[\p{L}\p{N}]+` после NFKC и нижнего регистра в Windows.
    static func tokens(_ text: String) -> [String] {
        var out: [String] = []
        var current = String.UnicodeScalarView()
        for scalar in text.precomposedStringWithCompatibilityMapping.lowercased().unicodeScalars {
            if isWordScalar(scalar) {
                current.append(scalar)
            } else if !current.isEmpty {
                out.append(String(current))
                current = String.UnicodeScalarView()
            }
        }
        if !current.isEmpty { out.append(String(current)) }
        return out
    }

    private static func isWordScalar(_ scalar: Unicode.Scalar) -> Bool {
        switch scalar.properties.generalCategory {
        case .uppercaseLetter, .lowercaseLetter, .titlecaseLetter, .modifierLetter, .otherLetter,
             .decimalNumber, .letterNumber, .otherNumber:
            return true
        default:
            return false
        }
    }
}
