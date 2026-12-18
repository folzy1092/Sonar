import Foundation
import XCTest
@testable import Sonar

/// Повторы исполнителей волны (docs/WAVE_ARTIST_REPEATS.md): общий набор примеров `docs/fixtures/wave-repeats.tsv` (тот
/// же читают ПК и Android) и настоящий отбор `WaveMath.pick` — жалоба «один артист в 7 из 10», 40 выдач со всеми окнами
/// по 10, стык порций, источники, «Чаще» и любимые, узкий пул, повторный старт, волна по треку.
final class WaveRepeatsTests: XCTestCase {
    private let zero: () -> Double = { 0 }

    private func keysOf(_ spec: String) -> WaveRepeats.Keys {
        guard spec != "-" else { return .none }
        let parts = spec.split(separator: "|").map(String.init)
        return WaveRepeats.Keys(strong: parts.filter { !$0.hasPrefix("~") },
                                weak: parts.filter { $0.hasPrefix("~") }.map { String($0.dropFirst()) })
    }

    private func rows(_ kind: String) throws -> [[String]] {
        let url = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../docs/fixtures/wave-repeats.tsv")
        let fixture = try String(contentsOf: url, encoding: .utf8)
        // пустых полей в наборе нет («-»), так что split без пустых кусков безопасен
        return fixture.split(separator: "\n").filter { !$0.hasPrefix("#") }
            .map { $0.split(separator: "\t").map(String.init) }
            .filter { $0.first == kind }
    }

    func testFixtureKeys() throws {
        let rows = try rows("keys")
        XCTAssertGreaterThanOrEqual(rows.count, 20)
        for r in rows {
            let artists = r[3] == "-" ? [] : r[3].split(separator: "|").map(String.init)
            let got = Set(WaveRepeats.keys(reference: r[1], artist: r[2], artists: artists, title: r[4]).flat)
            XCTAssertEqual(got, Set(r[5].split(separator: "|").map(String.init)), r.joined(separator: " "))
        }
    }

    func testFixtureOrder() throws {
        let rows = try rows("order")
        XCTAssertGreaterThanOrEqual(rows.count, 7)
        for r in rows {
            let history = r[2] == "-" ? [] : r[2].split(separator: ";").map { keysOf(String($0)) }
            let exempt: Set<String> = r[3] == "-" ? [] : Set(r[3].split(separator: "|").map(String.init))
            let cands = r[4].split(separator: ";").map { keysOf(String($0)) }
            let rules = WaveRepeats.Repeats(history: history, exempt: exempt)
            let out = rules.arrange(cands, n: Int(r[5])!)
            XCTAssertEqual(out, r[6].split(separator: ",").map { Int($0)! }, r[1])
            let rest = cands.indices.filter { !out.contains($0) }.map { cands[$0] }
            let stats = rules.audit(out.map { cands[$0] }, rest: rest)
            XCTAssertEqual(stats.relaxedGap, Int(r[7])!, r[1])
            XCTAssertEqual(stats.relaxedCap, Int(r[8])!, r[1])
            XCTAssertEqual(stats.blocked, 0, r[1])
        }
    }

    func testLevelsGapThenCap() {
        let x = keysOf("x"), a = keysOf("a")
        let rules = WaveRepeats.Repeats(history: [x, a])
        XCTAssertEqual(rules.cost([], x), WaveRepeats.Cost(level: 1, penalty: 2), "между x один трек — только интервал")
        XCTAssertEqual(rules.cost([keysOf("b"), keysOf("c")], x).level, 0, "три других — можно")
        let six = ["b", "c", "x", "d", "e", "f"].map(keysOf)
        XCTAssertEqual(rules.cost(six, x).level, 2)
        XCTAssertEqual(WaveRepeats.Repeats(history: [x], on: false).cost([], x), WaveRepeats.Cost())
        XCTAssertEqual(WaveRepeats.Repeats(history: Array(repeating: a, count: 30)).history.count, 9, "хватает хвоста окна")
    }

    // Настоящий отбор

    private func tr(_ ref: String, _ artist: String, _ artists: [String], _ title: String) -> Track {
        Track(ref: ref, title: title, artist: artist,
              artists: artists.map { ArtistRef(ref: "a:\($0)", name: $0, avatarURL: nil) },
              album: nil, durationMs: 180_000, coverURL: nil, url: nil, explicit: false, available: true, plays: nil, tags: nil)
    }

