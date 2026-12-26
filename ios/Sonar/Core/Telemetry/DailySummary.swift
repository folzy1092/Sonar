import Foundation

// Суточная обезличенная сводка Sonar Mix и сведения (RELEASE_1.0 §Д, `POST /api/telemetry/daily`, docs/API.md
// «Данные для обучения»). Здесь — чистая логика: накопитель по дням, исход трека, ограничения контракта, сборка тела,
// выбор дней для отправки. Хранение и сеть — `TelemetryLive`.
//
// В накопителе и теле нет ни названий, ни id и ссылок треков, ни логина: только режим Mix, исход, темп, тон,
// жанр-метка (если есть), сервис-источник и параметры перехода.
//
// Менять в обоих местах: ПК — windows/src/lib/telemetry.ts, Android — android/app/src/main/java/com/folzy/sonar/core/telemetry/DailySummary.kt
// (будущий файл). Тесты — `DailySummaryTests` ↔ `telemetry.test.ts`.
//
// Изоляция: модели — `Sendable`, функции `DailySummary` — без изоляции (чистые, можно звать с любого потока).

/// Исход трека Sonar Mix: `skip` — пропущен до 30 с, `finish` — дослушан, `partial` — пропущен после 30 с.
enum TelemetryOutcome: String, Codable, Sendable {
    case skip, finish, partial
}

/// Сервис трека; VK и незнакомое — `other`.
enum TelemetrySource: String, Codable, Sendable {
    case sc, ym, yt, sp, local, other
}

/// Один «не разобрался» элемент массива не должен ронять весь накопитель.
fileprivate struct TelemetryLossy<T: Decodable>: Decodable {
    let value: T?
    init(from decoder: Decoder) throws { value = try? T(from: decoder) }
}

struct ModeCount: Codable, Equatable, Sendable {
    var served = 0
    var skipped = 0
    var finished = 0

    init(served: Int = 0, skipped: Int = 0, finished: Int = 0) {
        self.served = served
        self.skipped = skipped
        self.finished = finished
    }

    private enum CodingKeys: String, CodingKey { case served, skipped, finished }

    /// Дробный или отрицательный счётчик в файле — не повод выбросить режим: округляем вниз, не меньше нуля.
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        served = Self.count(c, .served)
        skipped = Self.count(c, .skipped)
        finished = Self.count(c, .finished)
    }

    private static func count(_ c: KeyedDecodingContainer<CodingKeys>, _ key: CodingKeys) -> Int {
        guard let x = try? c.decodeIfPresent(Double.self, forKey: key), x.isFinite else { return 0 }
        return Int(min(max(0, x.rounded(.down)), 1_000_000_000))
    }
}

struct TrackEntry: Codable, Equatable, Sendable {
    var mode: String
    var outcome: TelemetryOutcome
    var bpm: Double?
    var key: String?
    var genre: String?
    var source: TelemetrySource

    init(mode: String, outcome: TelemetryOutcome, bpm: Double? = nil, key: String? = nil, genre: String? = nil,
         source: TelemetrySource = .other) {
        self.mode = mode
        self.outcome = outcome
        self.bpm = bpm
        self.key = key
        self.genre = genre
        self.source = source
    }

    private enum CodingKeys: String, CodingKey { case mode, outcome, bpm, key, genre, source }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        mode = try c.decode(String.self, forKey: .mode)
        outcome = try c.decode(TelemetryOutcome.self, forKey: .outcome)
        bpm = try? c.decodeIfPresent(Double.self, forKey: .bpm)
        key = try? c.decodeIfPresent(String.self, forKey: .key)
        genre = try? c.decodeIfPresent(String.self, forKey: .genre)
        source = (try? c.decodeIfPresent(TelemetrySource.self, forKey: .source)) ?? .other
    }

    /// Неизвестное — явный `null` (а не пропущенный ключ), как у ПК.
    func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(mode, forKey: .mode)
        try c.encode(outcome, forKey: .outcome)
        try c.encode(bpm, forKey: .bpm)
        try c.encode(key, forKey: .key)
        try c.encode(genre, forKey: .genre)
        try c.encode(source, forKey: .source)
    }
}

struct BlendEntry: Codable, Equatable, Sendable {
    var kind: String
    var lenS: Double
    var beatmatch: Bool
    var bpmA: Double?
    var bpmB: Double?
    var keyA: String?
    var keyB: String?
    var pitchShift: Double
    /// 1 — 👍, -1 — 👎, nil — не ответили.
    var rating: Int?
    var fallback: Bool
    /// Ход B до передачи: nil — измеримых окон нет. Не замер акустики.
    var bClockStall: Bool?

