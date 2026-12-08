import Foundation

/// `lyricsfile` из lrclib (`hasWordSync`) — YAML с пословным временем → enhanced-LRC для `LyricsParser.parseLRC`.
/// Порт `windows/src-tauri/src/lyrics/lyricsfile.rs`: разбираем только то, что отдаёт lrclib (`lines:` →
/// `- text / start_ms / end_ms / words:` → `  - text / start_ms`); другое — не наш формат, `nil`.
/// **Правила менять в обоих местах**, общий пример — `windows/src-tauri/src/lyrics/lyricsfile.fixture.json`.
/// Третье место — Android `core/lyrics/Lyricsfile.kt` (та же фикстура): менять и там.
enum Lyricsfile {
    /// Промежуток между строками длиннее — вставляем пустую строку-паузу (как в обычном LRC lrclib).
    static let pauseMs = 3000
    /// Время дальше суток — мусор (и `Int(x)` на таком числе роняет приложение): считаем, что времени нет.
    static let maxMs = 86_400_000

    private struct Word {
        var text = ""
        var start: Int?
    }

    private struct Line {
        var text = ""
        var start: Int?
        var end: Int?
        var words: [Word] = []

        var worded: Bool { !words.isEmpty && words.allSatisfy { $0.start != nil } }
    }

    /// Скаляр YAML: `'…'` (`''` — кавычка), `"…"` (простые escape), иначе как есть.
    static func scalar(_ raw: Substring) -> String? {
        let v = raw.trimmingCharacters(in: .whitespaces)
        if v.hasPrefix("'") {
            guard v.count >= 2, v.hasSuffix("'") else { return nil }
            return String(v.dropFirst().dropLast()).replacingOccurrences(of: "''", with: "'")
        }
        if v.hasPrefix("\"") {
            guard v.count >= 2, v.hasSuffix("\"") else { return nil }
            var out = ""
            var chars = v.dropFirst().dropLast().makeIterator()
            while let c = chars.next() {
                guard c == "\\" else { out.append(c); continue }
                guard let e = chars.next() else { return nil }
                switch e {
                case "n": out.append("\n")
                case "t": out.append("\t")
                case "u":
                    var hex = ""
                    for _ in 0 ..< 4 { if let h = chars.next() { hex.append(h) } }
                    guard let code = UInt32(hex, radix: 16), let scalar = Unicode.Scalar(code) else { return nil }
                    out.unicodeScalars.append(scalar)
                default: out.append(e)
                }
            }
            return out
        }
        return v == "~" || v == "null" ? "" : v
    }

    /// `ключ: значение` → (ключ, значение). Строка без `:` — не наш формат.
    private static func keyValue(_ t: Substring) -> (Substring, Substring)? {
        if t.hasSuffix(":") { return (t.dropLast(), "") }
        guard let r = t.range(of: ": ") else { return nil }
        return (t[..<r.lowerBound], t[r.upperBound...])
    }

    private static func ms(_ v: Substring) -> Int? {
        guard let x = Double(v.trimmingCharacters(in: .whitespaces)), x >= 0, x <= Double(maxMs) else { return nil }
        return Int(x.rounded())
    }

    private static func setLine(_ line: inout Line, _ t: Substring) -> Bool {
        guard let (k, v) = keyValue(t) else { return false }
        switch k {
        case "text": guard let s = scalar(v) else { return false }; line.text = s
        case "start_ms": line.start = ms(v)
        case "end_ms": line.end = ms(v)
        default: break
        }
        return true
    }

    private static func setWord(_ word: inout Word, _ t: Substring) -> Bool {
        guard let (k, v) = keyValue(t) else { return false }
        switch k {
        case "text": guard let s = scalar(v) else { return false }; word.text = s
        case "start_ms": word.start = ms(v)
        default: break
        }
        return true
    }

    private static func parse(_ src: String) -> [Line]? {
        var lines: [Line] = []
        var inLines = false
        for rawLine in src.split(omittingEmptySubsequences: false, whereSeparator: { $0 == "\n" || $0 == "\r\n" }) {
            let raw = rawLine.hasSuffix("\r") ? rawLine.dropLast() : rawLine
            let trimmed = raw.trimmingCharacters(in: .whitespaces)
            if trimmed.isEmpty || trimmed.hasPrefix("#") { continue }
            let t = raw.drop(while: { $0 == " " })
            let indent = raw.count - t.count
            if indent == 0 {
                if inLines, t.hasPrefix("- ") {
                    var line = Line()
                    guard setLine(&line, t.dropFirst(2)) else { return nil }
                    lines.append(line)
                } else {
                    inLines = t == "lines:"
                }
                continue
            }
            guard inLines else { continue }
            guard !lines.isEmpty else { return nil }
            let li = lines.count - 1
            switch indent {
            case 2:
                if t.hasPrefix("- ") {
                    var word = Word()
                    guard setWord(&word, t.dropFirst(2)) else { return nil }
                    lines[li].words.append(word)
                } else {
                    guard setLine(&lines[li], t) else { return nil }
                }
            case 4:
                guard !lines[li].words.isEmpty else { return nil }
                guard setWord(&lines[li].words[lines[li].words.count - 1], t) else { return nil }
            default:
                return nil
            }
        }
        return lines
    }

    static func stamp(_ ms: Int) -> String {
        String(format: "%02d:%02d.%03d", ms / 60000, ms / 1000 % 60, ms % 1000)
    }

    /// `lyricsfile` → enhanced-LRC (`[мм:сс.ммм]<мм:сс.ммм>слово …<конец>`). Ни одной строки со словами — `nil`:
    /// тогда берётся обычный `syncedLyrics`.
    static func toLRC(_ src: String) -> String? {
        guard let parsed = parse(src) else { return nil }
        let lines = parsed.filter { $0.start != nil }
        guard lines.contains(where: \.worded) else { return nil }
        var out: [String] = []
        for (i, l) in lines.enumerated() {
            let start = l.start ?? 0
            // строка начинается с первого слова: parseLRC ставит первое слово на время строки
            let first = l.worded ? (l.words.first?.start ?? start) : start
            var row = "[\(stamp(first))]"
            if l.worded {
                for w in l.words { row += "<\(stamp(w.start ?? start))>\(w.text)" }
                let last = l.words.last?.start ?? start
                if let end = l.end, end > last { row += "<\(stamp(end))>" }
            } else {
                row += l.text.trimmingCharacters(in: .whitespaces)
            }
            out.append(row)
            if let end = l.end, i + 1 < lines.count, let next = lines[i + 1].start, next >= end + pauseMs {
                out.append("[\(stamp(end))]")
            }
        }
        return out.joined(separator: "\n")
    }
}
