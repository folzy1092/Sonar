import Foundation

// Своя волна Sonar Mix (SPEC §3.7, docs/WAVE.md) — упрощённый порт Windows `wave.rs` + `my-wave.svelte.ts`.
// Android — playback/wave/, менять в обоих местах.
// Rotor Яндекса не используем: кандидаты — «похожие» SoundCloud и Яндекса от сидов (Любимые, недавно
// дослушанное, что зашло в этой сессии) и популярное 1–2 привычных артистов; три «забытых любимых»
// на места 2, 5, 8. Порция — 10 треков, догружается, когда до конца меньше трёх. Сигналы — оценка
// исхода (`Outcome.reward`): дослушанное и лайкнутое становится сидами, пропущенный артист теряет вес,
// два ранних пропуска артиста подряд — пауза до конца сессии, два ранних пропуска подряд — «Далее»
// пересобирается. 👎 не попадает никогда, артисты «Никогда» (`ArtistPrefs`) — тоже; «Чаще» / «Реже» — признак
// оценки с весом 2, как на ПК.
//
// Настроения — те же 9, что в Windows (`WAVE_MODES`, `wave.rs` `MODES` / `MOODS` / `mood_fit` / `weights`):
// «Обычное» — по лайкам; остальные — словарь настроения по тегам и названию плюс вкус. Сон и
// Концентрация — «функциональные»: словарь важнее вкуса, подбор строже; Популярное — по числу
// прослушиваний. «Незнакомое» убрано (2026-11-18): сохранённое `new` читается как «Обычное».
// Журнал выдач (`wave_events`) телефон пишет (`WaveEventLog`) и отдаёт в синк, но сам по нему пока не учится.
// Чего из Windows пока нет: профиль тегов, время суток, своя платформа, кэш похожих; вкус к артисту — без
// выборки Томпсона (шум даёт разброс).

/// Настроение Sonar Mix — долгое нажатие на поле точек Главной. Хранится в настройке `wave.mode`.
enum WaveMode: String, CaseIterable, Sendable, Identifiable {
    case own, fun, calm, sad, hard, night, sleep, popular, focus
    /// «Свежее» (docs/PACK_2.md §4): релизы за 30 дней, которых нет в прослушиваниях, — отбор по дате, не словарь.
    case fresh

    var id: String { rawValue }

    /// Из настройки: незнакомое значение (старое `new` — «Незнакомое») — «Обычное».
    static func stored(_ raw: String) -> WaveMode { WaveMode(rawValue: raw) ?? .own }

    /// Подпись (ключ перевода; у «Обычного» — с контекстом: в стиле то же слово значит другое).
    var title: String {
        switch self {
        case .own: "настроение::Обычное"
        case .fun: "Весёлое"
        case .calm: "Спокойное"
        case .sad: "Грустное"
        case .hard: "Жёсткое"
        case .night: "Ночное"
        case .sleep: "Сон"
        case .popular: "Популярное"
        case .focus: "Концентрация"
        case .fresh: "Новые релизы"
        }
    }

    /// Подпись без контекста перевода — для русских строк вроде «Спокойное · похож на …».
    var label: String { title.components(separatedBy: "::").last ?? title }

    var subtitle: String {
        switch self {
        case .own: "по твоим лайкам"
        case .fun: "поп, хаус, движ"
        case .calm: "чилл, лоу-фай, акустика"
        case .sad: "когда накрыло"
        case .hard: "фонк, рэйдж, рок"
        case .night: "синтвейв, трип-хоп, дип-хаус"
        case .sleep: "эмбиент, тихо, без слов"
        case .popular: "хиты и тренды"
        case .focus: "инструментал, лоу-фай, классика"
        case .fresh: "релизы за месяц, которых ты не слышал"
        }
    }

    /// Настроение (подбор по словарю `moods`); «Обычное» и «Свежее» — нет.
    var isMood: Bool { self != .own && self != .fresh }

    /// Сон и Концентрация — музыка под дело: словарь важнее вкуса, подбор строже (`is_functional`).
    var isFunctional: Bool { self == .sleep || self == .focus }

    /// Следующий по кругу.
    var next: WaveMode {
        let all = Self.allCases
        return all[(all.firstIndex(of: self)! + 1) % all.count]
    }
}

/// Веса признаков режима — `wave.rs` `weights` (без профиля тегов, времени суток и платформы).
struct WaveWeights: Sendable, Equatable {
    var affinity = 0.0
    var likedArtist = 0.0
    var known = 0.0
    var fresh = 0.0
    var votes = 0.6
    var rank = 0.5
    var fromSession = 0.7
    var sessionSkipped = -0.9
    var trackSkips = -1.2
    var mood = 0.0
    var skipRate = 0.0
    var popularity = 0.0

    static func of(_ mode: WaveMode) -> WaveWeights {
        var w = WaveWeights()
        switch mode {
        case .popular:
            w.mood = 0.8
            w.popularity = 2.2
            w.likedArtist = 0.8
            w.known = 0.3
            w.affinity = 0.4
        case .sleep, .focus:
            w.mood = 2.2
            w.likedArtist = 0.5
            w.known = 0.2
            w.affinity = 0.3
        case .fun, .calm, .sad, .hard, .night:
            w.mood = 1.5
            w.likedArtist = 1
            w.known = 0.4
            w.affinity = 0.6
        case .own, .fresh:
            w.likedArtist = 2
            w.known = 0.8
            w.affinity = 1
        }
        return w
    }
}

/// Откуда кандидат: сколько сидов его предложили, как высоко, чей он.
struct WaveOrigin: Sendable {
    var votes: [String: Int] = [:]
    /// 1 — первый в списке похожих, ближе к 0 — ниже.
    var rank: [String: Double] = [:]
    /// Трек → сид, в чьём списке он стоял выше всего.
    var seedOf: [String: String] = [:]
    /// Предложены сидами из этой сессии («зашло»).
    var fromSession: Set<String> = []

    mutating func add(seed: String, list: [Track], live: Bool) {
        let count = Double(max(list.count, 1))
        for (i, track) in list.enumerated() {
            votes[track.ref, default: 0] += 1
            let r = 1 - Double(i) / count
            if r > (rank[track.ref] ?? -1) {
                rank[track.ref] = r
                seedOf[track.ref] = seed
            }
            if live { fromSession.insert(track.ref) }
        }
    }

    /// Популярное привычного артиста — без голосов сида.
    mutating func addArtist(_ artist: String, list: [Track]) {
        let count = Double(max(list.count, 1))
        for (i, track) in list.enumerated() where rank[track.ref] == nil {
            rank[track.ref] = 0.5 * (1 - Double(i) / count)
            seedOf[track.ref] = artist
        }
    }
}

