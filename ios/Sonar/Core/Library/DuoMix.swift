import Foundation

/// «Микс на двоих» (docs/PACK_2.md §11): 50 треков, которые подойдут мне и другу; меняется раз в сутки.
/// Порт ПК `windows/src/lib/duo-mix.ts` байт в байт — **правила менять в обоих местах**, общий пример
/// `windows/src/lib/duo-mix.fixture.json` (тест `DuoMixTests`). Порядок долей: общее у обоих → поочерёдно «его, но
/// в моём вкусе» и «моё, но в его вкусе» → немного соседей по карте → добивка остатком. «Никогда» — мимо, от одного
/// исполнителя — не больше четырёх. Сид — дата + пара ников по алфавиту: при одинаковых входах порядок один у обоих.
struct DuoTrack: Codable, Hashable, Sendable {
    var ref: String
    var title: String
    var artist: String
    var coverURL: String?
    var durationMs: Int

    enum CodingKeys: String, CodingKey {
        case ref, title, artist
        case coverURL = "cover_url"
        case durationMs = "duration_ms"
    }

    init(ref: String, title: String, artist: String, coverURL: String?, durationMs: Int) {
        self.ref = ref
        self.title = title
        self.artist = artist
        self.coverURL = coverURL
        self.durationMs = durationMs
    }

    init(_ track: Track) {
        self.init(ref: track.ref, title: track.title, artist: track.artist, coverURL: track.coverURL, durationMs: track.durationMs)
    }

    var track: Track {
        Track(ref: ref, title: title, artist: artist, artists: [], album: nil, durationMs: durationMs, coverURL: coverURL,
              url: nil, explicit: false, available: true)
    }
}

struct DuoInput: Sendable {
    /// День `YYYY-MM-DD` по местному времени.
    var day: String
    var me: String
    var friend: String
    var mine: [DuoTrack]
    var theirs: [DuoTrack]
    var theirArtists: [String]
    /// Исполнитель → соседи по карте (имена).
    var near: [String: [String]]
    /// Треки соседей из моей медиатеки.
    var extra: [DuoTrack]
    /// Имена с «Никогда».
    var never: [String]
}

enum DuoMix {
    static let size = 50
    static let nearMax = 8
    static let perArtist = 4

    /// Ключ имени: буквы и цифры в нижнем регистре (как `\p{L}\p{N}` на ПК).
    static func key(_ name: String) -> String {
        var out = String.UnicodeScalarView()
        for s in name.lowercased().unicodeScalars where isLetterOrNumber(s) { out.append(s) }
        return String(out)
    }

    private static func isLetterOrNumber(_ s: Unicode.Scalar) -> Bool {
        switch s.properties.generalCategory {
        case .uppercaseLetter, .lowercaseLetter, .titlecaseLetter, .modifierLetter, .otherLetter,
             .decimalNumber, .letterNumber, .otherNumber: true
        default: false
        }
    }

    /// Сравнение строк как в JS (`<` по единицам UTF-16).
    static func jsLess(_ a: String, _ b: String) -> Bool {
        a.utf16.lexicographicallyPrecedes(b.utf16)
    }

    static func seed(day: String, _ a: String, _ b: String) -> String {
        let pair = [a.lowercased(), b.lowercased()].sorted(by: jsLess)
        return "\(day)|\(pair[0])|\(pair[1])"
    }

    /// FNV-1a 32 по UTF-8.
    static func fnv1a(_ s: String) -> UInt32 {
        var h: UInt32 = 0x811c9dc5
        for byte in s.utf8 {
            h ^= UInt32(byte)
            h = h &* 0x01000193
        }
        return h
    }

    /// mulberry32: числа в [0, 1).
    static func rng(_ seed: UInt32) -> () -> Double {
        var a = seed
        return {
            a = a &+ 0x6d2b79f5
            var t = a
            t = (t ^ (t >> 15)) &* (t | 1)
            t = t ^ (t &+ ((t ^ (t >> 7)) &* (t | 61)))
            return Double(t ^ (t >> 14)) / 4_294_967_296
        }
    }

