import XCTest
@testable import Sonar

@MainActor
final class ListeningJSONTests: XCTestCase {
    func testSplicePreservesUnknownMembersAndHandlesStringsUnicodeNestedArraysAndWhitespace() throws {
        let source = #"{ "outside": {"rows":[{"m":7}],"text":"слово ] \"rows\" { \\"}, "r\u006fws" : [ { "r":"a", "m":9, "future":["}" , {"p":"\\\"["}] }, {"r":"b","m":8} ], "tail":true }"#
        let data = Data(source.utf8)
        let update = Data(#"{"r":"a","m":1234,"s":[{"start":0,"end":1}]}"#.utf8)
        let changed = try XCTUnwrap(ListeningJSON.replace(data, array: "rows", count: 2, index: 0, element: update, fields: ["m", "s"]))
        let expected = source.replacingOccurrences(of: "\"m\":9", with: "\"m\":1234")
            .replacingOccurrences(of: #"}] }, {"r":"b""#, with: #"}] ,"s":[{"start":0,"end":1}]}, {"r":"b""#)
        XCTAssertEqual(String(decoding: changed, as: UTF8.self), expected)
        XCTAssertNoThrow(try JSONSerialization.jsonObject(with: changed))
        XCTAssertNil(ListeningJSON.replace(data, array: "rows", count: 1, index: 0, element: update))
        XCTAssertNil(ListeningJSON.replace(data, array: "rows", count: 2, index: 2, element: update))
        XCTAssertNil(ListeningJSON.replace(data, array: "rows", count: 2, index: 0, element: update, fields: ["missing"]))
    }

    func testDuplicateAliasesAndMalformedOrMissingArraysFallBack() {
        let element = Data("2".utf8)
        for original in [#"{"rows":[1],"r\u006fws":[1]}"#, #"{"rows":{"a":1}}"#, #"{"other":[1]}"#, #"{"rows":[{"s":"unfinished}]}"#] {
            XCTAssertNil(ListeningJSON.replace(Data(original.utf8), array: "rows", count: 1, index: 0, element: element))
        }
        XCTAssertNil(ListeningJSON.replace(Data(#"{"rows":[{"m":1,"\u006d":2}]}"#.utf8), array: "rows", count: 1, index: 0,
                                          element: Data(#"{"m":3}"#.utf8), fields: ["m"]))
    }

    func testAppendRetainsExactSuffixAndHandlesEmptyOrFullyPrunedArray() throws {
        let item = Data(#"{"value":"тест"}"#.utf8)
        let data = Data(#"{"other":[3,4],"signals" : [1, {"nested":["[","]"]}, 3 ],"tail":false}"#.utf8)
        let next = try XCTUnwrap(ListeningJSON.append(data, array: "signals", count: 3, drop: 1, element: item))
        XCTAssertEqual(String(decoding: next, as: UTF8.self), #"{"other":[3,4],"signals" : [{"nested":["[","]"]}, 3,{"value":"тест"}],"tail":false}"#)
        let only = try XCTUnwrap(ListeningJSON.append(data, array: "signals", count: 3, drop: 3, element: item))
        XCTAssertEqual(String(decoding: only, as: UTF8.self), #"{"other":[3,4],"signals" : [{"value":"тест"}],"tail":false}"#)
        let empty = try XCTUnwrap(ListeningJSON.append(Data(#"{"signals":[ ]}"#.utf8), array: "signals", count: 0, drop: 0, element: item))
        XCTAssertEqual(String(decoding: empty, as: UTF8.self), #"{"signals":[{"value":"тест"}]}"#)
        XCTAssertNil(ListeningJSON.append(data, array: "signals", count: 3, drop: 4, element: item))
    }

    func testRealPlayLogFinalizationKeepsOldFormatAndCorrectOccurrenceAfterEachReopen() throws {
        let dir = tempDirectory(), file = dir.appendingPathComponent("plays.json")
        defer { try? FileManager.default.removeItem(at: dir) }
        let track = makeTrack("sc:1", "A"), date = Date(timeIntervalSince1970: 1_800_000_000.125)
        let original = PlayLog(file: file)
        original.started(track, at: date, listenedMs: 30_000, occurrence: UUID())
        original.ended(track, listenedMs: 60_000, now: date)
        original.started(track, at: date, listenedMs: 30_000, occurrence: UUID())
        var object = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: file)) as? [String: Any])
        var rows = try XCTUnwrap(object["rows"] as? [[String: Any]])
        rows[1]["future"] = "сохранить [ ]"
        object["rows"] = rows
        object["unknown"] = ["v": 1]
        try JSONSerialization.data(withJSONObject: object, options: [.sortedKeys]).write(to: file)
        let log = PlayLog(file: file), old = log.originalRows
        let spans = [PlaySpan(start: date, end: date + 50)]
        for ms in [70_000, 90_000, 100_000] {
            log.ended(track, listenedMs: ms, now: date, spans: spans)
            // Такой же простой JSON читает предыдущая версия без миграции и sidecar.
            let disk = PlayLog(file: file)
            XCTAssertEqual(disk.originalRows[0], old[0])
            XCTAssertEqual(disk.originalRows[1].occurrence, old[1].occurrence)
            XCTAssertEqual(disk.originalRows[1].ms, ms)
            XCTAssertEqual(disk.originalRows[1].spans, spans)
            let current = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: file)) as? [String: Any])
            XCTAssertEqual((current["unknown"] as? [String: Int])?["v"], 1)
            XCTAssertEqual((current["rows"] as? [[String: Any]])?[1]["future"] as? String, "сохранить [ ]")
        }
        XCTAssertTrue(log.correct(index: 1, expected: log.read, ms: 10_000, excluded: true, now: date))
        XCTAssertEqual(PlayLog(file: file).rows.last?.ms, 10_000)
    }

    func testHistoryPrefixPruneAndNonprefixFallbackRetainExactSignalsAndRecent() throws {
        let dir = tempDirectory(), file = dir.appendingPathComponent("history.json")
        defer { try? FileManager.default.removeItem(at: dir) }
        let first = makeTrack("sc:1", "A"), second = makeTrack("sc:2", "B"), third = makeTrack("sc:3", "C")
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        var now = start
        let history = PlayHistory(file: file, now: { now })
        history.record(first)
        now += 10 * 86_400
        history.record(second)
        now = start + 181 * 86_400
        history.skipped(first)
        XCTAssertEqual(history.signals.map(\.ref), [second.ref, first.ref])
        let recent = history.recent
        XCTAssertEqual(PlayHistory(file: file).signals, history.signals)
        XCTAssertEqual(PlayHistory(file: file).recent, recent)
        // Время откатилось, старые записи теперь также находятся внутри массива.
        history.clear()
        now = start
        history.record(first)
        now = start + 10 * 86_400
        history.record(second)
        now = start
        history.record(third)
        now = start + 181 * 86_400
        history.skipped(first)
        XCTAssertEqual(history.signals.map(\.ref), [second.ref, first.ref])
        XCTAssertEqual(PlayHistory(file: file).signals, history.signals)
        XCTAssertEqual(PlayHistory(file: file).recent, history.recent)
    }

    func testFailureInvalidatesCachedBytesAndNextSuccessfulWriteKeepsBothChanges() throws {
        let dir = tempDirectory(), file = dir.appendingPathComponent("plays.json")
        defer { try? FileManager.default.removeItem(at: dir) }
        let log = PlayLog(file: file), a = makeTrack("sc:1", "A"), b = makeTrack("sc:2", "B")
        let date = Date()
        log.started(a, at: date, listenedMs: 30_000)
        log.started(b, at: date, listenedMs: 30_000)
        let initial = try Data(contentsOf: file)
        try FileManager.default.removeItem(at: file)
        try FileManager.default.createDirectory(at: file, withIntermediateDirectories: false)
        log.ended(a, listenedMs: 90_000, now: date)
        let beforeCorrection = log.rows
        XCTAssertFalse(log.correct(index: 0, expected: log.read, ms: 10_000, excluded: true, now: date))
        XCTAssertEqual(log.rows, beforeCorrection)
        try FileManager.default.removeItem(at: file)
        try initial.write(to: file)
        log.ended(b, listenedMs: 100_000, now: date)
        XCTAssertEqual(PlayLog(file: file).rows.map(\.ms), [90_000, 100_000])
    }

    func testRapidOwnerSwitchCorruptionAndPrivateSessionRemainScoped() throws {
        let dir = tempDirectory(), historyFile = dir.appendingPathComponent("history.json"), logFile = dir.appendingPathComponent("plays.json")
        defer { try? FileManager.default.removeItem(at: dir) }
        let a = ListeningOwner.account(String(repeating: "a", count: 64)), b = ListeningOwner.account(String(repeating: "b", count: 64))
        var owner = a
        let track = makeTrack("sc:1", "A"), date = Date(timeIntervalSince1970: 1_800_000_000), privacy = PrivateSession()
        let history = PlayHistory(file: historyFile, owner: { owner }, session: privacy, now: { date })
        let log = PlayLog(file: logFile, owner: { owner }); history.log = log
        history.record(track)
        history.ended(track, listenedMs: 180_000, manualSkip: false)
        let aSignals = history.signals, aRows = log.rows
        privacy.set(true)
        history.ended(track, listenedMs: 190_000, manualSkip: false)
        XCTAssertEqual(history.signals, aSignals)
        XCTAssertEqual(log.rows, aRows)
        privacy.set(false)
        owner = b
        XCTAssertTrue(history.signals.isEmpty && log.rows.isEmpty)
        history.record(makeTrack("sc:1", "B"))
        history.ended(makeTrack("sc:1", "B"), listenedMs: 185_000, manualSkip: false)
        owner = .unverified
        history.record(track)
        XCTAssertTrue(history.signals.isEmpty && log.rows.isEmpty)
        owner = a
        XCTAssertEqual(history.signals, aSignals)
        XCTAssertEqual(log.rows, aRows)
        owner = b
        XCTAssertEqual(log.rows.first?.artist, "B")
        XCTAssertEqual(log.rows.first?.ms, 185_000)
        let bad = try XCTUnwrap(b.directory(in: dir)).appendingPathComponent("plays.json")
        let bytes = Data("{".utf8); try bytes.write(to: bad)
        owner = a; _ = log.rows
        owner = b
        XCTAssertTrue(log.rows.isEmpty)
        log.clear()
        XCTAssertEqual(try Data(contentsOf: bad), bytes)
    }
}
