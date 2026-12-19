import Foundation

/// Повторы исполнителей в волне (docs/WAVE_ARTIST_REPEATS.md) — порт `windows/src-tauri/src/wave_repeats.rs`.
/// **Менять во всех местах:** ПК `wave_repeats.rs`, Android `playback/wave/WaveRepeats.kt`; общий набор примеров —
/// `docs/fixtures/wave-repeats.tsv`.
///
/// Лимиты разнообразия раньше смотрели только на главного артиста, и один исполнитель проходил в 7 из 10 треков — то
/// соавтором, то фитом, то в названии перезалива. Здесь — ключи повторов трека и окно по выданным трекам. Вкус,
/// «Никогда», пауза и лимит сессии остаются по `artistKey` — этот файл их не трогает.
///
/// Правило обычной волны: в любом окне из `window` треков один исполнитель — не больше `cap` раз, между появлениями —
/// не меньше `gap` других треков. Не хватает кандидатов — сначала ослабляется интервал, потом лимит. Артист волны по
/// треку — вне правила.
enum WaveRepeats {
    static let window = 10
    static let cap = 2
    static let gap = 3

    /// Явный фит в имени исполнителя: «Другой feat. OBLADAET», «A при участии B».
    private static let featName = Pattern(#"(?i)\s+(?:feat\.?|ft\.?|featuring|при\s+участии)\s+"#)
    /// Фит в скобках названия: «Трек (feat. OBLADAET)».
    private static let featBracket = Pattern(#"(?i)[(\[]\s*(?:feat\.?|ft\.?|featuring|при\s+участии)\s+([^()\[\]]+?)\s*[)\]]"#)
    /// Фит в названии без скобок — только с точкой или полным словом: «Трек feat. OBLADAET».
    private static let featTail = Pattern(#"(?i)\s(?:feat\.|ft\.|featuring|при\s+участии)\s+(.+?)\s*(?:$|[(\[]|\s[-\x{2013}\x{2014}]\s)"#)
    private static let trimSet = CharacterSet.whitespacesAndNewlines.union(CharacterSet(charactersIn: ",&"))

    /// Ключи трека. `strong` — исполнитель точно есть в треке; `weak` — часть составного имени («kill me, obladaet» →
    /// «obladaet»): совпадает только с чужим `strong`, так «Tyler, The Creator» не дробится, а неизвестные не склеиваются.
    struct Keys: Equatable, Sendable {
        var strong: [String] = []
        var weak: [String] = []

        static let none = Keys()

        /// Все ключи строкой для тестов: слабые — с `~`.
        var flat: [String] { strong + weak.map { "~" + $0 } }
        var all: Set<String> { Set(strong + weak) }
    }

    /// Насколько кандидат нарушает правило: `level` 0 — соблюдено, 1 — только интервал, 2 — лимит окна; потом штраф.
    struct Cost: Comparable, Sendable {
        var level = 0
        var penalty = 0

        static func < (a: Cost, b: Cost) -> Bool { (a.level, a.penalty) < (b.level, b.penalty) }
    }

    /// Диагностика порции — только в памяти устройства, никуда не отправляется.
    struct Stats: Equatable, Sendable {
        var relaxedGap = 0
        var relaxedCap = 0
        /// Нехватка: в пуле не было кандидата без повтора.
        var short = 0
        /// Кандидат без повтора был, но его не пустили другие правила (стиль, лимит сессии, сид, …).
        var blocked = 0

        var relaxed: Bool { relaxedGap + relaxedCap > 0 }

        static func + (a: Stats, b: Stats) -> Stats {
            Stats(relaxedGap: a.relaxedGap + b.relaxedGap, relaxedCap: a.relaxedCap + b.relaxedCap,
                  short: a.short + b.short, blocked: a.blocked + b.blocked)
        }
    }

    private static func push(_ list: inout [String], _ name: String) {
        let key = TitleSplit.fold(name.trimmingCharacters(in: trimSet))
        if key.unicodeScalars.contains(where: TrackText.isAlphanumeric), !list.contains(key) { list.append(key) }
    }

    static func keys(reference: String, artist: String, artists: [String], title: String) -> Keys {
        var names = artists.filter { !$0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
        if names.isEmpty { names.append(artist) }
        else { names.append(contentsOf: featName.split(artist).dropFirst()) }
        names += featBracket.captures(title)
        if let tail = featTail.firstCapture(title) { names.append(tail.value) }
        // перезалив SoundCloud / YouTube: настоящий артист из «АРТИСТ - ТРЕК» — по правилам показа и поиска текста
        if reference.hasPrefix("sc:") || reference.hasPrefix("yt:") {
            let real = TitleSplit.searchPair(artist: artist, title: title).artist
            if !real.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, TitleSplit.fold(real) != TitleSplit.fold(artist) {
                names.append(real)
            }
        }
        var strong: [String] = []
        for name in names {
            for part in featName.split(name) { push(&strong, part) }
        }
        var weak: [String] = []
        for name in strong {
            // те же разделители, что `TrackText.firstArtist` и Rust `title_split::MULTI_ARTIST`
            let parts = TrackText.artistSplit.split(name)
                .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
            guard parts.count > 1 else { continue }
            for p in parts {
                let k = TitleSplit.fold(p)
                if !strong.contains(k) { push(&weak, k) }
            }
        }
        return Keys(strong: strong, weak: weak)
    }

    static func keys(_ track: Track) -> Keys {
        keys(reference: track.ref, artist: track.artist, artists: track.artists.map(\.name), title: track.title)
    }

    private static func has(_ t: Keys, _ key: String) -> Bool { t.strong.contains(key) || t.weak.contains(key) }
    private static func sure(_ t: Keys, _ key: String) -> Bool { t.strong.contains(key) }

    /// Окно повторов: ключи выданных треков (старые первыми; хватает последних `window - 1`) и ключи вне правила
    /// (артист волны по треку). `on = false` — правило выключено (старое поведение, для сравнения «до»).
    struct Repeats: Sendable {
        let history: [Keys]
        let exempt: Set<String>
        let on: Bool

        init(history: [Keys] = [], exempt: Set<String> = [], on: Bool = true) {
            self.history = Array(history.suffix(WaveRepeats.window - 1))
            self.exempt = exempt
            self.on = on
        }

        /// Цена кандидата `cand` после истории и `chosen` (уже выбранных в этой порции, по порядку).
        func cost(_ chosen: [Keys], _ cand: Keys) -> Cost {
            guard on else { return Cost() }
            let recent = Array((history + chosen).suffix(WaveRepeats.window - 1))
            var hits = 0
            var nearest = Int.max
            for key in cand.strong + cand.weak where !exempt.contains(key) {
                // часть составного имени считается, только если в окне этот исполнитель есть точно
                if !WaveRepeats.sure(cand, key), !recent.contains(where: { WaveRepeats.sure($0, key) }) { continue }
                var count = 0
                for (i, t) in recent.enumerated() where WaveRepeats.has(t, key) {
                    count += 1
                    nearest = min(nearest, recent.count - i)
                }
                hits = max(hits, count)
            }
            let tooClose = nearest <= WaveRepeats.gap ? WaveRepeats.gap + 1 - nearest : 0
            let level = hits >= WaveRepeats.cap ? 2 : tooClose > 0 ? 1 : 0
            return Cost(level: level, penalty: (level == 2 ? hits * 4 : 0) + tooClose)
        }

        /// Чистый порядок по одному правилу: на место — кандидат с наименьшей ценой, при равной — выше по списку.
        func arrange(_ cands: [Keys], n: Int) -> [Int] {
            var out: [Int] = []
            while out.count < n {
                let chosen = out.map { cands[$0] }
                var best: (cost: Cost, index: Int)?
                for i in cands.indices where !out.contains(i) {
                    let c = cost(chosen, cands[i])
                    if best.map({ c < $0.cost }) ?? true { best = (c, i) }
                }
                guard let best else { break }
                out.append(best.index)
            }
            return out
        }

        /// Сколько мест порции пришлось ослабить и почему. `rest` — кандидаты пула, что не попали в порцию.
        func audit(_ out: [Keys], rest: [Keys]) -> Stats {
            var s = Stats()
            for i in out.indices {
                let before = Array(out[..<i])
                switch cost(before, out[i]).level {
                case 0: continue
                case 1: s.relaxedGap += 1
                default: s.relaxedCap += 1
                }
                if rest.contains(where: { cost(before, $0).level == 0 }) { s.blocked += 1 } else { s.short += 1 }
            }
            return s
        }
    }

    /// Нарушения правила в готовой последовательности начиная с места `from` — проверка порядка после перестановок.
    static func violations(_ seq: [Keys], exempt: Set<String>, from: Int = 0) -> Int {
        guard from < seq.count else { return 0 }
        return (from..<seq.count).filter { i in
            Repeats(history: Array(seq[..<i]), exempt: exempt).cost([], seq[i]).level > 0
        }.count
    }
}