/// Что нельзя ставить в порцию.
struct WaveFilter: Sendable {
    /// Слушали за 7 дней.
    var recent: Set<String> = []
    /// 👎.
    var banned: Set<String> = []
    /// Уже выданы в этой сессии.
    var exclude: Set<String> = []
    /// Артисты на паузе (два ранних пропуска подряд).
    var pausedArtists: Set<String> = []
    /// Сколько треков незнакомых артистов пускать в порцию; nil — без лимита.
    var maxUnknown: Int?
    var discovery: WaveDiscovery?
    var fresh: Set<String> = []
    var forgotten: Set<String> = []
    var evidence: [String: Int]?
    /// Трек SoundCloud незнакомого артиста с меньшим числом прослушиваний не берём (случайные заливы).
    var minPlaysUnknown = 0
    /// Артисты «Никогда» (экран «Вкус»): ни их треков, ни соавторских — даже в ослабленном проходе.
    var neverArtists: Set<String> = []

    var service: Service?

    var exclusions: WaveArtistRule { WaveArtistRule(neverArtists) }

    func excludes(_ track: Track, rule: WaveArtistRule) -> Bool {
        (service != nil && track.service != service) || rule.excludes(track)
    }
}

/// Серия ранних пропусков (`skip-series.ts`): две подряд — «Далее» подобрано не под настроение.
struct SkipSeries: Sendable {
    static let length = 2
    static let cooldown: TimeInterval = 60

    private var run = 0
    private var lastAt = Date.distantPast

    /// true — пора пересобрать «Далее». Ранний — ручной пропуск с оценкой ≤ −1 (ранний или 👎).
    mutating func push(_ reward: Double, skipped: Bool, now: Date) -> Bool {
        guard skipped, reward <= -1 else {
            run = 0
            return false
        }
        run += 1
        guard run >= Self.length, now.timeIntervalSince(lastAt) >= Self.cooldown else { return false }
        run = 0
        lastAt = now
        return true
    }

    mutating func reset() {
        run = 0
        lastAt = .distantPast
    }
}

/// Состояние одной сессии волны: что выдано, кто на паузе, что зашло и что нет.
struct WaveSession: Sendable {
    /// «Волна по треку» — стиль держится всю сессию.
    var seed: Track?
    var mode: WaveMode = .own
    var served: Set<String> = []
    /// Главные артисты выданных треков по порядку.
    var servedArtists: [String] = []
    var paused: Set<String> = []
    var skipRun: [String: Int] = [:]
    /// Зашедшие (оценка ≥ +1), новые в конце — сиды следующих порций.
    var good: [Track] = []
    /// Артисты, пропущенные в сессии (до следующего плюса).
    var skippedArtists: Set<String> = []
    var series = SkipSeries()
    /// Ключи повторов исполнителей выданных треков по порядку выдачи (`WaveRepeats`): один трек — одна группа, в том
    /// числе уже стоящие в очереди; через границы порций. Хватает хвоста окна.
    var repeatHistory: [(ref: String, keys: WaveRepeats.Keys)] = []

    /// Сколько выданных треков помнит история повторов: окно плюс запас на возвраты из «Далее».
    private static let historyKeep = 64

    var servedCount: [String: Int] {
        servedArtists.reduce(into: [:]) { $0[$1, default: 0] += 1 }
    }

    mutating func serve(_ track: Track) {
        served.insert(track.ref)
        servedArtists.append(track.artistKey)
        // один и тот же трек — одна группа: повторная выдача окно не сдвигает
        if !repeatHistory.contains(where: { $0.ref == track.ref }) {
            repeatHistory.append((track.ref, WaveRepeats.keys(track)))
            if repeatHistory.count > Self.historyKeep { repeatHistory.removeFirst(repeatHistory.count - Self.historyKeep) }
        }
    }

    /// Трек так и не прозвучал (пересборка «Далее») — вернуть в пул.
    mutating func unserve(_ track: Track) {
        served.remove(track.ref)
        if let i = servedArtists.lastIndex(of: track.artistKey) { servedArtists.remove(at: i) }
        repeatHistory.removeAll { $0.ref == track.ref }
    }

    /// Окно повторов для следующей порции. Волна по треку: исполнители сида — её смысл, правило к ним не применяется.
    func repeats() -> WaveRepeats.Repeats {
        WaveRepeats.Repeats(history: repeatHistory.map { $0.keys }, exempt: seed.map { WaveRepeats.keys($0).all } ?? [])
    }

    /// Исход трека волны. Вернёт true, если пора пересобрать «Далее».
    mutating func ended(_ track: Track, reward: Double, manualSkip: Bool, now: Date) -> Bool {
        let artist = track.artistKey
        if reward < 0 { skippedArtists.insert(artist) }
        if reward == -1 {
            let n = (skipRun[artist] ?? 0) + 1
            skipRun[artist] = n
            if n >= 2 { paused.insert(artist) }
        } else {
            skipRun[artist] = nil
        }
        if reward >= 1 {
            skippedArtists.remove(artist)
            good.removeAll { $0.ref == track.ref }
            good.append(track)
        }
        return series.push(reward, skipped: manualSkip, now: now)
    }
}

/// Чистая часть волны: сиды, оценка, отбор порции. Без сети и состояния — тесты гоняют на Linux.
enum WaveMath {
    static func starterSlots(_ played: Int) -> Int { (4 * (20 - min(20, max(0, played))) + 19) / 20 }

    static func starterPool(_ rows: [[Track]], limit: Int, excluded: Set<String>, never: Set<String>) -> [Track] {
        var seen = excluded
        let exclusions = WaveArtistRule(never)
        var tracks: [Track] = []
        for i in 0..<(rows.map(\.count).max() ?? 0) {
            for row in rows where i < row.count && tracks.count < limit {
                let t = row[i]
                if t.available, !exclusions.excludes(t), seen.insert(t.ref).inserted { tracks.append(t) }
            }
        }
        return tracks
    }

    static let portion = 10
    /// Не больше стольких треков артиста за сессию.
    static let sessionArtistCap = 4
    /// Не больше стольких треков порции от одного сида (мягкий лимит).
    static let seedCap = 4
    /// Похожих от каждого сида: «Обычное» — 25, остальным — 35 (есть из чего выбрать подходящее).
    static func similarLimit(_ mode: WaveMode) -> Int { mode == .own ? 25 : 35 }

