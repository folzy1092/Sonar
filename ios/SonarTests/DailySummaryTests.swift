import Foundation
import XCTest
@testable import Sonar

// Суточная обезличенная сводка Sonar Mix и сведения (RELEASE_1.0 §Д) — порт `telemetry.test.ts`, менять — в обоих
// местах: исходы треков, лимиты 500 / 300 / 16, bpm неизвестен — null, тон Camelot, дни ≤ 6, тело запроса,
// выбор дней и вердикты отправки.

/// Что «отправили»: потокобезопасно, ошибка — по списку дней.
private final class Outbox: @unchecked Sendable {
    private let lock = NSLock()
    private var all: [SummaryBody] = []
    var failOn: Set<String> = []
    var dropOn: Set<String> = []

    var bodies: [SummaryBody] {
        lock.lock()
        defer { lock.unlock() }
        return all
    }

    func send(_ body: SummaryBody) throws {
        lock.lock()
        all.append(body)
        let fail = failOn.contains(body.day)
        lock.unlock()
        if fail { throw APIError(status: 500, code: "http_500", message: "x") }
    }
}

final class DailySummaryTests: XCTestCase {
    private typealias DS = DailySummary

    private func input(_ listened: Int, of duration: Int = 200_000, skipped: Bool = true, mode: String = "own",
                       ref: String = "sc:1", bpm: Double? = nil, key: Int? = nil, genre: String? = nil) -> DS.TrackInput {
        DS.TrackInput(mode: mode, ref: ref, listenedMs: listened, durationMs: duration, skipped: skipped, bpm: bpm, key: key, genre: genre)
    }

    private let stat = TransitionStat(kind: "bass", lenSec: 8, beatmatch: true, bpmA: 120, bpmB: 124, keyA: 21, keyB: 3, shift: 1)

    // MARK: исход трека

    func testOutcomeFinishFromNinetyPercent() {
        XCTAssertEqual(DS.outcomeOf(listenedMs: 180_000, durationMs: 200_000, skipped: true), .finish)
        XCTAssertEqual(DS.outcomeOf(listenedMs: 179_999, durationMs: 200_000, skipped: true), .partial)
    }

    func testOutcomeSkipUnderThirtySecondsPartialAfter() {
        XCTAssertEqual(DS.outcomeOf(listenedMs: 29_999, durationMs: 200_000, skipped: true), .skip)
        XCTAssertEqual(DS.outcomeOf(listenedMs: 30_000, durationMs: 200_000, skipped: true), .partial)
        XCTAssertEqual(DS.outcomeOf(listenedMs: -5, durationMs: 200_000, skipped: true), .skip)
    }

    func testOutcomeSelfChangeCountsFromEightyPercent() {
        // сведение и кроссфейд режут конец: трек сменился сам — дослушан с 80 %
        XCTAssertEqual(DS.outcomeOf(listenedMs: 160_000, durationMs: 200_000, skipped: false), .finish)
        XCTAssertEqual(DS.outcomeOf(listenedMs: 159_999, durationMs: 200_000, skipped: false), .partial)
        // а вручную пропущенный с 80 % — не дослушан
        XCTAssertEqual(DS.outcomeOf(listenedMs: 160_000, durationMs: 200_000, skipped: true), .partial)
    }

    func testOutcomeWithoutDurationFinishesFromOneHundredFiftySeconds() {
        XCTAssertEqual(DS.outcomeOf(listenedMs: 150_000, durationMs: 0, skipped: true), .finish)
        XCTAssertEqual(DS.outcomeOf(listenedMs: 149_999, durationMs: 0, skipped: true), .partial)
        XCTAssertEqual(DS.outcomeOf(listenedMs: 10_000, durationMs: -1, skipped: false), .partial)
        XCTAssertEqual(DS.outcomeOf(listenedMs: 10_000, durationMs: 200_000, skipped: false), .partial)
    }

    // MARK: значения под контракт

