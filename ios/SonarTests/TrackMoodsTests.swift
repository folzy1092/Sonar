import SQLite3
import XCTest
@testable import Sonar

/// Свои теги настроения на треке — те же правила, что `track-moods.test.ts` и `store/track_moods.rs` на ПК.
@MainActor
final class TrackMoodsTests: XCTestCase {
    private let zero: () -> Double = { 0 }

    // MARK: - Ключи

    func testKeysMatchPC() {
        XCTAssertEqual(TrackMoods.keys, ["run", "work", "night", "sleep", "chill", "sad", "party"])
        for key in TrackMoods.keys {
            XCTAssertFalse(TrackMoods.modes(of: key).isEmpty, "\(key) без настроения волны")
            for mode in TrackMoods.modes(of: key) {
                XCTAssertNotNil(WaveMode(rawValue: mode), "\(key) → \(mode): такого настроения нет")
            }
        }
        XCTAssertTrue(TrackMoods.fits("run", "hard"))
        XCTAssertFalse(TrackMoods.fits("run", "sleep"))
        XCTAssertFalse(TrackMoods.fits("nope", "hard"))
        XCTAssertGreaterThan(TrackMoods.ownFit, 2.2, "свой тег сильнее любого жанра")
    }

    func testNormalizeAndToggle() {
        XCTAssertEqual(TrackMoods.normalize(["party", "nope", "run", "run"]), ["run", "party"])
        let picked = ["night"]
        XCTAssertEqual(TrackMoods.toggle(picked, "run"), ["run", "night"])
        XCTAssertEqual(TrackMoods.toggle(["run", "night"], "run"), ["night"])
        XCTAssertEqual(picked, ["night"], "исходный список не тронут")
    }

    func testSyncValue() {
        XCTAssertEqual(TrackMoods.fromSync(.array([.string("gym"), .string("work"), .int(3)])), ["work"])
        XCTAssertEqual(TrackMoods.fromSync(.null), [])
        XCTAssertEqual(TrackMoods.toSync(["sleep", "run"]), .array([.string("run"), .string("sleep")]))
        XCTAssertEqual(TrackMoods.toSync([]), .null)
    }

    // MARK: - Хранилище

    func testLibraryKeepsMoodsAcrossRestart() {
        let file = tempDirectory().appendingPathComponent("library.json")
        let store = LibraryStore(file: file)
        store.rememberSource(.ym, for: "sc:1")
        store.rememberMoods(["night", "run", "nope"], for: "sc:1")
        XCTAssertEqual(store.moods(for: "sc:1"), ["run", "night"])

        let again = LibraryStore(file: file)
        XCTAssertEqual(again.moods(for: "sc:1"), ["run", "night"])
        again.rememberMoods([], for: "sc:1")
        XCTAssertEqual(LibraryStore(file: file).moods, [:])
        XCTAssertEqual(LibraryStore(file: file).source(for: "sc:1"), .ym, "снятие тегов не трогает «Играть из»")
    }

    func testOldDatabaseGetsMoodsColumn() throws {
        let url = tempDirectory().appendingPathComponent("old.sqlite")
        var raw: OpaquePointer?
        XCTAssertEqual(sqlite3_open(url.path, &raw), SQLITE_OK)
        let v1 = """
        CREATE TABLE likes (ref TEXT PRIMARY KEY, kind TEXT NOT NULL DEFAULT 'track', added_at INTEGER, pos INTEGER NOT NULL);
        CREATE TABLE tracks (ref TEXT PRIMARY KEY, title TEXT NOT NULL, artist TEXT NOT NULL, duration_ms INTEGER NOT NULL,
                             cover_url TEXT, json TEXT NOT NULL);
        CREATE TABLE track_prefs (ref TEXT PRIMARY KEY, speed REAL, sound_json TEXT, source TEXT);
        CREATE TABLE dislikes (ref TEXT PRIMARY KEY, added_at INTEGER);
        INSERT INTO track_prefs (ref, source) VALUES ('sc:1', 'ym');
        PRAGMA user_version = 1;
        """
        XCTAssertEqual(sqlite3_exec(raw, v1, nil, nil, nil), SQLITE_OK)
        sqlite3_close(raw)

        let db = try XCTUnwrap(LibraryDB(url: url))
        XCTAssertEqual(db.load().rows.sources, ["sc:1": "ym"], "старая запись на месте")
        var rows = db.load().rows
        rows.moods = ["sc:1": ["sad"]]
        XCTAssertTrue(db.save(rows))
        XCTAssertEqual(try XCTUnwrap(LibraryDB(url: url)).load().rows.moods, ["sc:1": ["sad"]])
    }