    /// Настроения — группы тегов MIREX плюс жанры, что обычно туда ложатся (`wave.rs` `MOODS` 1:1).
    static let moods: [(mode: WaveMode, words: [String])] = [
        (.hard, [
            "phonk", "drift", "hardstyle", "hardcore", "drill", "trap", "rage", "metal", "rock", "punk", "dubstep", "dnb",
            "drum & bass", "drum and bass", "breakcore", "jersey", "hard", "aggressive", "brazilian", "funk", "techno", "industrial",
            "rusrap", "hip-hop", "hiphop", "rap", "energetic", "workout", "gym", "intense", "angry", "энерг",
        ]),
        (.calm, [
            "lofi", "lo-fi", "chill", "ambient", "acoustic", "piano", "jazz", "calm", "relax", "classical", "instrumental",
            "soul", "r&b", "rnb", "downtempo", "bossa", "folk", "mellow", "soothing", "serene", "lounge", "спокой",
        ]),
        (.sad, [
            "sad", "emo", "depress", "melanchol", "slowed", "reverb", "heartbreak", "lonely", "cry", "alone", "grief", "tears",
            "cloud rap", "cloudrap", "dark", "gloomy", "sorrow", "sadcore", "грус", "одинок", "слёз", "слез", "печал", "тоск",
            "меланхол",
        ]),
        (.fun, [
            "pop", "dance", "house", "disco", "party", "happy", "summer", "hyperpop", "electro", "edm", "club", "remix",
            "sped up", "nightcore", "funk", "k-pop", "kpop", "upbeat", "feel good", "sunny", "cheerful", "latin", "весел",
            "радост", "лето",
        ]),
        (.night, [
            "night", "midnight", "nocturn", "darkwave", "synthwave", "retrowave", "outrun", "vaporwave", "witch house",
            "trip-hop", "trip hop", "triphop", "deep house", "after hours", "afterhours", "city pop", "noir", "neo-soul",
            "neo soul", "dark", "ночь", "ночн", "полноч",
        ]),
        (.sleep, [
            "sleep", "lullaby", "ambient", "drone", "meditat", "new age", "white noise", "rain sounds", "nature sounds",
            "dreamy", "dream pop", "healing", "432hz", "soft piano", "сон", "колыбел", "засып", "медитац",
        ]),
        (.popular, [
            "hits", "chart", "top 40", "top 50", "top 100", "viral", "tiktok", "trending", "mainstream", "billboard", "хиты",
            "чарт", "тренд",
        ]),
        (.focus, [
            "focus", "study", "concentrat", "instrumental", "lofi", "lo-fi", "chillhop", "jazzhop", "classical", "piano",
            "post-rock", "post rock", "minimal", "soundtrack", "score", "beats to", "coding", "фокус", "концентрац", "учёб",
            "учеб",
        ]),
    ]

    /// Популярность трека по числу прослушиваний (`popularity`): 1 тыс. и меньше — 0, 10 млн и больше — 1
    /// (логарифм). Число неизвестно (у Яндекса его нет) — 0, а не «непопулярен».
    static func popularity(_ track: Track) -> Double {
        guard let plays = track.plays else { return 0 }
        return min(max((log10(Double(plays) + 1) - 3) / 4, 0), 1)
    }

    /// Насколько трек подходит настроению (`mood_fit`): совпал по жанру / тегам / названию — плюс
    /// (1.6…2.2), похож на другое настроение — −0.8, ничего не известно — 0. Не настроение — 0.
    static func moodFit(_ mode: WaveMode, _ track: Track) -> Double {
        guard mode.isMood else { return 0 }
        let text = "\((track.tags ?? "").lowercased()) \(track.title.lowercased())"
        var own = 0
        var other = 0
        for (m, words) in moods {
            let n = words.filter { text.contains($0) }.count
            if m == mode { own = n } else { other = max(other, n) }
        }
        if own > 0 { return 1.6 + 0.3 * Double(min(own, 3) - 1) - (other > own ? 0.4 : 0) }
        return other > 0 ? -0.8 : 0
    }

    /// Настроение с учётом своих тегов (`wave.rs` `mood_score`): у трека есть свой тег — подошёл настроению
    /// `TrackMoods.ownFit` (выше любого жанра), не подошёл — `TrackMoods.ownMiss`; тегов нет — по жанру (`moodFit`).
    static func moodScore(_ mode: WaveMode, _ track: Track, own: [String: [String]]) -> Double {
        guard mode.isMood else { return 0 }
        if let tags = own[track.ref], !tags.isEmpty {
            return tags.contains { TrackMoods.fits($0, mode.rawValue) } ? TrackMoods.ownFit : TrackMoods.ownMiss
        }
        return moodFit(mode, track)
    }

    /// Треки со своим тегом под настроение (`own_mood_refs`), кроме слушанных недавно: их добавляют к Любимым
    /// в пул «забытых любимых». Порядок — по ref, чтобы не зависеть от словаря.
    static func ownMoodRefs(_ own: [String: [String]], mode: WaveMode, recent: Set<String>) -> [String] {
        guard mode.isMood else { return [] }
        return own.filter { ref, tags in !recent.contains(ref) && tags.contains { TrackMoods.fits($0, mode.rawValue) } }
            .keys.sorted()
    }

    /// Знакомое и новое по режиму (`familiarity`): сколько незнакомых артистов пустить в порцию из n и
    /// порог прослушиваний SoundCloud для незнакомых. «Обычное» — до 30 %, настроения — до 40 %, волна по
    /// треку — до 50 %, «Популярное» — до 60 % (хиты чужих артистов — его суть) и только заметные треки.
    static func familiarity(_ mode: WaveMode, bySeed: Bool, n: Int = portion) -> (maxUnknown: Int?, minPlays: Int) {
        let share = { (k: Double) in Int((Double(n) * k).rounded()) }
        if bySeed { return (share(0.5), 300) }
        switch mode {
        case .own: return (share(0.3), 1000)
        case .popular: return (share(0.6), 50000)
        // новинки соседей часто ещё без прослушиваний: ни доли, ни порога
        case .fresh: return (nil, 0)
        default: return (share(0.4), 1000)
        }
    }

    /// Сколько своих «забытых» лайков в порции (`liked_share`): «Обычное» — 3, настроение — 2, по треку — 0.
    static func likedShare(_ mode: WaveMode, bySeed: Bool) -> Int {
        if bySeed { return 0 }
        return mode == .own ? 3 : mode.isMood ? 2 : 0
    }

    // MARK: «Свежее» — порт `wave.rs` (`day_number`, `is_fresh`, `fresh_pool`), менять в обоих местах

    /// Релизы не старше стольких дней.
    static let freshDays = 30
    /// Свежих меньше — честная плашка «Свежего мало» и добор треками, которых нет в прослушиваниях.
    static let freshMin = 10