    func testBpmUnknownIsNullNotZero() {
        XCTAssertNil(DS.bpmOrNull(nil))
        XCTAssertNil(DS.bpmOrNull(0))
        XCTAssertNil(DS.bpmOrNull(-3))
        XCTAssertNil(DS.bpmOrNull(0.04), "после округления до 0,1 — 0: неизвестно")
        XCTAssertNil(DS.bpmOrNull(401))
        XCTAssertNil(DS.bpmOrNull(400.06), "округляется до 400,1 — уже больше 400")
        XCTAssertEqual(DS.bpmOrNull(400.04), 400, "округляется до 400,0 — можно")
        XCTAssertEqual(DS.bpmOrNull(0.05), 0.1)
        XCTAssertNil(DS.bpmOrNull(.nan))
        XCTAssertEqual(DS.bpmOrNull(120.46), 120.5)
        XCTAssertEqual(DS.bpmOrNull(400), 400)
    }

    func testKeyIsCamelot() {
        XCTAssertEqual(DS.keyName(21), "8A") // ля минор
        XCTAssertEqual(DS.keyName(0), "8B") // до мажор
        XCTAssertNil(DS.keyName(nil))
        XCTAssertNil(DS.keyName(24))
        XCTAssertNil(DS.keyName(-1))
        for k in 0 ... 23 { XCTAssertNotNil(DS.validKey(DS.keyName(k)), "\(k)") }
        XCTAssertNil(DS.validKey("13A"))
        XCTAssertNil(DS.validKey("0A"))
        XCTAssertNil(DS.validKey("08A"))
        XCTAssertNil(DS.validKey("8C"))
        XCTAssertNil(DS.validKey("—"))
    }

    func testGenreAndIds() {
        XCTAssertEqual(DS.genreOrNull("  Hip-Hop "), "hip-hop")
        XCTAssertNil(DS.genreOrNull("   "))
        XCTAssertNil(DS.genreOrNull(nil))
        XCTAssertEqual(DS.genreOrNull(String(repeating: "a", count: 50))?.count, 32)
        XCTAssertEqual(DS.cleanId("Own Mood!"), "own_mood_")
        XCTAssertEqual(DS.cleanId(""), "other")
        XCTAssertEqual(DS.cleanId(String(repeating: "x", count: 40)).count, 32)
        XCTAssertTrue(DS.isId("seed"))
        XCTAssertFalse(DS.isId("Seed"))
        XCTAssertFalse(DS.isId(""))
    }

    func testSourceByRefPrefix() {
        XCTAssertEqual(DS.sourceOf("sc:123"), .sc)
        XCTAssertEqual(DS.sourceOf("ym:1:2"), .ym)
        XCTAssertEqual(DS.sourceOf("yt:abc"), .yt)
        XCTAssertEqual(DS.sourceOf("sp:abc"), .sp)
        XCTAssertEqual(DS.sourceOf("local:x"), .local)
        XCTAssertEqual(DS.sourceOf("vk:1"), .other)
        XCTAssertEqual(DS.sourceOf("pl_xyz"), .other)
        XCTAssertEqual(DS.sourceOf(nil), .other)
    }

    func testVersionKeepsOnlyAllowedCharacters() {
        XCTAssertEqual(DS.cleanVersion("0.6.387"), "0.6.387")
        XCTAssertEqual(DS.cleanVersion("0.6 (7)"), "0.6__7_")
        XCTAssertEqual(DS.cleanVersion(""), "0")
        XCTAssertEqual(DS.cleanVersion(String(repeating: "1", count: 40)).count, 32)
    }

    // MARK: накопитель

    func testServedAndTrackCountersByMode() {
        var store: DS.Store = [:]
        DS.recordServed(&store, day: "2026-12-12", mode: "own", n: 3)
        DS.recordServed(&store, day: "2026-12-12", mode: "own", n: -1)
        DS.recordServed(&store, day: "2026-12-12", mode: "own", n: -9)
        XCTAssertEqual(store["2026-12-12"]?.modes["own"]?.served, 0, "ниже нуля не уходит")
        DS.recordServed(&store, day: "2026-12-12", mode: "own", n: 2)
        DS.recordTrackEnd(&store, day: "2026-12-12", input(10_000))
        DS.recordTrackEnd(&store, day: "2026-12-12", input(190_000))
        DS.recordTrackEnd(&store, day: "2026-12-12", input(60_000))
        let day = store["2026-12-12"]
        XCTAssertEqual(day?.modes["own"], ModeCount(served: 2, skipped: 1, finished: 1))
        XCTAssertEqual(day?.tracks.map(\.outcome), [.skip, .finish, .partial])
    }

