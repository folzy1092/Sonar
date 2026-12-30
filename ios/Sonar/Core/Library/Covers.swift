import Foundation

/// Обложки для коллажа без повторов (docs/POLISH_PROMPT.md п. 1). Зеркало ПК — `windows/src/lib/covers.ts`
/// и `src-tauri/src/store/covers.rs`; Android — `core/library/Covers.kt`. Менять во всех местах.
///
/// Повтор — тот же альбом, тот же адрес картинки после нормализации (без размера, схемы и `?…`) или, у
/// трека без альбома, тот же исполнитель + адрес. Идём по порядку и останавливаемся на четвёртой разной —
/// порядок стабильный. Итог: 4 разные → сетка 2×2; 1–3 → одна первая обложка; 0 → пусто (значок).
/// Сравнение по пикселям (perceptual hash) — потом, если повторы всё ещё будут видны.
enum Covers {
    /// Сколько обложек в сетке коллажа.
    static let collageSize = 4

    private static let sizePatterns: [(NSRegularExpression, String)] = [
        (#"-(t\d+x\d+|large|crop|original|small|tiny|badge|mini|medium)(\.\w+)$"#, "$2"),
        (#"/(%%|m?\d+x\d+)$"#, ""),
        (#"=(w\d+-h\d+|s\d+)[^/]*$"#, ""),
    ].map { pattern, template in
        // swiftlint:disable:next force_try
        (try! NSRegularExpression(pattern: pattern, options: [.caseInsensitive]), template)
    }

    /// Адрес обложки без схемы, `?…`, `#…` и размера (SoundCloud, Яндекс, YouTube).
    static func key(_ url: String) -> String {
        var u = url.trimmingCharacters(in: .whitespaces)
        if let range = u.range(of: "://") {
            u = String(u[range.upperBound...])
        } else if u.hasPrefix("//") {
            u = String(u.dropFirst(2))
        }
        if let cut = u.firstIndex(where: { $0 == "?" || $0 == "#" }) {
            u = String(u[..<cut])
        }
        for (regex, template) in sizePatterns {
            let range = NSRange(u.startIndex..., in: u)
            u = regex.stringByReplacingMatches(in: u, range: range, withTemplate: template)
        }
        return u.lowercased()
    }

    /// До `limit` разных обложек по порядку списка.
    static func distinct(_ tracks: [Track], limit: Int = collageSize) -> [String] {
        var seen = Set<String>()
        var out: [String] = []
        for track in tracks {
            if out.count >= limit { break }
            guard let url = track.coverURL, !url.isEmpty else { continue }
            let urlKey = key(url)
            let keys: [String]
            if let album = track.album?.ref, !album.isEmpty {
                keys = ["u:\(urlKey)", "a:\(album)"]
            } else {
                let artist = track.artist.trimmingCharacters(in: .whitespaces).lowercased()
                keys = ["u:\(urlKey)", "p:\(artist)|\(urlKey)"]
            }
            if keys.contains(where: seen.contains) { continue }
            seen.formUnion(keys)
            out.append(url)
        }
        return out
    }

    /// Коллажи соседних полок Главной: сначала свои обложки, чьи ref, альбом
    /// и нормализованный адрес еще не показаны. Размер коллажа сохраняем
    /// (4 или 1); оставшиеся места добираем из той же полки, если нужно.
    /// Треки, порядок и причины рекомендаций остаются без изменений.
    static func shelfCollages(_ rows: [[Track]]) -> [[String]] {
        var used = Set<String>()
        return rows.map { tracks in
            var local = Set<String>()
            var candidates: [(url: String, keys: [String])] = []
            for track in tracks {
                guard let url = track.coverURL, !url.isEmpty else { continue }
                var keys = ["u:\(key(url))"]
                if let album = track.album?.ref, !album.isEmpty { keys.append("a:\(album)") }
                guard !keys.contains(where: local.contains) else { continue }
                local.formUnion(keys)
                if !track.ref.isEmpty { keys.append("r:\(track.ref)") }
                candidates.append((url, keys))
            }
            guard !candidates.isEmpty else { return [] }
            let count = candidates.count >= collageSize ? collageSize : 1
            var seen = used
            var picked: [Int] = []
            for i in candidates.indices where picked.count < count {
                let identity = candidates[i].keys
                guard !identity.contains(where: seen.contains) else { continue }
                picked.append(i)
                seen.formUnion(identity)
            }
            // Сохраняем 2x2 при наличии четырех своих разных обложек,
            // даже если часть уже показана в соседней полке.
            for i in candidates.indices where picked.count < count && !picked.contains(i) { picked.append(i) }
            for i in picked { used.formUnion(candidates[i].keys) }
            return picked.map { candidates[$0].url }
        }
    }

    /// Что рисовать: 4 разные — сетка, иначе одна первая обложка, или пусто.
    static func collage(_ tracks: [Track]) -> [String] {
        let covers = distinct(tracks)
        return covers.count >= collageSize ? covers : Array(covers.prefix(1))
    }
}