    /// Без повторов ref (первый остаётся), сортировка по ref и тасовка Фишера — Йетса: от порядка входа не зависит.
    static func shuffled(_ list: [DuoTrack], _ next: () -> Double) -> [DuoTrack] {
        var seen = Set<String>()
        var out = list.filter { seen.insert($0.ref).inserted }.sorted { jsLess($0.ref, $1.ref) }
        var i = out.count - 1
        while i > 0 {
            let j = Int((next() * Double(i + 1)).rounded(.down))
            out.swapAt(i, j)
            i -= 1
        }
        return out
    }

    /// Ключи исполнителей и их соседей по карте.
    private static func taste(_ names: [String], near: [String: [String]]) -> Set<String> {
        var byKey: [String: [String]] = [:]
        for (name, list) in near { byKey[key(name), default: []].append(contentsOf: list) }
        var keys = Set<String>()
        for name in names {
            let k = key(name)
            guard !k.isEmpty else { continue }
            keys.insert(k)
            for m in byKey[k] ?? [] {
                let mk = key(m)
                if !mk.isEmpty { keys.insert(mk) }
            }
        }
        return keys
    }

    private static func interleave(_ a: [DuoTrack], _ b: [DuoTrack]) -> [DuoTrack] {
        var out: [DuoTrack] = []
        for i in 0..<max(a.count, b.count) {
            if i < a.count { out.append(a[i]) }
            if i < b.count { out.append(b[i]) }
        }
        return out
    }

    static func mix(_ input: DuoInput, size: Int = DuoMix.size) -> [DuoTrack] {
        let never = Set(input.never.map(key).filter { !$0.isEmpty })
        let ok = { (t: DuoTrack) in !t.ref.isEmpty && !never.contains(key(t.artist)) }
        let mine = input.mine.filter(ok)
        let theirs = input.theirs.filter(ok)
        let extra = input.extra.filter(ok)

        let theirNames = theirs.map(\.artist) + input.theirArtists
        let myArt = Set(mine.map { key($0.artist) })
        let theirArt = Set(theirNames.map(key).filter { !$0.isEmpty })
        let myTaste = taste(mine.map(\.artist), near: input.near)
        let theirTaste = taste(theirNames, near: input.near)
        let mineRefs = Set(mine.map(\.ref))
        let theirRefs = Set(theirs.map(\.ref))

        let both = { (t: DuoTrack) -> Bool in
            let k = key(t.artist)
            return (mineRefs.contains(t.ref) && theirRefs.contains(t.ref)) || (myArt.contains(k) && theirArt.contains(k))
        }
        let inTaste = { (set: Set<String>) in { (t: DuoTrack) in !both(t) && set.contains(key(t.artist)) } }
        let next = rng(fnv1a(seed(day: input.day, input.me, input.friend)))
        let common = shuffled((mine + theirs).filter(both), next)
        let theirsMine = shuffled(theirs.filter(inTaste(myTaste)), next)
        let mineTheirs = shuffled(mine.filter(inTaste(theirTaste)), next)
        let near = shuffled(extra.filter { myTaste.contains(key($0.artist)) || theirTaste.contains(key($0.artist)) }, next)
        let rest = shuffled(theirs + mine + extra, next)

        var out: [DuoTrack] = []
        var seen = Set<String>()
        var counts: [String: Int] = [:]
        func take(_ list: [DuoTrack], _ limit: Int) {
            var taken = 0
            for t in list {
                if out.count >= size || taken >= limit { return }
                let k = key(t.artist)
                let n = counts[k] ?? 0
                if seen.contains(t.ref) || n >= perArtist { continue }
                seen.insert(t.ref)
                counts[k] = n + 1
                out.append(t)
                taken += 1
            }
        }
        take(common, size)
        take(interleave(theirsMine, mineTheirs), size)
        take(near, nearMax)
        take(rest, size)
        return out
    }
}