    func testTrackEntryHasNoTitlesAndUnknownIsNull() throws {
        var store: DS.Store = [:]
        DS.recordTrackEnd(&store, day: "2026-12-12", input(10_000, ref: "ym:1:2", bpm: 0, key: nil, genre: nil))
        let entry = try XCTUnwrap(store["2026-12-12"]?.tracks.first)
        XCTAssertNil(entry.bpm)
        XCTAssertNil(entry.key)
        XCTAssertEqual(entry.source, .ym)
        let json = try XCTUnwrap(String(data: JSONEncoder().encode(entry), encoding: .utf8))
        XCTAssertTrue(json.contains("\"bpm\":null"), json)
        XCTAssertTrue(json.contains("\"key\":null"), json)
        XCTAssertTrue(json.contains("\"genre\":null"), json)
        XCTAssertFalse(json.contains("ym:1:2"), "ref трека в сводку не попадает")
    }

    func testTrackLimitKeepsCountersButStopsEntries() {
        var store: DS.Store = [:]
        for _ in 0 ..< (DS.maxTracks + 20) { DS.recordTrackEnd(&store, day: "2026-12-12", input(10_000)) }
        XCTAssertEqual(store["2026-12-12"]?.tracks.count, 500)
        XCTAssertEqual(store["2026-12-12"]?.modes["own"]?.skipped, 520)
    }

    func testModeLimitIsSixteen() {
        var store: DS.Store = [:]
        for i in 0 ..< 20 { DS.recordServed(&store, day: "2026-12-12", mode: "m\(i)") }
        XCTAssertEqual(store["2026-12-12"]?.modes.count, 16)
        // сверх 16 новый режим и трек не пишутся
        XCTAssertNil(DS.recordTrackEnd(&store, day: "2026-12-12", input(10_000, mode: "m19")))
        XCTAssertEqual(store["2026-12-12"]?.tracks.count, 0)
        // а существующий — пишется
        XCTAssertNotNil(DS.recordTrackEnd(&store, day: "2026-12-12", input(10_000, mode: "m3")))
    }

    func testBlendEntryAndLimits() throws {
        var store: DS.Store = [:]
        let index = DS.recordBlend(&store, day: "2026-12-12", stat: stat, fallback: false)
        XCTAssertEqual(index, 0)
        let e = try XCTUnwrap(store["2026-12-12"]?.blend.first)
        XCTAssertEqual(e, BlendEntry(kind: "bass", lenS: 8, beatmatch: true, bpmA: 120, bpmB: 124, keyA: "8A", keyB: "5B",
                                     pitchShift: 1, rating: nil, fallback: false))
        for _ in 0 ..< 400 { DS.recordBlend(&store, day: "2026-12-12", stat: stat, fallback: false) }
        XCTAssertEqual(store["2026-12-12"]?.blend.count, 300)
        XCTAssertNil(DS.recordBlend(&store, day: "2026-12-12", stat: stat, fallback: false))
    }

    func testBlendClampsAndFallback() {
        let wild = TransitionStat(kind: "Weird Kind", lenSec: 500, beatmatch: false, bpmA: 0, bpmB: nil, keyA: 99, keyB: nil, shift: -30)
        let e = DS.blendEntry(wild, fallback: true)
        XCTAssertEqual(e.kind, "weird_kind")
        XCTAssertEqual(e.lenS, 120)
        XCTAssertEqual(e.pitchShift, -12)
        XCTAssertNil(e.bpmA)
        XCTAssertNil(e.keyA)
        XCTAssertTrue(e.fallback)
        XCTAssertEqual(DS.blendEntry(.none, fallback: true).kind, "none")
        XCTAssertEqual(DS.blendEntry(TransitionStat(kind: "x", lenSec: .nan, beatmatch: false, bpmA: nil, bpmB: nil, keyA: nil, keyB: nil, shift: .infinity), fallback: false).lenS, 0)
    }