    init(kind: String, lenS: Double, beatmatch: Bool, bpmA: Double?, bpmB: Double?, keyA: String?, keyB: String?,
         pitchShift: Double, rating: Int?, fallback: Bool, bClockStall: Bool? = nil) {
        self.kind = kind
        self.lenS = lenS
        self.beatmatch = beatmatch
        self.bpmA = bpmA
        self.bpmB = bpmB
        self.keyA = keyA
        self.keyB = keyB
        self.pitchShift = pitchShift
        self.rating = rating
        self.fallback = fallback
        self.bClockStall = bClockStall
    }

    private enum CodingKeys: String, CodingKey {
        case kind, beatmatch, rating, fallback
        case lenS = "len_s"
        case bpmA = "bpm_a"
        case bpmB = "bpm_b"
        case keyA = "key_a"
        case keyB = "key_b"
        case pitchShift = "pitch_shift"
        case bClockStall = "b_clock_stall"
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        kind = try c.decode(String.self, forKey: .kind)
        lenS = (try? c.decodeIfPresent(Double.self, forKey: .lenS)) ?? 0
        beatmatch = (try? c.decodeIfPresent(Bool.self, forKey: .beatmatch)) ?? false
        bpmA = try? c.decodeIfPresent(Double.self, forKey: .bpmA)
        bpmB = try? c.decodeIfPresent(Double.self, forKey: .bpmB)
        keyA = try? c.decodeIfPresent(String.self, forKey: .keyA)
        keyB = try? c.decodeIfPresent(String.self, forKey: .keyB)
        pitchShift = (try? c.decodeIfPresent(Double.self, forKey: .pitchShift)) ?? 0
        rating = try? c.decodeIfPresent(Int.self, forKey: .rating)
        fallback = (try? c.decodeIfPresent(Bool.self, forKey: .fallback)) ?? false
        bClockStall = try? c.decodeIfPresent(Bool.self, forKey: .bClockStall)
    }

    func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(kind, forKey: .kind)
        try c.encode(lenS, forKey: .lenS)
        try c.encode(beatmatch, forKey: .beatmatch)
        try c.encode(bpmA, forKey: .bpmA)
        try c.encode(bpmB, forKey: .bpmB)
        try c.encode(keyA, forKey: .keyA)
        try c.encode(keyB, forKey: .keyB)
        try c.encode(pitchShift, forKey: .pitchShift)
        try c.encode(rating, forKey: .rating)
        try c.encode(fallback, forKey: .fallback)
        try c.encodeIfPresent(bClockStall, forKey: .bClockStall)
    }
}

/// Сводка за один локальный день.
struct DaySummary: Codable, Equatable, Sendable {
    var modes: [String: ModeCount]
    var tracks: [TrackEntry]
    var blend: [BlendEntry]

    init(modes: [String: ModeCount] = [:], tracks: [TrackEntry] = [], blend: [BlendEntry] = []) {
        self.modes = modes
        self.tracks = tracks
        self.blend = blend
    }

    private enum CodingKeys: String, CodingKey { case modes, tracks, blend }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        modes = ((try? c.decodeIfPresent([String: TelemetryLossy<ModeCount>].self, forKey: .modes)) ?? [:]).compactMapValues { $0.value }
        tracks = ((try? c.decodeIfPresent([TelemetryLossy<TrackEntry>].self, forKey: .tracks)) ?? []).compactMap { $0.value }
        blend = ((try? c.decodeIfPresent([TelemetryLossy<BlendEntry>].self, forKey: .blend)) ?? []).compactMap { $0.value }
    }

    var isEmpty: Bool {
        tracks.isEmpty && blend.isEmpty && modes.values.allSatisfy { $0.served == 0 && $0.skipped == 0 && $0.finished == 0 }
    }
}

/// Что контроллер сведения знает о переходе (`BlendController.stat`); без плана — кроссфейд (`kind: "none"`).
struct TransitionStat: Hashable, Sendable {
    var kind: String
    var lenSec: Double
    /// «Бит в бит».
    var beatmatch: Bool
    var bpmA: Double?
    var bpmB: Double?
    /// Тональность анализа (0…23) или nil.
    var keyA: Int?
    var keyB: Int?
    /// Сдвиг тона B, полутонов.
    var shift: Double
    var bClockStall: Bool? = nil