    /// Номер дня от 1970-01-01 по `YYYY-MM-DD` (время после даты не смотрим). Кривая строка — nil.
    static func dayNumber(_ ymd: String) -> Int? {
        let b = Array(ymd.utf8.prefix(10))
        guard b.count == 10, b[4] == UInt8(ascii: "-"), b[7] == UInt8(ascii: "-") else { return nil }
        func num(_ r: Range<Int>) -> Int? {
            guard b[r].allSatisfy({ $0 >= UInt8(ascii: "0") && $0 <= UInt8(ascii: "9") }) else { return nil }
            return b[r].reduce(0) { $0 * 10 + Int($1 - UInt8(ascii: "0")) }
        }
        guard var y = num(0 ..< 4), let m = num(5 ..< 7), let d = num(8 ..< 10), (1 ... 12).contains(m), (1 ... 31).contains(d) else {
            return nil
        }
        // Говард Хиннант, days_from_civil
        if m <= 2 { y -= 1 }
        let era = (y >= 0 ? y : y - 399) / 400
        let yoe = y - era * 400
        let doy = (153 * (m > 2 ? m - 3 : m + 9) + 2) / 5 + d - 1
        let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097 + doe - 719_468
    }

    /// Сегодняшний номер дня (UTC).
    static func today(_ now: Date) -> Int {
        Int((now.timeIntervalSince1970 / 86_400).rounded(.down))
    }

    /// Дата известна и не старше `freshDays` (на день вперёд — можно: часовые пояса сервисов).
    static func isFresh(_ released: String?, today: Int) -> Bool {
        guard let released, let day = dayNumber(released) else { return false }
        return (-1 ... freshDays).contains(today - day)
    }

    /// Кандидаты «Свежего»: дата свежая, трек ни разу не играл, без 👎 и «Никогда», доступен; один ref — один раз.
    static func freshPool(_ cands: [DatedTrack], today: Int, played: Set<String>, filter: WaveFilter) -> [Track] {
        var seen = Set<String>()
        let exclusions = filter.exclusions
        return cands.compactMap { c in
            let t = c.track
            guard isFresh(c.released, today: today), t.available, !played.contains(t.ref), !filter.banned.contains(t.ref),
                  !filter.excludes(t, rule: exclusions), seen.insert(t.ref).inserted else { return nil }
            return t
        }
    }

    /// Сиды порции (ref треков). Волна по треку — он и 2 последних зашедших; сессия уже идёт — 3
    /// последних зашедших + 2 свежих лайка + 1 старый («разведка»); начало — 5 из свежих лайков и
    /// дослушанного + 1 старый лайк; ничего нет — недавнее.
    static func seeds(seed: Track?, good: [Track], likes: [String], finished: [String], recent: [String],
                      mode: WaveMode = .own, random: () -> Double) -> [String] {
        if let seed {
            var out = [seed.ref]
            for track in good.reversed() where track.ref != seed.ref && out.count < 3 { out.append(track.ref) }
            return out
        }
        let fresh = Array(likes.prefix(15))
        let old = likes.count > 15 ? Array(likes[15 ..< min(likes.count, 300)]) : []
        let live = good.reversed().prefix(3).map(\.ref)
        if !live.isEmpty {
            var out = Array(live)
            out += sample(fresh.filter { !out.contains($0) }, 2, random: random)
            out += sample(old.filter { !out.contains($0) }, 1, random: random)
            return out
        }
        var pool = fresh
        for ref in finished.prefix(10) where !pool.contains(ref) { pool.append(ref) }
        if pool.isEmpty { pool = Array(recent.prefix(10)) }
        // настроение — больше сидов, чтобы было из чего выбрать подходящее
        var out = sample(pool, mode.isMood ? 8 : 5, random: random)
        out += sample(old.filter { !out.contains($0) }, 1, random: random)
        return out
    }

    /// Привычные артисты (ref): главные артисты свежих Любимых, потом недавнего — уникально.
    static func favoriteArtistRefs(liked: [Track], recent: [Track], limit: Int) -> [String] {
        var out: [String] = []
        for track in liked.prefix(300) + recent {
            guard out.count < limit else { break }
            if let ref = track.mainArtistRef, !out.contains(ref) { out.append(ref) }
        }
        return out
    }

    /// k случайных без повторов, порядок выборки.
    static func sample<T>(_ items: [T], _ k: Int, random: () -> Double) -> [T] {
        var rest = items
        var out: [T] = []
        while out.count < k, !rest.isEmpty {
            let i = min(rest.count - 1, Int(random() * Double(rest.count)))
            out.append(rest.remove(at: i))
        }
        return out
    }

    /// Оценка кандидата без шума: признаки × веса режима сессии (`wave.rs` `features` · `weights`).
    static func score(_ track: Track, taste: Taste, origin: WaveOrigin, session: WaveSession) -> Double {
        let w = WaveWeights.of(session.mode)
        let known = taste.isKnown(track) ? 1.0 : 0
        let liked = taste.likesArtist(track) ? 1.0 : 0
        let votes = Double(min(max((origin.votes[track.ref] ?? 1) - 1, 0), 3))
        let rank = origin.rank[track.ref] ?? 0
        let live = origin.fromSession.contains(track.ref) ? 1.0 : 0
        let skippedArtist = session.skippedArtists.contains(track.artistKey) ? 1.0 : 0
        let trackSkips = min(taste.trackSkips[track.ref] ?? 0, 2)
        let skipRate = track.artistKeys.map { key -> Double in
            let plays = taste.plays[key] ?? 0
            let skips = taste.skips[key] ?? 0
            return skips / (plays + skips + 1)
        }.min() ?? 0
        return w.affinity * taste.affinity(track) + w.likedArtist * liked + w.known * known + w.fresh * (1 - known)
            + w.votes * votes + w.rank * rank + w.fromSession * live + w.sessionSkipped * skippedArtist
            + w.trackSkips * trackSkips + w.mood * moodScore(session.mode, track, own: taste.ownMoods) + w.skipRate * skipRate
            + w.popularity * popularity(track) + ArtistPrefs.weight * taste.pref(track)
    }