    func testRatingFillsRecordOnce() {
        var store: DS.Store = [:]
        let i = DS.recordBlend(&store, day: "2026-12-12", stat: stat, fallback: false) ?? -1
        XCTAssertTrue(DS.rateBlend(&store, day: "2026-12-12", index: i, score: -1))
        XCTAssertEqual(store["2026-12-12"]?.blend[0].rating, -1)
        XCTAssertFalse(DS.rateBlend(&store, day: "2026-12-12", index: 5, score: 1), "записи нет")
        XCTAssertFalse(DS.rateBlend(&store, day: "2026-12-11", index: 0, score: 1), "дня нет")
        XCTAssertFalse(DS.rateBlend(&store, day: "2026-12-12", index: 0, score: 3), "оценка только ±1")
    }

    // MARK: дни

    func testAgeDaysAndDayKey() {
        XCTAssertEqual(DS.ageDays("2026-12-12", today: "2026-12-13"), 1)
        XCTAssertEqual(DS.ageDays("2026-12-13", today: "2026-12-13"), 0)
        XCTAssertEqual(DS.ageDays("2026-11-30", today: "2026-12-02"), 2)
        XCTAssertEqual(DS.ageDays("2025-12-31", today: "2026-01-01"), 1)
        XCTAssertNil(DS.ageDays("2026-12-1", today: "2026-12-13"))
        XCTAssertNil(DS.ageDays("2026-13-01", today: "2026-12-13"))
        XCTAssertNil(DS.ageDays("мусор", today: "2026-12-13"))
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = TimeZone(identifier: "UTC")!
        let date = cal.date(from: DateComponents(year: 2026, month: 3, day: 5, hour: 12))!
        XCTAssertEqual(DS.dayKey(date, calendar: cal), "2026-03-05")
        // системный календарь не григорианский — год всё равно 2026 (иначе сервер отвечал бы 422 каждый день)
        for id in [Calendar.Identifier.buddhist, .japanese, .islamic, .hebrew] {
            var other = Calendar(identifier: id)
            other.timeZone = TimeZone(identifier: "UTC")!
            XCTAssertEqual(DS.dayKey(date, calendar: other), "2026-03-05", "\(id)")
        }
        XCTAssertTrue(DS.dayKey(Date()).hasPrefix("20"))
        XCTAssertTrue(DS.isDay(DS.dayKey(Date(), calendar: Calendar(identifier: .buddhist))))
        // часовой пояс календаря учитывается
        var tokyo = Calendar(identifier: .gregorian)
        tokyo.timeZone = TimeZone(identifier: "Asia/Tokyo")!
        XCTAssertEqual(DS.dayKey(date, calendar: tokyo), "2026-03-05")
        let lateUTC = cal.date(from: DateComponents(year: 2026, month: 3, day: 5, hour: 20))!
        XCTAssertEqual(DS.dayKey(lateUTC, calendar: tokyo), "2026-03-06")
    }

    func testDaysToSendAreFinishedNonEmptyAndNotOlderThanSix() {
        var store: DS.Store = [:]
        let days = ["2026-12-13", "2026-12-12", "2026-12-07", "2026-12-06", "2026-12-05", "2026-12-10"]
        for d in days { DS.recordServed(&store, day: d, mode: "own") }
        DS.recordServed(&store, day: "2026-12-11", mode: "own", n: 0) // пустая сводка
        XCTAssertEqual(DS.daysToSend(store, today: "2026-12-13"), ["2026-12-07", "2026-12-10", "2026-12-12"])
    }

    func testPruneDropsOldAndBroken() {
        var store: DS.Store = ["2026-12-13": DaySummary(), "2026-12-07": DaySummary(), "2026-12-06": DaySummary(), "x": DaySummary()]
        XCTAssertTrue(DS.pruneStore(&store, today: "2026-12-13"))
        XCTAssertEqual(Set(store.keys), ["2026-12-13", "2026-12-07"])
        XCTAssertFalse(DS.pruneStore(&store, today: "2026-12-13"))
    }

    // MARK: тело запроса

