import Foundation
import CryptoKit

/// «В мои плейлисты» и «Сохранить очередь» (COMMUNITY Э10): имя копии и что сохранять из очереди — порт ПК
/// `windows/src/lib/playlist-copy.ts`, общий пример `windows/src/lib/playlist-copy.fixture.json` (**менять в обоих местах**).
/// Длина считается по Unicode-скалярам — как `[...s]` на ПК.
enum PlaylistCopy {
    /// Снимок подборки: тот же ключ на ПК и телефоне, без переведённого названия.
    /// Порядок и точный ref каждого первого вхождения совпадают с сохранённым списком.
    static func recommendationSource(shelf: String, refs: [String]) -> String? {
        var seen = Set<String>()
        let ordered = refs.filter { !$0.isEmpty && seen.insert($0).inserted }
        guard !ordered.isEmpty else { return nil }
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.withoutEscapingSlashes]
        guard let bytes = try? encoder.encode(ordered) else { return nil }
        let digest = SHA256.hash(data: bytes).map { String(format: "%02x", $0) }.joined()
        return "sonar:reco/v1/\(shelf)/\(digest)"
    }

    /// Больше треков в сохранённую очередь не берём.
    static let queueMax = 1000

    private static func norm(_ s: String) -> String {
        s.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    }

    /// Название с хвостом: длинное начало обрезается так, чтобы хвост влез целиком.
    private static func withTail(_ name: String, _ tail: String, max: Int) -> String {
        let room = Swift.max(0, max - tail.unicodeScalars.count)
        var head = String(String.UnicodeScalarView(name.trimmingCharacters(in: .whitespacesAndNewlines).unicodeScalars.prefix(room)))
        while head.last?.isWhitespace == true { head.removeLast() }
        return head + tail
    }

    /// «Ночь (копия)», занято — «Ночь (копия 2)», «(копия 3)»… Без учёта регистра и пробелов по краям. Копия копии не
    /// обрастает хвостами: «Ночь (копия)» → «Ночь (копия 2)». Предел — `PlaylistMath.maxName` (100), как `NAME_MAX` ПК.
    static func copyName(_ name: String, taken: [String], word: String = "копия", max: Int = PlaylistMath.maxName) -> String {
        let busy = Set(taken.map(norm))
        var name = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let tail = " \\(" + NSRegularExpression.escapedPattern(for: word) + "( \\d+)?\\)$"
        if let range = name.range(of: tail, options: [.regularExpression, .caseInsensitive]) { name.removeSubrange(range) }
        var n = 1
        while true {
            let candidate = withTail(name, n == 1 ? " (\(word))" : " (\(word) \(n))", max: max)
            if !busy.contains(norm(candidate)) { return candidate }
            n += 1
        }
    }

    /// Свободное имя без слова «копия»: «Очередь · 1 дек», занято — «… (2)», «(3)»…
    static func freeName(_ name: String, taken: [String], max: Int = PlaylistMath.maxName) -> String {
        let busy = Set(taken.map(norm))
        var n = 1
        while true {
            let candidate = withTail(name, n == 1 ? "" : " (\(n))", max: max)
            if !busy.contains(norm(candidate)) { return candidate }
            n += 1
        }
    }

    /// Что сохранить из очереди: в порядке игры, один трек два раза подряд — один раз, не больше `max`.
    static func queueTracks<T>(_ tracks: [T], order: [Int], ref: (T) -> String, max: Int = queueMax) -> [T] {
        var out: [T] = []
        for i in order where tracks.indices.contains(i) {
            let t = tracks[i]
            if let last = out.last, ref(last) == ref(t) { continue }
            out.append(t)
            if out.count >= max { break }
        }
        return out
    }

    /// Откуда очередь — первая часть имени.
    enum Origin: Equatable {
        case wave
        case mix(String)
        case queue
    }

    static func origin(context: String?, title: String?) -> Origin {
        if context == "wave" { return .wave }
        let clean = title?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if context?.hasPrefix("mix:") == true, !clean.isEmpty { return .mix(clean) }
        return .queue
    }

    /// «<откуда> · 1 дек»: день и короткий месяц на языке интерфейса, без точки сокращения в конце.
    static func queueName(_ origin: String, date: Date, locale: Locale) -> String {
        let f = DateFormatter()
        f.locale = locale
        f.setLocalizedDateFormatFromTemplate("dMMM")
        var day = f.string(from: date)
        if day.hasSuffix(".") { day.removeLast() }
        return "\(origin) · \(day)"
    }
}