    /// Порция из n: без дублей и фильтрованных, не два одинаковых артиста подряд (и не тот, что только
    /// что звучал, первым), ≤ 2 трека артиста в порции и ≤ 4 за сессию, ≤ 4 от одного сида (второй проход
    /// добирает без этого лимита). relaxed — разрешить слушанное за 7 дней. Поверх — повторы исполнителей (`rules`,
    /// по умолчанию окно сессии): сначала любой кандидат без повтора, потом ослабленный интервал, потом лимит окна.
    /// `onStats` — диагностика ослаблений.
    static func pick(_ candidates: [Track], taste: Taste, origin: WaveOrigin, session: WaveSession, filter: WaveFilter,
                     n: Int = portion, relaxed: Bool = false, noise: () -> Double,
                     onStats: ((WaveRepeats.Stats) -> Void)? = nil, rules: WaveRepeats.Repeats? = nil) -> [Track] {
        let served = session.servedCount
        var seen = Set<String>()
        let exclusions = filter.exclusions
        var pool = candidates.filter { track in
            let artist = track.artistKey
            return track.available && seen.insert(track.ref).inserted
                && !filter.banned.contains(track.ref) && !filter.exclude.contains(track.ref)
                && (filter.evidence == nil || filter.evidence?[track.ref] != nil)
                && (relaxed || !filter.recent.contains(track.ref))
                && !filter.pausedArtists.contains(artist) && !filter.excludes(track, rule: exclusions)
                && (served[artist] ?? 0) < sessionArtistCap
                && (filter.minPlaysUnknown == 0 || taste.isKnown(track) || (track.plays ?? Int.max) >= filter.minPlaysUnknown)
        }
        // настроение: подходящих хватает — неподходящие мимо совсем; Сон и Концентрация строже — только
        // подходящие словарю, если их на порцию с запасом
        if session.mode.isMood {
            let fit = { (t: Track) in moodScore(session.mode, t, own: taste.ownMoods) }
            let fits = pool.filter { fit($0) > 0 }.count
            if session.mode.isFunctional, fits >= n * 2 {
                pool.removeAll { fit($0) <= 0 }
            } else if fits >= n * 3 {
                pool.removeAll { fit($0) < 0 }
            }
        }
        let scored = pool.map { (score: score($0, taste: taste, origin: origin, session: session) + noise() * 0.3, track: $0) }
            .sorted { $0.score > $1.score }
            .map(\.track)

        let keys = scored.map { WaveRepeats.keys($0) }
        let window = rules ?? session.repeats()
        let order: [Int]
        if let discovery = filter.discovery {
            let ranked = scored.indices.map { i in
                let track = scored[i]
                return WaveDiscovery.Choice(reference: track.ref, artist: track.artistKey, seed: origin.seedOf[track.ref],
                                            known: taste.isKnown(track), fresh: filter.fresh.contains(track.ref),
                                            forgotten: filter.forgotten.contains(track.ref),
                                            evidence: filter.evidence?[track.ref] ?? 0, keys: keys[i])
            }
            order = discovery.order(ranked, count: n, served: served, tail: Set(session.servedArtists.suffix(3)),
                                    artistCap: 2, sessionCap: sessionArtistCap, seedCap: Self.seedCap, repeats: window)
        } else {
            order = arrange(scored, keys: keys, rules: window, taste: taste, origin: origin, session: session, filter: filter, n: n)
        }
        if let onStats {
            let taken = Set(order)
            onStats(window.audit(order.map { keys[$0] }, rest: keys.indices.filter { !taken.contains($0) }.map { keys[$0] }))
        }
        return order.map { scored[$0] }
    }

    /// Расстановка отсортированных кандидатов: лимиты артиста, сида и незнакомых; проходы — с лимитом сида, без него,
    /// потом с ослабленным интервалом повторов и с ослабленным лимитом окна. На место — наименьшая цена повтора, при
    /// равной — выше по рейтингу. Совпадает с `wave.rs` `arrange`.
    private static func arrange(_ scored: [Track], keys: [WaveRepeats.Keys], rules: WaveRepeats.Repeats, taste: Taste,
                                origin: WaveOrigin, session: WaveSession, filter: WaveFilter, n: Int) -> [Int] {
        let served = session.servedCount
        var out: [Int] = []
        var used = Array(repeating: false, count: scored.count)
        var perArtist: [String: Int] = [:]
        var perSeed: [String: Int] = [:]
        var unknown = 0
        let maxUnknown = filter.maxUnknown ?? Int.max
        let tail = Set(session.servedArtists.suffix(3))
        for (capSeeds, maxLevel) in [(true, 0), (false, 0), (false, 1), (false, 2)] {
            while out.count < n {
                let chosen = out.map { keys[$0] }
                let last = out.last.map { scored[$0].artistKey }
                var best: (cost: WaveRepeats.Cost, index: Int)?
                for (i, t) in scored.enumerated() where !used[i] {
                    let a = t.artistKey
                    let count = perArtist[a] ?? 0
                    let seedOK = !capSeeds || (origin.seedOf[t.ref].map { (perSeed[$0] ?? 0) < Self.seedCap } ?? true)
                    guard !(out.isEmpty && tail.contains(a)), unknown < maxUnknown || taste.isKnown(t), last != a,
                          count < 2, count + (served[a] ?? 0) < sessionArtistCap, seedOK
                    else { continue }
                    let cost = rules.cost(chosen, keys[i])
                    if cost.level <= maxLevel, best.map({ cost < $0.cost }) ?? true { best = (cost, i) }
                }
                guard let index = best?.index else { break }
                let t = scored[index]
                if !taste.isKnown(t) { unknown += 1 }
                perArtist[t.artistKey, default: 0] += 1
                if let s = origin.seedOf[t.ref] { perSeed[s, default: 0] += 1 }
                used[index] = true
                out.append(index)
            }
        }
        return out
    }

    /// Порция с запасными проходами (как `wave_portion`): знакомого не хватило на половину — без лимита
    /// незнакомых; меньше трёх — и со слушанным за неделю.
    static func portion(_ candidates: [Track], taste: Taste, origin: WaveOrigin, session: WaveSession, filter: WaveFilter,
                        n: Int = portion, noise: () -> Double, onStats: ((WaveRepeats.Stats) -> Void)? = nil) -> [Track] {
        // диагностика повторов — от того прохода, чья порция ушла в очередь
        var out = pickCounted(candidates, taste: taste, origin: origin, session: session, filter: filter, n: n, relaxed: false, noise: noise)
        if filter.discovery != nil {
            if out.tracks.count < min(n, 3), session.mode != .fresh {
                let retry = pickCounted(candidates, taste: taste, origin: origin, session: session, filter: filter, n: n,
                                        relaxed: true, noise: noise)
                if retry.tracks.count > out.tracks.count { out = retry }
            }
        } else {
            var open = filter
            open.maxUnknown = nil
            if out.tracks.count < n / 2, filter.maxUnknown != nil {
                out = pickCounted(candidates, taste: taste, origin: origin, session: session, filter: open, n: n, relaxed: false, noise: noise)
            }
            if out.tracks.count < 3 {
                out = pickCounted(candidates, taste: taste, origin: origin, session: session, filter: open, n: n, relaxed: true, noise: noise)
            }
        }
        onStats?(out.stats)
        return out.tracks
    }

    /// `pick` вместе с диагностикой повторов этого прохода.
    private static func pickCounted(_ candidates: [Track], taste: Taste, origin: WaveOrigin, session: WaveSession,
                                    filter: WaveFilter, n: Int, relaxed: Bool,
                                    noise: () -> Double) -> (tracks: [Track], stats: WaveRepeats.Stats) {
        var stats = WaveRepeats.Stats()
        let tracks = pick(candidates, taste: taste, origin: origin, session: session, filter: filter, n: n, relaxed: relaxed,
                          noise: noise, onStats: { stats = $0 })
        return (tracks, stats)
    }