    /// Семь появлений OBLADAET у разных основных исполнителей и загрузчиков — все формы из жалобы.
    private func xForms(_ tag: String) -> [Track] {
        [tr("ym:\(tag)1", "OBLADAET", ["OBLADAET"], "Трек 1"),
         tr("ym:\(tag)2", "Другой", ["Другой", "OBLADAET"], "Трек 2"),
         tr("sc:\(tag)3", "Русская Рэп-Сцена", [], "OBLADAET - Трек 3"),
         tr("sc:\(tag)4", "KILL ME, OBLADAET", [], "Трек 4"),
         tr("sc:\(tag)5", "Другой2 feat. OBLADAET", [], "Трек 5"),
         tr("ym:\(tag)6", "Y", ["Y"], "Трек 6 (feat. OBLADAET)"),
         tr("yt:\(tag)7", "Rap Channel", [], "OBLADAET - Трек 7")]
    }

    private func others(_ prefix: String, _ n: Int) -> [Track] {
        (0..<n).map { tr("ym:\(prefix)\($0)", "\(prefix) artist \($0)", [], "Song \($0)") }
    }

    /// Первые `top` — с четырьмя голосами (выше в рейтинге). Сид у каждого свой — лимит «4 от сида» не вмешивается.
    private func originFor(_ tracks: [Track], top: Int) -> WaveOrigin {
        var o = WaveOrigin()
        for (i, t) in tracks.enumerated() {
            for _ in 0..<(i < top ? 4 : 1) { o.add(seed: "s\(i)", list: [t], live: false) }
        }
        return o
    }

    private func isX(_ t: Track) -> Bool { WaveRepeats.keys(t).all.contains("obladaet") }

    private func xPerWindow(_ seq: [Track]) -> Int {
        seq.indices.map { s in seq[s..<min(s + WaveRepeats.window, seq.count)].filter(isX).count }.max() ?? 0
    }

    /// `portions` порций подряд, как MyWave: выданное — в `exclude` и в сессию (история через стык порций).
    private func simulate(_ pool: [Track], _ origin: WaveOrigin, _ filter: WaveFilter, portions: Int, on: Bool = true,
                          taste: Taste = Taste(), seed: Track? = nil) -> (seq: [Track], stats: WaveRepeats.Stats) {
        var session = WaveSession(seed: seed)
        var seq: [Track] = []
        var total = WaveRepeats.Stats()
        for _ in 0..<portions {
            var f = filter
            f.exclude = session.served
            var stats = WaveRepeats.Stats()
            let out = WaveMath.pick(pool, taste: taste, origin: origin, session: session, filter: f, noise: zero,
                                    onStats: { stats = $0 }, rules: on ? nil : WaveRepeats.Repeats(on: false))
            if out.isEmpty { break }
            total = total + stats
            for t in out { session.serve(t) }
            seq += out
        }
        return (seq, total)
    }

    private let filters: [(String, WaveFilter)] = [("по рейтингу", WaveFilter()), ("«Новое» средне", WaveFilter(discovery: .medium))]

    func testSevenOfTenReproducedBeforeAndTwoAfter() {
        let pool = xForms("x") + others("a", 3) + others("alt", 20)
        let origin = originFor(pool, top: 10)
        for (name, filter) in filters {
            let before = simulate(pool, origin, filter, portions: 1, on: false)
            XCTAssertEqual(before.seq.count, 10, name)
            XCTAssertGreaterThanOrEqual(before.seq.filter(isX).count, 7, "\(name): до правки один артист в 7 из 10")
            let after = simulate(pool, origin, filter, portions: 1)
            XCTAssertEqual(after.seq.count, 10, name)
            XCTAssertLessThanOrEqual(xPerWindow(after.seq), 2, "\(name): после — не больше двух на окно")
            XCTAssertEqual(after.stats, WaveRepeats.Stats(), "\(name): альтернатив хватает — без ослаблений")
        }
    }

    /// Разные источники, второй частый артист Y, ложные совпадения (ремикс, упоминание в названии) и много других.
    private func bigPool() -> ([Track], WaveOrigin) {
        var top = ["p", "q", "r"].flatMap(xForms)
        top += (0..<6).map { tr("ym:y\($0)", "Y", ["Y"], "Y song \($0)") }
        top.append(tr("ym:fp1", "Z1", ["Z1"], "Love Is Here (OBLADAET Remix)"))
        top.append(tr("sc:fp2", "Z2", [], "Track about OBLADAET"))
        let pool = top + others("o", 60)
        return (pool, originFor(pool, top: top.count))
    }