    static let none = TransitionStat(kind: "none", lenSec: 0, beatmatch: false, bpmA: nil, bpmB: nil, keyA: nil, keyB: nil, shift: 0)
}

/// Тело `POST /api/telemetry/daily`.
struct SummaryBody: Codable, Equatable, Sendable {
    struct Mix: Codable, Equatable, Sendable {
        var modes: [String: ModeCount]
        var tracks: [TrackEntry]
    }

    var v = DailySummary.schemaV
    var platform = "ios"
    var appVersion: String
    var day: String
    var mix: Mix?
    var blend: [BlendEntry]?

    private enum CodingKeys: String, CodingKey {
        case v, platform, day, mix, blend
        case appVersion = "app_version"
    }

    var hasBlendDiagnostics: Bool { blend?.contains { $0.bClockStall != nil } == true }

    func withoutBlendDiagnostics() -> Self {
        var legacy = self
        legacy.blend = blend?.map { b in
            var clean = b
            clean.bClockStall = nil
            return clean
        }
        return legacy
    }
}

enum DailySummary {
    /// Версия схемы сводки (поле `v`).
    static let schemaV = 1
    /// Ограничения контракта: треков Mix, переходов, режимов Mix в одной сводке.
    static let maxTracks = 500
    static let maxBlend = 300
    static let maxModes = 16
    /// Сколько дней копим и пробуем слать: сервер берёт `day` не старше 7 дней, но с запасом на часовые пояса — 6.
    static let keepDays = 6
    /// Пропуск раньше этого — «пропущен до 30 с», позже — `partial`.
    static let earlyMs = 30_000
    /// Доля трека, с которой он «дослушан» (авто-смена без пропуска — с `finishAuto`: сведение режет конец раньше).
    static let finishRatio = 0.9
    static let finishAuto = 0.8
    /// Трек без известной длины считается дослушанным с этого времени.
    static let finishUnknownMs = 150_000

    /// Статусы, на которые сводку выбрасываем, а не повторяем: не JSON (400), слишком большая (413), не по схеме (422).
    static func isDropped(status: Int) -> Bool {
        status == 400 || status == 413 || status == 422
    }

    // MARK: очистка значений под контракт

    private static func roundTo(_ x: Double, digits: Int) -> Double {
        let k = pow(10.0, Double(digits))
        let scaled = x * k
        let down = scaled.rounded(.down) // как `Math.round` в JS: половина — вверх
        return (scaled - down >= 0.5 ? down + 1 : down) / k
    }

    private static func clamp(_ x: Double, _ lo: Double, _ hi: Double) -> Double {
        min(hi, max(lo, x))
    }

    private static func isIdChar(_ u: Unicode.Scalar) -> Bool {
        (u >= "a" && u <= "z") || (u >= "0" && u <= "9") || u == "_" || u == "-"
    }

    /// `[a-z0-9_-]{1,32}`.
    static func isId(_ s: String) -> Bool {
        let scalars = Array(s.unicodeScalars)
        return !scalars.isEmpty && scalars.count <= 32 && scalars.allSatisfy(isIdChar)
    }

    /// Режим Mix / вид перехода → `[a-z0-9_-]`, до 32 знаков.
    static func cleanId(_ raw: String) -> String {
        let mapped = raw.lowercased().unicodeScalars.map { isIdChar($0) ? Character($0) : "_" }
        let s = String(mapped.prefix(32))
        return s.isEmpty ? "other" : s
    }

    /// Темп: неизвестный или вне 0…400 — nil, а не 0 (сервер 0 не принимает как «неизвестно»).
    static func bpmOrNull(_ x: Double?) -> Double? {
        guard let x, x.isFinite else { return nil }
        // сначала округление до 0,1, потом границы: 0,04 → 0,0 — неизвестно; 400,04 → 400,0 — можно
        let rounded = roundTo(x, digits: 1)
        return rounded > 0 && rounded <= 400 ? rounded : nil
    }

    /// Тональность анализа сведения (0…23) → Camelot `8A`; не знаем — nil.
    static func keyName(_ k: Int?) -> String? {
        guard let k, (0 ... 23).contains(k) else { return nil }
        let c = BlendCamelot.camelot(k)
        return "\(c.num)\(c.minor ? "A" : "B")"
    }