    // MARK: - Волна

    private func tagged(_ ref: String, _ tags: String?) -> Track {
        var track = makeTrack(ref, "A \(ref)")
        track.tags = tags
        return track
    }

    func testOwnTagBeatsGenre() {
        let lofi = tagged("sc:1", "lofi chill")
        XCTAssertLessThan(WaveMath.moodScore(.hard, lofi, own: [:]), 0, "по жанру — не жёсткое")
        XCTAssertEqual(WaveMath.moodScore(.hard, lofi, own: ["sc:1": ["run"]]), TrackMoods.ownFit, "свой тег сильнее жанра")
        XCTAssertEqual(WaveMath.moodScore(.calm, lofi, own: ["sc:1": ["run"]]), TrackMoods.ownMiss, "тег про другое")
        XCTAssertEqual(WaveMath.moodScore(.calm, lofi, own: [:]), WaveMath.moodFit(.calm, lofi), "без тегов — по жанру")
        XCTAssertEqual(WaveMath.moodScore(.own, lofi, own: ["sc:1": ["run"]]), 0, "«Обычное» — без настроения")
    }

    func testOwnMoodRefsSkipRecent() {
        let own = ["sc:2": ["night"], "sc:1": ["night", "run"], "sc:3": ["work"], "sc:4": ["night"]]
        XCTAssertEqual(WaveMath.ownMoodRefs(own, mode: .night, recent: ["sc:4"]), ["sc:1", "sc:2"])
        XCTAssertEqual(WaveMath.ownMoodRefs(own, mode: .own, recent: []), [])
    }

    func testPickLikedTrustsOwnTags() {
        let liked = [tagged("sc:1", "lofi chill"), tagged("sc:2", "phonk drift")]
        var session = WaveSession()
        session.mode = .hard
        var taste = Taste()
        taste.ownMoods = ["sc:1": ["run"], "sc:2": ["sleep"]]
        let out = WaveMath.pickLiked(liked, taste: taste, session: session, filter: WaveFilter(),
                                     playedMonth: [], k: 3, noise: zero)
        XCTAssertEqual(out.map(\.ref), ["sc:1"], "фонк с тегом «Сон» — мимо, lo-fi с «Бегом» — да")
    }

    // MARK: - Умные плейлисты

    func testSmartMoodCondition() throws {
        let list = [SmartCandidate(track: makeTrack("sc:1", "A"), addedAt: 0, moods: ["run"]),
                    SmartCandidate(track: makeTrack("sc:2", "B"), addedAt: 0)]
        let run = SmartRules(source: .liked, conditions: [.mood(op: .is, value: "run")])
        XCTAssertEqual(SmartEngine.evaluate(run, candidates: list, history: SmartHistory(rows: []), now: 0).map(\.ref), ["sc:1"])
        let notRun = SmartRules(source: .liked, conditions: [.mood(op: .not, value: "run")])
        XCTAssertEqual(SmartEngine.evaluate(notRun, candidates: list, history: SmartHistory(rows: []), now: 0).map(\.ref), ["sc:2"])
        XCTAssertEqual(SmartEngine.problem(SmartRules(source: .liked, conditions: [.mood(op: .is, value: "gym")])), "Выбери настроение")

        let pc = #"{"v":1,"source":{"kind":"liked"},"match":"all","conditions":[{"field":"mood","op":"not","value":"work"}]}"#
        let rules = try JSONDecoder().decode(SmartRules.self, from: Data(pc.utf8))
        XCTAssertEqual(rules.conditions, [.mood(op: .not, value: "work")])
        XCTAssertEqual(try JSONDecoder().decode(SmartRules.self, from: try JSONEncoder().encode(rules)), rules)
    }
}