    func testFortyTracksEveryWindowOfTen() {
        let (pool, origin) = bigPool()
        XCTAssertFalse(isX(pool.first { $0.ref == "ym:fp1" }!), "ремикс в скобках — не OBLADAET")
        XCTAssertFalse(isX(pool.first { $0.ref == "sc:fp2" }!), "упоминание в названии — не OBLADAET")
        for (name, filter) in filters {
            let run = simulate(pool, origin, filter, portions: 4)
            XCTAssertEqual(run.seq.count, 40, name)
            XCTAssertEqual(WaveRepeats.violations(run.seq.map { WaveRepeats.keys($0) }, exempt: []), 0, "\(name): все окна, все стыки")
            XCTAssertLessThanOrEqual(xPerWindow(run.seq), 2, name)
            XCTAssertEqual(run.stats, WaveRepeats.Stats(), name)
            XCTAssertEqual(Set(run.seq.map(\.ref)).count, run.seq.count, "\(name): ref не повторяется")
        }
    }

    func testLikedAndMoreStayInsideLimits() {
        let (pool, origin) = bigPool()
        // «Чаще» OBLADAET и его треки — «забытые любимые»: оценка выше, лимит тот же
        let taste = Taste(artistPref: ["obladaet": 1])
        let forgotten = Set(pool.filter(isX).map(\.ref))
        for (name, base) in filters {
            var filter = base
            filter.forgotten = forgotten
            let run = simulate(pool, origin, filter, portions: 4, taste: taste)
            XCTAssertEqual(run.seq.count, 40, name)
            XCTAssertEqual(WaveRepeats.violations(run.seq.map { WaveRepeats.keys($0) }, exempt: []), 0, name)
            XCTAssertEqual(run.seq.prefix(10).filter(isX).count, 2, "\(name): «Чаще» работает — два раза в первых десяти")
        }
    }

    func testNarrowPoolRelaxesGapThenCapAndKeepsLength() {
        // 8 OBLADAET и 4 других — правило выполнить нельзя: порция не короче, ослабления — нехватка альтернатив
        let pool = xForms("n") + [tr("ym:n8", "OBLADAET", ["OBLADAET"], "Трек 8")] + others("w", 4)
        let origin = originFor(pool, top: 8)
        for (name, filter) in filters {
            let before = simulate(pool, origin, filter, portions: 1, on: false)
            let after = simulate(pool, origin, filter, portions: 1)
            XCTAssertEqual(after.seq.count, before.seq.count, "\(name): длина порции не падает")
            XCTAssertGreaterThan(after.stats.relaxedGap + after.stats.relaxedCap, 0, name)
            XCTAssertEqual(after.stats.blocked, 0, "\(name): только нехватка альтернатив")
            let head = Array(after.seq.prefix(5))
            XCTAssertFalse(zip(head, head.dropFirst()).contains { isX($0) && isX($1) }, "\(name): пока есть другие — не подряд")
        }
    }

    func testRestartStartsCleanAndSeedWaveKeepsItsArtist() {
        let (pool, origin) = bigPool()
        let first = simulate(pool, origin, WaveFilter(), portions: 1)
        let again = simulate(pool, origin, WaveFilter(), portions: 1)
        XCTAssertEqual(first.seq.map(\.ref), again.seq.map(\.ref), "новая сессия — прошлая история не тянется")
        let seed = tr("ym:seed", "OBLADAET", ["OBLADAET"], "Сид")
        let wave = simulate(pool, origin, WaveFilter(), portions: 1, seed: seed)
        XCTAssertGreaterThan(xPerWindow(wave.seq), 2, "артист волны по треку — вне правила")
        XCTAssertEqual(WaveRepeats.violations(wave.seq.map { WaveRepeats.keys($0) }, exempt: ["obladaet"]), 0,
                       "к остальным правило применяется")
    }

    func testSessionHistoryGroupsByTrackAndReturnsUnplayed() {
        let x = xForms("h")
        var session = WaveSession()
        for t in x.prefix(3) { session.serve(t) }
        session.serve(x[0])
        XCTAssertEqual(session.repeatHistory.map { $0.ref }, ["ym:h1", "ym:h2", "sc:h3"], "повторная выдача — одна группа")
        session.unserve(x[2])
        XCTAssertEqual(session.repeatHistory.map { $0.ref }, ["ym:h1", "ym:h2"], "непрозвучавший — вне окна")
        XCTAssertEqual(session.repeats().cost([], WaveRepeats.keys(x[3])).level, 2, "соавтор и фит — тот же исполнитель")
        var seeded = WaveSession(seed: x[0])
        seeded.serve(x[1])
        XCTAssertEqual(seeded.repeats().cost([], WaveRepeats.keys(x[2])).level, 0, "волна по треку: его артист вне правила")
    }
}