    /// Camelot `1A…12B` из сохранённого; иначе nil.
    static func validKey(_ s: String?) -> String? {
        guard let s, s.count >= 2, s.count <= 3, let last = s.last, last == "A" || last == "B" else { return nil }
        let num = s.dropLast()
        guard num.allSatisfy({ $0 >= "0" && $0 <= "9" }), num.first != "0", let n = Int(num), (1 ... 12).contains(n) else { return nil }
        return s
    }

    /// Жанр-метка: нижний регистр, до 32 знаков; пусто — nil.
    static func genreOrNull(_ x: String?) -> String? {
        guard let x else { return nil }
        let s = String(x.trimmingCharacters(in: .whitespacesAndNewlines).lowercased().prefix(32))
            .trimmingCharacters(in: .whitespacesAndNewlines)
        return s.isEmpty ? nil : s
    }

    /// Сервис трека по префиксу ref; VK и незнакомое — `other`.
    static func sourceOf(_ ref: String?) -> TelemetrySource {
        guard let ref, let id = ServiceRegistry.service(of: ref) else { return .other }
        switch id {
        case .sc: return .sc
        case .ym: return .ym
        case .yt: return .yt
        case .sp: return .sp
        case .local: return .local
        case .vk: return .other
        }
    }

    /// Версия приложения под контракт: буквы, цифры, `. _ + -`, до 32 знаков.
    static func cleanVersion(_ raw: String) -> String {
        let mapped = raw.unicodeScalars.map { u -> Character in
            let ok = isIdChar(u) || u == "." || u == "+" || (u >= "A" && u <= "Z")
            return ok ? Character(u) : "_"
        }
        let s = String(mapped.prefix(32))
        return s.isEmpty ? "0" : s
    }

    // MARK: исход трека

    /// `finish` — дослушан: ≥ 90 % длины (без длины — ≥ 150 с); сменился сам, без пропуска, — с 80 % (сведение и
    /// кроссфейд режут конец раньше). Иначе skip — только ручной пропуск до 30 с, остальные исходы — partial.
    static func outcomeOf(listenedMs: Int, durationMs: Int, skipped: Bool) -> TelemetryOutcome {
        let listened = max(0, listenedMs)
        if durationMs > 0 {
            let f = Double(listened) / Double(durationMs)
            if f >= finishRatio || (!skipped && f >= finishAuto) { return .finish }
        } else if listened >= finishUnknownMs {
            return .finish
        }
        return skipped && listened < earlyMs ? .skip : .partial
    }

    // MARK: дни

    private static func pad(_ n: Int, _ width: Int) -> String {
        let s = String(n)
        return String(repeating: "0", count: max(0, width - s.count)) + s
    }

    /// Локальная дата `YYYY-MM-DD` — всегда по григорианскому календарю: на буддийском или японском системном
    /// календаре год был бы 2569 / 8, и сервер отвечал бы 422 каждый день. Берётся только часовой пояс `calendar`.
    static func dayKey(_ date: Date, calendar: Calendar = .autoupdatingCurrent) -> String {
        var gregorian = Calendar(identifier: .gregorian)
        gregorian.timeZone = calendar.timeZone
        let c = gregorian.dateComponents([.year, .month, .day], from: date)
        return "\(pad(c.year ?? 1970, 4))-\(pad(c.month ?? 1, 2))-\(pad(c.day ?? 1, 2))"
    }