    /// «Забытые любимые»: лайки, что не играли 30 дней, лучшие по вкусу, артисты не повторяются.
    static func pickLiked(_ liked: [Track], taste: Taste, session: WaveSession, filter: WaveFilter, playedMonth: Set<String>,
                          k: Int, noise: () -> Double) -> [Track] {
        guard k > 0 else { return [] }
        let served = session.servedCount
        let exclusions = filter.exclusions
        let scored = liked.filter { t in
            t.available && !filter.banned.contains(t.ref) && !filter.exclude.contains(t.ref) && !playedMonth.contains(t.ref)
                && (filter.evidence == nil || filter.evidence?[t.ref] != nil)
                && !filter.pausedArtists.contains(t.artistKey) && !filter.excludes(t, rule: exclusions) && (served[t.artistKey] ?? 0) < sessionArtistCap
                && (!session.mode.isMood || moodScore(session.mode, t, own: taste.ownMoods) > 0)
        }
        .map { (score: taste.affinity($0) - 0.6 * min(taste.trackSkips[$0.ref] ?? 0, 2) + noise() * 0.6, track: $0) }
        .sorted { $0.score > $1.score }
        var artists = Set<String>()
        return Array(scored.map(\.track).filter { artists.insert($0.artistKey).inserted }.prefix(k))
    }

    /// Свои лайки — на места 2, 5, 8 (первым всегда новое); рядом тот же артист — место дальше.
    static func insertLiked(_ portion: [Track], liked: [Track], n: Int = portion) -> [Track] {
        var out = portion
        let taken = Set(out.map(\.ref))
        for (slot, track) in zip([2, 5, 8], liked.filter { !taken.contains($0.ref) }) {
            let a = track.artistKey
            let fits = { (i: Int) -> Bool in
                i > 0 && i <= out.count
                    && out[i - 1].artistKey != a
                    && (i == out.count || out[i].artistKey != a)
                    && out.filter { $0.artistKey == a }.count < 2
            }
            if let i = (min(slot, out.count) ... out.count).first(where: fits) {
                out.insert(track, at: i)
            }
        }
        return Array(out.prefix(n))
    }
}

/// Волна на телефоне: сессия + подбор порций. Плеер (`PlaybackEngine`) зовёт `start`, `more` и `ended`.
@MainActor
final class MyWave {
    private let source: MusicSource
    private let library: LibraryStore
    private let history: PlayHistory
    private let random: () -> Double
    private(set) var session = WaveSession()
    /// Повторы исполнителей в последней порции: сколько мест пришлось ослабить, из них нехватка альтернатив (`short`)
    /// или их не пустили другие правила (`blocked`). Только в памяти — для отладки, никуда не отправляется.
    private(set) var repeatStats = WaveRepeats.Stats()
    /// «Почему этот трек» — ref → одна строка (`WaveReason`), для выданных в этой сессии.
    private(set) var reasons: [String: String] = [:]
    /// «Свежее»: новинки исполнителей держатся полчаса — не обходить всех на каждой порции.
    private var freshCache: (at: Date, list: [DatedTrack])?
    /// В последней порции «Свежего» есть добор не из новинок — плашку показать один раз за сессию.
    private(set) var unfamiliarShort = false
    private var freshShort = false
    private var freshNoted = false
    private var styleMemo = WaveStyle.Memo()
    var feedback = WaveFeedback()
    var sourceChoice: WaveSourceChoice?
    /// Журнал выдач для синка; nil — не пишем (тесты подбора).
    private let log: WaveEventLog?
    private var privacy = PrivateSession.shared.mark
    /// Сессия журнала: новая на каждый `start`.
    private(set) var sessionId = UUID().uuidString.lowercased()
    /// Обезличенная суточная сводка (`privacy.improve_mix`); nil — не пишем (подбор впрок, тесты).
    private let telemetry: TelemetryLive?
    private typealias ServedTrack = (track: Track, source: String, seedRef: String?)
    private struct ServedBatch {
        let count: Int
        let items: [ServedTrack]
    }
    /// Есть буфер только у ещё не применённого старта. Брошенная или пересланная на ПК очередь
    /// не попадает в локальные выдачи; для победившей порядок записей остаётся прежним.
    private var stagedServes: [ServedBatch]?

    init(source: MusicSource, library: LibraryStore, history: PlayHistory, log: WaveEventLog? = .shared,
         telemetry: TelemetryLive? = nil, random: @escaping () -> Double = { Double.random(in: 0 ..< 1) }) {
        self.source = source
        self.library = library
        self.history = history
        self.log = log
        self.telemetry = telemetry
        self.random = random
    }

    /// Подбор может изменить seed, причины и историю повторов ещё до ответа сервиса.
    /// Берём только кэш новинок; сессия играющей очереди продолжает жить сама по себе.
    func stagingStart() -> MyWave {
        let candidate = MyWave(source: source, library: library, history: history, log: log,
                               telemetry: telemetry, random: random)
        candidate.sourceChoice = sourceChoice
        candidate.freshCache = freshCache
        candidate.stagedServes = []
        return candidate
    }

    func commitStagedStart() {
        guard let batches = stagedServes else { return }
        stagedServes = nil
        for batch in batches { recordServed(batch.items, count: batch.count) }
    }

    private func recordServed(_ items: [ServedTrack], count: Int) {
        guard PrivateSession.shared.publicSince(privacy) else { return }
        if stagedServes != nil {
            stagedServes?.append(ServedBatch(count: count, items: items))
            return
        }
        if count > 0 { telemetry?.mixServed(mode: statMode, n: count) }
        log?.served(sessionId: sessionId, mode: session.mode.rawValue, items: items)
    }

    /// Режим для суточной сводки: «волна по треку» — своим режимом `seed`, иначе настроение.
    private var statMode: String {
        session.seed != nil ? "seed" : session.mode.rawValue
    }

    /// Новая сессия и первая порция. seed — «Волна по треку»: он играет первым; mode — режим волны.
    func start(seed: Track?, mode: WaveMode = .own) async throws -> [Track] {
        privacy = PrivateSession.shared.mark
        feedback = WaveFeedback()
        session = WaveSession(seed: seed, mode: mode)
        sessionId = UUID().uuidString.lowercased()
        reasons = [:]
        freshNoted = false
        stagedServes?.removeAll()
        var list = try await portion()
        if let seed {
            list.removeAll { $0.ref == seed.ref }
            list.insert(seed, at: 0)
            session.serve(seed)
            // сид играет первым — и в истории повторов он первый
            if let i = session.repeatHistory.firstIndex(where: { $0.ref == seed.ref }) {
                let entry = session.repeatHistory.remove(at: i)
                session.repeatHistory.insert(entry, at: 0)
            }
            recordServed([(seed, "seed", nil)], count: 1)
            reasons[seed.ref] = t("С него началась волна")
        }
        guard !list.isEmpty else { throw ServiceError(message: "Sonar Mix пока нечего предложить") }
        return list
    }