    func testBodyFollowsContract() throws {
        var store: DS.Store = [:]
        DS.recordServed(&store, day: "2026-12-12", mode: "own", n: 2)
        DS.recordTrackEnd(&store, day: "2026-12-12", input(10_000, ref: "sc:9", bpm: 128, key: 21, genre: "House"))
        DS.recordBlend(&store, day: "2026-12-12", stat: stat, fallback: false)
        let body = try XCTUnwrap(DS.buildBody(day: "2026-12-12", try XCTUnwrap(store["2026-12-12"]), appVersion: "0.6.0"))
        let data = try APIClient.encoder.encode(body)
        let json = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
        XCTAssertEqual(json["v"] as? Int, 1)
        XCTAssertEqual(json["platform"] as? String, "ios")
        XCTAssertEqual(json["app_version"] as? String, "0.6.0")
        XCTAssertEqual(json["day"] as? String, "2026-12-12")
        let mix = try XCTUnwrap(json["mix"] as? [String: Any])
        XCTAssertEqual((mix["modes"] as? [String: [String: Int]])?["own"], ["served": 2, "skipped": 1, "finished": 0])
        let track = try XCTUnwrap((mix["tracks"] as? [[String: Any]])?.first)
        XCTAssertEqual(Set(track.keys), ["mode", "outcome", "bpm", "key", "genre", "source"])
        XCTAssertEqual(track["genre"] as? String, "house")
        XCTAssertEqual(track["key"] as? String, "8A")
        let blend = try XCTUnwrap((json["blend"] as? [[String: Any]])?.first)
        XCTAssertEqual(Set(blend.keys), ["kind", "len_s", "beatmatch", "bpm_a", "bpm_b", "key_a", "key_b", "pitch_shift", "rating", "fallback"])
        XCTAssertTrue(blend["rating"] is NSNull)
        XCTAssertEqual(json.count, 6)
    }

    func testBodyOmitsEmptyPartsAndEmptyDay() throws {
        var store: DS.Store = [:]
        DS.recordBlend(&store, day: "2026-12-12", stat: stat, fallback: true)
        let onlyBlend = try XCTUnwrap(DS.buildBody(day: "2026-12-12", try XCTUnwrap(store["2026-12-12"]), appVersion: "1"))
        XCTAssertNil(onlyBlend.mix)
        XCTAssertEqual(onlyBlend.blend?.count, 1)
        XCTAssertNil(DS.buildBody(day: "2026-12-12", DaySummary(), appVersion: "1"))
        XCTAssertNil(DS.buildBody(day: "2026-12-1", try XCTUnwrap(store["2026-12-12"]), appVersion: "1"))
    }

    // MARK: разбор сохранённого

    func testStoreRoundTripAndGarbage() throws {
        var store: DS.Store = [:]
        DS.recordServed(&store, day: "2026-12-12", mode: "own")
        DS.recordTrackEnd(&store, day: "2026-12-12", input(10_000, bpm: 100, key: 3))
        DS.recordBlend(&store, day: "2026-12-12", stat: stat, fallback: false)
        let back = DS.parseStore(DS.encodeStore(store))
        XCTAssertEqual(back, store)
        XCTAssertEqual(DS.parseStore(nil), [:])
        XCTAssertEqual(DS.parseStore(Data()), [:])
        XCTAssertEqual(DS.parseStore(Data("не json".utf8)), [:])
        XCTAssertEqual(DS.parseStore(Data("[1,2]".utf8)), [:])
    }

    func testParseDropsBadDaysAndBadEntries() {
        let raw = """
        {"2026-12-12": {"modes": {"own": {"served": 2, "skipped": -4, "finished": 1}, "Bad Mode": {"served": 1, "skipped": 0, "finished": 0}},
                        "tracks": [{"mode": "own", "outcome": "finish", "bpm": 0, "key": "13A", "genre": "  ", "source": "zzz"},
                                   {"mode": "own", "outcome": "wat"}, {"mode": "BAD", "outcome": "skip"}, 5],
                        "blend": [{"kind": "echo", "len_s": 999, "pitch_shift": 50, "rating": 7, "key_a": "8A"}, {"len_s": 3}]},
         "вчера": {"modes": {}}, "2026-12-11": "мусор"}
        """
        let store = DS.parseStore(Data(raw.utf8))
        XCTAssertEqual(Set(store.keys), ["2026-12-12", "2026-12-11"])
        XCTAssertEqual(store["2026-12-11"], DaySummary())
        let day = store["2026-12-12"]
        XCTAssertEqual(day?.modes, ["own": ModeCount(served: 2, skipped: 0, finished: 1)])
        XCTAssertEqual(day?.tracks, [TrackEntry(mode: "own", outcome: .finish, bpm: nil, key: nil, genre: nil, source: .other)])
        XCTAssertEqual(day?.blend.count, 1)
        XCTAssertEqual(day?.blend.first?.lenS, 120)
        XCTAssertEqual(day?.blend.first?.pitchShift, 12)
        XCTAssertNil(day?.blend.first?.rating)
        XCTAssertEqual(day?.blend.first?.keyA, "8A")
    }