    /// Номер дня от 1970-01-01 по `YYYY-MM-DD` (ровно 10 знаков, цифры ASCII); кривая строка — nil.
    private static func dayNumber(_ ymd: String) -> Int? {
        let b = Array(ymd.utf8)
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

    static func isDay(_ s: String) -> Bool {
        dayNumber(s) != nil
    }

    /// Сколько суток от `day` до `today` (0 — сегодня, 1 — вчера). Кривая дата — nil.
    static func ageDays(_ day: String, today: String) -> Int? {
        guard let a = dayNumber(day), let b = dayNumber(today) else { return nil }
        return b - a
    }

    // MARK: накопитель

    typealias Store = [String: DaySummary]

    /// Счётчик режима; новый режим сверх 16 не заводится (false).
    private static func bump(_ s: inout DaySummary, mode: String, _ change: (inout ModeCount) -> Void) -> Bool {
        var count: ModeCount
        if let existing = s.modes[mode] {
            count = existing
        } else {
            guard s.modes.count < maxModes else { return false }
            count = ModeCount()
        }
        change(&count)
        s.modes[mode] = count
        return true
    }

    /// Трек выдан в Sonar Mix (`n` < 0 — выдача отменена: трек так и не прозвучал).
    static func recordServed(_ store: inout Store, day: String, mode: String, n: Int = 1) {
        _ = bump(&store[day, default: DaySummary()], mode: cleanId(mode)) { $0.served = max(0, $0.served + n) }
    }

    struct TrackInput: Sendable {
        var mode: String
        var ref: String
        var listenedMs: Int
        /// 0 или меньше — длина неизвестна.
        var durationMs: Int
        /// Пропущен вручную (кнопка, жест, переход по очереди).
        var skipped: Bool
        var bpm: Double?
        /// Тональность анализа (0…23) или nil.
        var key: Int?
        var genre: String?
    }

    /// Исход трека Mix: счётчик режима и запись о треке (до 500 в день; сверх — только счётчик).
    @discardableResult
    static func recordTrackEnd(_ store: inout Store, day: String, _ i: TrackInput) -> TrackEntry? {
        let mode = cleanId(i.mode)
        let outcome = outcomeOf(listenedMs: i.listenedMs, durationMs: i.durationMs, skipped: i.skipped)
        let counted = bump(&store[day, default: DaySummary()], mode: mode) { c in
            switch outcome {
            case .skip: c.skipped += 1
            case .finish: c.finished += 1
            case .partial: break
            }
        }
        guard counted, store[day, default: DaySummary()].tracks.count < maxTracks else { return nil }
        let entry = TrackEntry(mode: mode, outcome: outcome, bpm: bpmOrNull(i.bpm), key: keyName(i.key),
                               genre: genreOrNull(i.genre), source: sourceOf(i.ref))
        store[day, default: DaySummary()].tracks.append(entry)
        return entry
    }

    static func blendEntry(_ stat: TransitionStat, fallback: Bool) -> BlendEntry {
        BlendEntry(
            kind: cleanId(stat.kind),
            lenS: roundTo(clamp(stat.lenSec.isFinite ? stat.lenSec : 0, 0, 120), digits: 1),
            beatmatch: stat.beatmatch,
            bpmA: bpmOrNull(stat.bpmA),
            bpmB: bpmOrNull(stat.bpmB),
            keyA: keyName(stat.keyA),
            keyB: keyName(stat.keyB),
            pitchShift: roundTo(clamp(stat.shift.isFinite ? stat.shift : 0, -12, 12), digits: 2),
            rating: nil,
            fallback: fallback,
            bClockStall: fallback ? nil : stat.bClockStall
        )
    }

    /// Переход — в день (до 300); сверх — не пишется (nil). Вернёт номер записи в дне — потом её дополняет `rateBlend`.
    @discardableResult
    static func recordBlend(_ store: inout Store, day: String, stat: TransitionStat, fallback: Bool) -> Int? {
        guard store[day, default: DaySummary()].blend.count < maxBlend else { return nil }
        store[day, default: DaySummary()].blend.append(blendEntry(stat, fallback: fallback))
        return store[day, default: DaySummary()].blend.count - 1
    }

    /// Оценка 👍/👎 в окне 60 с — в запись перехода. false — записи уже нет в накопителе (стёрта или день ушёл).
    @discardableResult
    static func rateBlend(_ store: inout Store, day: String, index: Int, score: Int) -> Bool {
        guard score == 1 || score == -1, let s = store[day], s.blend.indices.contains(index) else { return false }
        store[day]?.blend[index].rating = score
        return true
    }

    // MARK: разбор сохранённого

    private static func clean(_ d: DaySummary) -> DaySummary {
        var out = DaySummary()
        for key in d.modes.keys.sorted() where isId(key) && out.modes.count < maxModes {
            guard let c = d.modes[key] else { continue }
            out.modes[key] = ModeCount(served: max(0, c.served), skipped: max(0, c.skipped), finished: max(0, c.finished))
        }
        for t in d.tracks where out.tracks.count < maxTracks && isId(t.mode) {
            out.tracks.append(TrackEntry(mode: t.mode, outcome: t.outcome, bpm: bpmOrNull(t.bpm), key: validKey(t.key),
                                         genre: genreOrNull(t.genre), source: t.source))
        }
        for b in d.blend where out.blend.count < maxBlend && isId(b.kind) {
            out.blend.append(BlendEntry(
                kind: b.kind,
                lenS: roundTo(clamp(b.lenS.isFinite ? b.lenS : 0, 0, 120), digits: 1),
                beatmatch: b.beatmatch,
                bpmA: bpmOrNull(b.bpmA), bpmB: bpmOrNull(b.bpmB),
                keyA: validKey(b.keyA), keyB: validKey(b.keyB),
                pitchShift: roundTo(clamp(b.pitchShift.isFinite ? b.pitchShift : 0, -12, 12), digits: 2),
                rating: b.rating == 1 || b.rating == -1 ? b.rating : nil,
                fallback: b.fallback,
                bClockStall: b.fallback ? nil : b.bClockStall
            ))
        }
        return out
    }

    /// Сохранённые байты → накопитель; мусор и дни вне формата отбрасываются, остальное чистится до контракта.
    static func parseStore(_ data: Data?) -> Store {
        guard let data, !data.isEmpty,
              let raw = try? JSONDecoder().decode([String: TelemetryLossy<DaySummary>].self, from: data) else { return [:] }
        var store: Store = [:]
        for (day, item) in raw where isDay(day) {
            store[day] = clean(item.value ?? DaySummary())
        }
        return store
    }

    /// Накопитель → байты для файла.
    static func encodeStore(_ store: Store) -> Data? {
        try? JSONEncoder().encode(store)
    }

    /// Стереть дни старше `keepDays` (6) и кривые: сервер их не возьмёт. Возвращает, менялось ли что-то.
    @discardableResult
    static func pruneStore(_ store: inout Store, today: String) -> Bool {
        var changed = false
        for day in Array(store.keys) {
            if let age = ageDays(day, today: today), age <= keepDays { continue }
            store[day] = nil
            changed = true
        }
        return changed
    }

    /// Какие дни слать: завершённые (вчера и раньше, до 6 суток назад) с непустой сводкой, старые сначала.
    static func daysToSend(_ store: Store, today: String) -> [String] {
        store.keys.filter { day in
            guard let age = ageDays(day, today: today), let s = store[day] else { return false }
            return age >= 1 && age <= keepDays && !s.isEmpty
        }.sorted()
    }

    /// Тело запроса за день; пустая сводка — nil (сервер её не пишет, слать незачем).
    static func buildBody(day: String, _ s: DaySummary, appVersion: String) -> SummaryBody? {
        guard !s.isEmpty, isDay(day) else { return nil }
        var modes: [String: ModeCount] = [:]
        for key in s.modes.keys.sorted().prefix(maxModes) { modes[key] = s.modes[key] }
        let tracks = Array(s.tracks.prefix(maxTracks))
        let blend = Array(s.blend.prefix(maxBlend))
        var body = SummaryBody(appVersion: String(cleanVersion(appVersion).prefix(32)), day: day)
        if !modes.isEmpty || !tracks.isEmpty { body.mix = SummaryBody.Mix(modes: modes, tracks: tracks) }
        if !blend.isEmpty { body.blend = blend }
        return body
    }

    // MARK: отправка

    struct FlushResult: Equatable, Sendable {
        /// Дни, которые пора стереть из накопителя: принятые, выброшенные, пустые прошедшие и старше недели.
        var erase: [String]
        /// Сколько сводок принял сервер (или выбросил как негодные).
        var sent: Int
        /// Остановились на ошибке (нет сети, 5xx, 429, сессии нет): остальные дни — на следующий час.
        var stopped: Bool
    }

    /// Отправить завершённые дни по одному, старые сначала (`send` бросает, если сервер не принял; 400 / 413 / 422 —
    /// «выбросить» — `send` не бросает). Принятый или выброшенный день попадает в `erase`; на первой же ошибке
    /// (нет сети, 5xx, 429, сессии нет) — остановка, дни остаются на потом. Пустые прошедшие дни и дни старше недели
    /// стираются без отправки. Накопитель приходит копией: за время запроса хозяин может дописывать сегодняшний день.
    static func flush(_ store: Store, today: String, appVersion: String,
                      send: @Sendable (SummaryBody) async throws -> Void) async -> FlushResult {
        var erase = Set<String>()
        for (day, s) in store {
            guard let age = ageDays(day, today: today), age <= keepDays else {
                erase.insert(day)
                continue
            }
            if age >= 1 && s.isEmpty { erase.insert(day) }
        }
        var sent = 0
        var stopped = false
        for day in daysToSend(store, today: today) {
            if let s = store[day], let body = buildBody(day: day, s, appVersion: appVersion) {
                do {
                    try await send(body)
                    sent += 1
                } catch {
                    stopped = true
                    break
                }
            }
            erase.insert(day)
        }
        return FlushResult(erase: erase.sorted(), sent: sent, stopped: stopped)
    }
}