    /// Следующая порция в конец очереди.
    func more(ifCurrent: @MainActor () -> Bool = { true }) async throws -> [Track] {
        try await portion(ifCurrent: ifCurrent)
    }

    /// Исход трека волны. true — пора пересобрать «Далее».
    func ended(_ track: Track, reward: Double, manualSkip: Bool, listenedMs: Int = 0, now: Date = Date()) -> Bool {
        if PrivateSession.shared.publicSince(privacy) {
            log?.finish(sessionId: sessionId, ref: track.ref, reward: reward, listenedMs: listenedMs)
        }
        // исход, темп и тон из анализа сведения, если он есть в кэше; без названий и id. Жанра у трека нет — nil
        if let telemetry {
            let analysis = BlendAnalysisHub.shared.peek(track.ref)
            telemetry.mixEnded(DailySummary.TrackInput(
                mode: statMode, ref: track.ref, listenedMs: listenedMs, durationMs: track.durationMs, skipped: manualSkip,
                bpm: analysis?.bpm, key: analysis?.key, genre: nil
            ))
        }
        return session.ended(track, reward: reward, manualSkip: manualSkip, now: now)
    }

    /// «Свежего мало, добавил незнакомое»: true один раз за сессию, если в порции был добор.
    func takeFreshNote() -> Bool {
        guard freshShort, !freshNoted else { return false }
        freshNoted = true
        return true
    }

    /// Новинки исполнителей для «Свежего»: из кэша на полчаса или с сервисов.
    private func freshCandidates(liked: [Track]) async -> [DatedTrack] {
        // кэш — только непустой: моргнула сеть — не держим полчаса пустоту
        if let cache = freshCache, Date().timeIntervalSince(cache.at) < 30 * 60 { return cache.list }
        var artists = PlaylistStore.shared.artists.map(\.artist.ref)
        for ref in WaveMath.favoriteArtistRefs(liked: liked, recent: history.recommendationRecent, limit: MusicCore.releaseArtistLimit)
            where !artists.contains(ref) {
            artists.append(ref)
        }
        let list = await source.freshReleases(artists: artists)
        if !list.isEmpty { freshCache = (Date(), list) }
        return list
    }

    /// Выданные треки так и не прозвучали — вернуть в пул.
    func unserve(_ tracks: [Track]) {
        for track in tracks { session.unserve(track) }
        if PrivateSession.shared.publicSince(privacy), !tracks.isEmpty { telemetry?.mixServed(mode: statMode, n: -tracks.count) }
    }

    /// «Почему этот трек» для порции: от какого сида (трек или артист) волна его взяла.
    private func explain(_ out: [Track], origin: WaveOrigin, taste: Taste, liked: [Track], candidates: [Track], forgotten: [Track], starter: Set<String>) {
        var context = WaveReason.Context(seedOf: origin.seedOf, likes: Set(liked.map(\.ref)), forgotten: Set(forgotten.map(\.ref)),
                                         live: Set(session.good.map(\.ref)), waveSeed: session.seed?.ref, mode: session.mode)
        var pool: [Track] = candidates
        pool += history.recommendationRecent
        pool += liked
        pool += session.good
        if let seed = session.seed { pool.append(seed) }
        for track in pool {
            context.tracks[track.ref] = track
            for artist in track.artists where context.artistNames[artist.ref] == nil {
                context.artistNames[artist.ref] = artist.name
            }
        }
        for track in out {
            reasons[track.ref] = WaveReason.explanation(for: track, known: taste.isKnown(track), starter: starter, context)
        }
    }