    func testFractionalCountersAreFloored() {
        let raw = #"{"2026-12-12": {"modes": {"own": {"served": 2.7, "skipped": 1.2, "finished": -0.5}, "fun": {"served": "x"}}}}"#
        let day = DS.parseStore(Data(raw.utf8))["2026-12-12"]
        XCTAssertEqual(day?.modes["own"], ModeCount(served: 2, skipped: 1, finished: 0), "дробное — вниз, а не выбрасываем режим")
        XCTAssertEqual(day?.modes["fun"], ModeCount(), "мусор в счётчике — ноль")
    }

    func testParseCapsCounts() throws {
        var store: DS.Store = [:]
        store["2026-12-12"] = DaySummary(
            modes: Dictionary(uniqueKeysWithValues: (0 ..< 20).map { ("m\($0)", ModeCount(served: 1)) }),
            tracks: Array(repeating: TrackEntry(mode: "own", outcome: .skip), count: 600),
            blend: Array(repeating: BlendEntry(kind: "bass", lenS: 1, beatmatch: false, bpmA: nil, bpmB: nil, keyA: nil, keyB: nil,
                                               pitchShift: 0, rating: nil, fallback: false), count: 400)
        )
        let day = try XCTUnwrap(DS.parseStore(DS.encodeStore(store))["2026-12-12"])
        XCTAssertEqual(day.modes.count, 16)
        XCTAssertEqual(day.tracks.count, 500)
        XCTAssertEqual(day.blend.count, 300)
    }

    // MARK: отправка

    func testFlushSendsOldestFirstAndErasesAcceptedDays() async {
        var store: DS.Store = [:]
        for d in ["2026-12-12", "2026-12-10", "2026-12-13"] { DS.recordServed(&store, day: d, mode: "own") }
        let out = Outbox()
        let result = await DS.flush(store, today: "2026-12-13", appVersion: "0.6.0") { try out.send($0) }
        XCTAssertEqual(out.bodies.map(\.day), ["2026-12-10", "2026-12-12"])
        XCTAssertEqual(result, DS.FlushResult(erase: ["2026-12-10", "2026-12-12"], sent: 2, stopped: false))
    }

    func testFlushStopsOnFirstErrorAndKeepsRest() async {
        var store: DS.Store = [:]
        for d in ["2026-12-10", "2026-12-11", "2026-12-12"] { DS.recordServed(&store, day: d, mode: "own") }
        let out = Outbox()
        out.failOn = ["2026-12-11"]
        let result = await DS.flush(store, today: "2026-12-13", appVersion: "0.6.0") { try out.send($0) }
        XCTAssertEqual(out.bodies.map(\.day), ["2026-12-10", "2026-12-11"], "на ошибке — стоп, третий день не пробуем")
        XCTAssertEqual(result, DS.FlushResult(erase: ["2026-12-10"], sent: 1, stopped: true))
    }

    func testFlushErasesOldAndEmptyPastDaysWithoutSending() async {
        var store: DS.Store = [:]
        DS.recordServed(&store, day: "2026-12-01", mode: "own") // старше недели
        DS.recordServed(&store, day: "2026-12-11", mode: "own", n: 0) // пустой прошедший
        DS.recordServed(&store, day: "2026-12-13", mode: "own", n: 0) // пустой сегодняшний — не трогаем
        store["мусор"] = DaySummary()
        let out = Outbox()
        let result = await DS.flush(store, today: "2026-12-13", appVersion: "1") { try out.send($0) }
        XCTAssertTrue(out.bodies.isEmpty)
        XCTAssertEqual(result.erase, ["2026-12-01", "2026-12-11", "мусор"])
        XCTAssertFalse(result.stopped)
    }

    func testDroppedStatuses() {
        for status in [400, 413, 422] { XCTAssertTrue(DS.isDropped(status: status), "\(status)") }
        for status in [200, 401, 403, 429, 500, 503, 0] { XCTAssertFalse(DS.isDropped(status: status), "\(status)") }
    }
}