    private func portion(ifCurrent: @MainActor () -> Bool = { true }) async throws -> [Track] {
        let startSession = sessionId
        let accountID = AccountStore.shared.user?.id
        let starter = FirstArtistsStore.shared
        let starterKey = starter.selectedKey
        let selection = starter.selected
        let settings = SettingsStore.shared
        let choiceRevision = settings.waveOptionsRevision
        let sourceRevision = sourceChoice?.revision
        let service = sourceChoice?.service
        let feedbackRevision = feedback.revision
        let style = WaveStyle.Policy(settings.string(MixOptions.language), settings.string(MixOptions.genre))
        let discovery = WaveDiscovery(settings.string(MixOptions.discovery))
        let liked = library.liked
        let inService = { (track: Track) in service == nil || track.service == service }
        let fromService = { (ref: String) in service == nil || Service(ref: ref) == service }
        let likeRefs = liked.filter(inService).map(\.ref)
        let mode = session.mode
        let prefs = ArtistPrefs.split(SettingsStore.shared.artistPrefs)
        let excludedArtists = prefs.never.union(feedback.artists)
        let scope = WaveFilter(banned: library.disliked, neverArtists: excludedArtists, service: service)
        // «Свежее» (docs/PACK_2.md §4): хватает новинок — только они; мало — добор похожими, которых нет в прослушиваниях
        let played: Set<String> = mode == .fresh ? history.allPlayedRefs() : []
        var fresh: [Track] = []
        if mode == .fresh {
            let dated = await freshCandidates(liked: liked)
            // уже выданные в этой сессии — не «свежие кандидаты»: иначе, когда новинки кончились, порог `freshMin`
            // всё равно проходил и волна вставала вместо добора незнакомым
            fresh = WaveMath.freshPool(dated, today: WaveMath.today(Date()), played: played.union(session.served),
                                       filter: scope)
        }
        let freshOnly = fresh.count >= WaveMath.freshMin
        let seedRefs = freshOnly ? [] : WaveMath.seeds(seed: session.seed.flatMap { inService($0) ? $0 : nil },
                                                       good: session.good.filter(inService), likes: likeRefs,
                                                       finished: history.finishedRefs(limit: 10).filter(fromService),
                                                       recent: history.recommendationRecent.filter(inService).map(\.ref),
                                                       mode: session.mode, random: random)
        let playedCount = selection.isEmpty || session.seed != nil || mode != .own ? 20 : min(20, history.allPlayedRefs().count)
        let slots = WaveMath.starterSlots(playedCount)
        var starterPool: [Track] = []
        if slots > 0 {
            let chosen = Array(selection.filter { fromService($0.ref) && !excludedArtists.contains($0.name.lowercased()) }.prefix(2))
            let excluded = library.disliked.union(session.served)
            let samples = await starter.samples(for: chosen, disliked: library.disliked)
            let source = self.source
            let rows = await concurrentMap(samples.map(\.track)) { seed in
                let similar = (try? await source.similar(to: seed.ref, limit: 9)) ?? []
                return [seed] + similar
            }.compactMap { $0 }
            starterPool = WaveMath.starterPool(rows.map { $0.filter(inService) }, limit: slots, excluded: excluded, never: excludedArtists)
        }
        guard sourceRevision == sourceChoice?.revision, feedbackRevision == feedback.revision, ifCurrent() else { throw CancellationError() }
        guard !seedRefs.isEmpty || !fresh.isEmpty || !starterPool.isEmpty else {
            if service != nil { throw ServiceError(message: MixOptions.noSourceMatch) }
            throw ServiceError(message: "Sonar Mix пока не от чего оттолкнуться — лайкни или послушай пару треков.")
        }
        // знакомое в котёл: популярное 1–2 привычных артистов (у волны по треку — его артиста)
        let artists: [String] = if freshOnly {
            []
        } else if let seed = session.seed, inService(seed) {
            seed.mainArtistRef.map { [$0] } ?? []
        } else {
            WaveMath.sample(WaveMath.favoriteArtistRefs(liked: liked.filter(inService), recent: history.recommendationRecent.filter(inService), limit: 15), mode == .own || mode == .popular ? 2 : 1, random: random)
        }
        let source = source
        let limit = discovery == .high ? 40 : WaveMath.similarLimit(mode)
        async let similarLists = concurrentMap(seedRefs) { try await source.similar(to: $0, limit: limit) }
        async let topLists = concurrentMap(artists) { try await source.artistTop($0, limit: 10) }
        let (similar, tops) = await (similarLists, topLists)

        var origin = WaveOrigin()
        var candidates: [Track] = starterPool
        let live = Set(session.good.map(\.ref))
        for (seed, list) in zip(seedRefs, similar) {
            guard let list else { continue }
            origin.add(seed: seed, list: list, live: live.contains(seed))
            candidates += list
        }
        for (artist, list) in zip(artists, tops) {
            guard let list else { continue }
            origin.addArtist(artist, list: list)
            candidates += list
        }
        if mode == .fresh {
            // добор — только то, чего нет в прослушиваниях; свежие — первыми
            candidates = fresh + candidates.filter { !played.contains($0.ref) }
        }
        guard sourceRevision == sourceChoice?.revision, feedbackRevision == feedback.revision, ifCurrent() else { throw CancellationError() }
        candidates.removeAll { !inService($0) }
        guard !candidates.isEmpty else {
            if service != nil { throw ServiceError(message: MixOptions.noSourceMatch) }
            throw ServiceError(message: "Похожих треков не нашлось — проверь сеть или лайкни что-нибудь ещё.")
        }

        var taste = history.taste(liked: liked)
        taste.starterRefs = Set(selection.map(\.ref))
        taste.artistPref = prefs.pref
        taste.ownMoods = library.moods
        let bySeed = session.seed != nil
        let familiar = WaveMath.familiarity(mode, bySeed: bySeed)
        var filter = WaveFilter(
            recent: history.playedRefs(withinDays: 7),
            banned: library.disliked,
            exclude: session.served,
            pausedArtists: session.paused,
            discovery: discovery,
            fresh: Set(fresh.map(\.ref)),
            minPlaysUnknown: familiar.minPlays,
            neverArtists: excludedArtists,
            service: service
        )
        if let seed = session.seed { filter.exclude.insert(seed.ref) }
        let noise = random
        let share = WaveMath.likedShare(mode, bySeed: bySeed)
        var likedPool: [Track] = []
        var playedMonth = Set<String>()
        if share > 0 {
            let likedRefs = Set(liked.map(\.ref))
            let tagged = Set(WaveMath.ownMoodRefs(taste.ownMoods, mode: mode, recent: filter.recent))
            let extra = history.recommendationRecent.filter { tagged.contains($0.ref) && !likedRefs.contains($0.ref) }
            // свои теги ограничены только недельным «недавно» (внутри ownMoodRefs), не месяцем
            playedMonth = history.playedRefs(withinDays: 30).subtracting(tagged)
            likedPool = (liked + extra).filter(inService)
        }
        if style.active {
            let exclusions = filter.exclusions
            let possible = (candidates + likedPool.filter { !playedMonth.contains($0.ref) }).filter { track in
                track.available && !filter.banned.contains(track.ref) && !filter.exclude.contains(track.ref) && !filter.excludes(track, rule: exclusions)
            }
            let originals = style.needsLyrics ? await LyricsStore.shared.waveOriginals(Set(possible.map(\.ref))) : [:]
            var evidence: [String: Int] = [:]
            var seen = Set<String>()
            for track in possible where seen.insert(track.ref).inserted {
                let original = originals[track.ref].map { styleMemo.assess(track.ref, $0) } ?? .unknown
                evidence[track.ref] = style.rank(track.ref, track.tags ?? "", original)
            }
            filter.evidence = evidence
        }
        guard !Task.isCancelled, ifCurrent(), sessionId == startSession, accountID == AccountStore.shared.user?.id,
              sourceRevision == sourceChoice?.revision, feedbackRevision == feedback.revision,
              prefs.never == ArtistPrefs.split(settings.artistPrefs).never, filter.banned == library.disliked,
              choiceRevision == settings.waveOptionsRevision, starterKey == starter.selectedKey,
              style == WaveStyle.Policy(settings.string(MixOptions.language), settings.string(MixOptions.genre)),
              discovery == WaveDiscovery(settings.string(MixOptions.discovery))
        else { throw CancellationError() }
        let forgotten = WaveMath.pickLiked(likedPool, taste: taste, session: session, filter: filter,
                                            playedMonth: playedMonth, k: share, noise: noise)
        filter.forgotten = Set(forgotten.map(\.ref))
        candidates += forgotten
        var stats = WaveRepeats.Stats()
        let out = WaveMath.portion(candidates, taste: taste, origin: origin, session: session, filter: filter, noise: noise,
                                   onStats: { stats = $0 })
        repeatStats = stats
        unfamiliarShort = discovery.hasShortage(out, taste: taste)
        if out.isEmpty, service != nil { throw ServiceError(message: MixOptions.noSourceMatch) }
        if out.isEmpty, style.active { throw ServiceError(message: MixOptions.noMatch) }
        for track in out { session.serve(track) }
        let forgottenRefs = Set(forgotten.map(\.ref))
        recordServed(out.map { track in
            forgottenRefs.contains(track.ref) ? (track, "liked", nil) : (track, "similar", origin.seedOf[track.ref])
        }, count: out.count)
        explain(out, origin: origin, taste: taste, liked: liked, candidates: candidates, forgotten: forgotten, starter: Set(starterPool.map(\.ref)))
        if mode == .fresh {
            let freshRefs = Set(fresh.map(\.ref))
            for track in out where freshRefs.contains(track.ref) { reasons[track.ref] = t("Свежий релиз: ты его ещё не слышал") }
            freshShort = out.contains { !freshRefs.contains($0.ref) }
        } else {
            freshShort = false
        }
        return out
    }
}
