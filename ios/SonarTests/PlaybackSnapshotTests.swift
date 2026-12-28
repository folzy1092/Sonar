import XCTest
@testable import Sonar

/// Снимок очереди для восстановления после аварии (docs/RELIABILITY_7.md п.7) — те же случаи, что у Windows
/// `snapshot.test.ts` и `store/snapshot.rs`: формат v2, строгий разбор, две ячейки на аккаунт, попытки восстановления,
/// ближайший доступный трек, офлайн, старый файл, запоздалая запись.
final class PlaybackSnapshotTests: XCTestCase {
    private let account = "u_1"

    private func track(_ ref: String, durationMs: Int = 200_000, available: Bool = true) -> Track {
        Track(ref: ref, title: "Song \(ref)", artist: "A", artists: [ArtistRef(ref: "sca:1", name: "A", avatarURL: nil)],
              album: nil, durationMs: durationMs, coverURL: "https://c/\(ref).jpg", url: "https://stream/\(ref)?token=SECRET",
              explicit: false, available: available, plays: nil, tags: nil)
    }

    private func snapshot(count: Int = 5, pos: Int = 1, position: Double = 42) -> PlaybackSnapshot {
        PlaybackSnapshot(tracks: (0 ..< count).map { track("sc:\($0)") }, order: Array((0 ..< count).reversed()), pos: pos,
                         position: position, context: "Любимые", shuffle: true, repeatMode: .all, autoRefs: ["sc:3"])
    }

    private func encoded(_ snap: PlaybackSnapshot, account: String? = nil, seq: Int64 = 1) throws -> String {
        try XCTUnwrap(SnapshotCodec.encode(snap, account: account ?? self.account, seq: seq, savedAt: Date(timeIntervalSince1970: 1_800_000_000)))
    }

    private func jsonObject(_ text: String) throws -> [String: Any] {
        try XCTUnwrap(JSONSerialization.jsonObject(with: Data(text.utf8)) as? [String: Any])
    }

    private func json(_ object: [String: Any]) throws -> String {
        String(decoding: try JSONSerialization.data(withJSONObject: object), as: UTF8.self)
    }

    private func tempStore() -> PlaybackSnapshotStore {
        let dir = URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("snap-\(UUID().uuidString)")
        addTeardownBlock { try? FileManager.default.removeItem(at: dir) }
        return PlaybackSnapshotStore(root: dir.appendingPathComponent("player"), legacyFile: dir.appendingPathComponent("player-state.json"))
    }

    private func file(_ store: PlaybackSnapshotStore, _ name: String, account: String? = nil) -> URL {
        store.directory(account ?? self.account).appendingPathComponent(name)
    }

    // MARK: - Формат v2

    func testDiskRestartSecondCopyHistoryTailAndLateTapAfterShuffle() throws {
        let first = tempStore()
        let original = PlaybackSnapshot(
            tracks: ["sc:9", "sc:1", "sc:2", "sc:1", "sc:3", "sc:4"].map { track($0) },
            order: [1, 0, 2, 3, 5, 4], pos: 3, position: 42, context: "В дороге",
            shuffle: false, repeatMode: .off, autoRefs: ["sc:3"])
        XCTAssertTrue(try first.save(account: account, seq: 1, body: encoded(original)))
        // Читаем с диска через другой экземпляр. Первая запись пропадает в офлайне.
        let restarted = PlaybackSnapshotStore(root: first.root, legacyFile: first.legacyFile)
        let picked = SnapshotPick.pick(restarted.load(account: account), account: account)
        let saved = try XCTUnwrap(picked.snapshot)
        let q = try XCTUnwrap(SnapshotRestore.queue(tracks: saved.tracks, order: saved.order,
                                                    pos: saved.pos, offline: true, automatic: saved.automatic) {
            $0.ref != "sc:9"
        })
        XCTAssertFalse(q.moved)
        XCTAssertEqual(q.pos, 2)
        XCTAssertEqual(q.order, [0, 1, 2, 4, 3])
        XCTAssertEqual(q.order.map { q.tracks[$0].ref }, ["sc:1", "sc:2", "sc:1", "sc:4", "sc:3"])
        XCTAssertEqual(q.automatic, [3])
        let prior = QueueHistorySelection(queue: 10, trackIndex: q.order[0])
        let target = try XCTUnwrap(prior.target(queue: 10, order: q.order, pos: q.pos))
        XCTAssertEqual(target, 0)
        XCTAssertEqual(Array(q.order.dropFirst(target + 1)), [1, 2, 4, 3])
        let now = PlaybackLegacyOwnership.Selection(generation: 2, slot: 0, queue: 10,
                                                     trackIndex: q.order[q.pos], ref: "sc:1")
        let start = try XCTUnwrap(now.savedStart(ref: "sc:1", seconds: saved.position))
        XCTAssertEqual(start.target(for: now), 42)
        XCTAssertNil(start.target(for: .init(generation: 2, slot: 0, queue: 10,
                                              trackIndex: q.order[target], ref: "sc:1")))
        let shuffled = try XCTUnwrap(QueueMath.toggledOrder(q.order, pos: q.pos, shuffle: true))
        XCTAssertEqual(shuffled.order[shuffled.pos], q.order[q.pos])
        XCTAssertEqual(shuffled.order.sorted(), q.order.sorted())
        XCTAssertNil(prior.target(queue: 10, order: shuffled.order, pos: shuffled.pos))
        XCTAssertNil(prior.target(queue: 11, order: q.order, pos: q.pos))
    }

    func testRestoredStartBelongsToOneOccurrenceUntilLoad() throws {
        var snap = snapshot(count: 2, pos: 0, position: 42)
        snap.tracks[1] = track("sc:0")
        let back = try XCTUnwrap(SnapshotCodec.parse(try encoded(snap), account: account))
        let ref = try XCTUnwrap(back.current?.ref)
        func row(_ index: Int, queue: Int = 1, generation: Int = 7) -> PlaybackLegacyOwnership.Selection {
            .init(generation: generation, slot: 0, queue: queue, trackIndex: index, ref: back.tracks[index].ref)
        }
        let owner = row(back.order[back.pos])
        let saved = try XCTUnwrap(owner.savedStart(ref: ref, seconds: back.position))
        let shuffled = Array(back.order.reversed())
        XCTAssertEqual(saved.target(for: row(shuffled[1])), 42)
        XCTAssertNil(saved.target(for: row(back.order[1])))
        XCTAssertNil(saved.target(for: row(owner.trackIndex, queue: 2)))
        XCTAssertNil(saved.target(for: row(owner.trackIndex, generation: 8)))
        XCTAssertNil(owner.savedStart(ref: "sc:other", seconds: 42))
        XCTAssertNil(owner.savedStart(ref: ref, seconds: .nan))
        XCTAssertNil(owner.savedStart(ref: ref, seconds: -1))
        XCTAssertEqual(owner.savedStart(ref: ref, seconds: 0)?.target(for: owner), 0)
    }

    func testAutoplayOriginSurvivesDuplicateShuffleRestartAndOfflineRemap() throws {
        let snap = PlaybackSnapshot(tracks: [track("sc:0"), track("sc:1"), track("sc:1"), track("sc:3")],
                                    order: [0, 2, 1, 3], pos: 1, position: 9, context: "Тест",
                                    shuffle: true, repeatMode: .off, autoRefs: ["sc:1", "sc:3"], autoIndices: [1, 3])
        let raw = try encoded(snap)
        let back = try XCTUnwrap(SnapshotCodec.parse(raw, account: account))
        XCTAssertEqual(back.automatic, [1, 3])
        XCTAssertEqual(back.autoRefs, ["sc:3"], "старый клиент не должен перепутать две копии")
        XCTAssertEqual(QueueAutoplay.withoutUpcoming(back.order, pos: 0, automatic: back.automatic), [0, 2])
        XCTAssertEqual(back.trimmed(limit: 2).automatic, [0], "остались ручной индекс 2 и автоматический 1")
        let offline = try XCTUnwrap(SnapshotRestore.queue(tracks: back.tracks, order: back.order, pos: back.pos,
                                                         offline: true, automatic: back.automatic) { $0.ref != "sc:0" })
        XCTAssertEqual(offline.order, [1, 0, 2])
        XCTAssertEqual(offline.pos, 0)
        XCTAssertEqual(offline.automatic, [0, 2])
        XCTAssertEqual(QueueAutoplay.withoutUpcoming(offline.order, pos: offline.pos, automatic: offline.automatic), [1])

        var legacy = try jsonObject(raw)
        legacy.removeValue(forKey: "autoIndices")
        legacy["autoRefs"] = ["sc:1", "sc:3"]
        let old = try XCTUnwrap(SnapshotCodec.parse(try json(legacy), account: account))
        XCTAssertEqual(old.automatic, [3])
        XCTAssertTrue(old.trimmed(limit: 1).automatic.isEmpty, "не угадывать по ref после обрезки окна")
        legacy["autoIndices"] = [Int]()
        XCTAssertTrue(try XCTUnwrap(SnapshotCodec.parse(try json(legacy), account: account)).automatic.isEmpty)
        for invalid in [[1, 1], [-1], [4]] {
            legacy["autoIndices"] = invalid
            XCTAssertNil(SnapshotCodec.parse(try json(legacy), account: account))
        }

        let store = tempStore()
        XCTAssertTrue(try store.save(account: account, seq: 1, body: raw))
        var advanced = snap
        advanced.pos = 2
        advanced.position = 0
        XCTAssertTrue(try store.save(account: account, seq: 2, body: try encoded(advanced, seq: 2)))
        let load = store.load(account: account)
        let live = try XCTUnwrap(SnapshotPick.pick(load, account: account).snapshot)
        XCTAssertTrue(live.automatic.contains(live.order[live.pos]))
        let prior = try XCTUnwrap(SnapshotPick.pick(.init(cur: load.cur, prev: load.prev, attempts: 1), account: account).snapshot)
        XCTAssertFalse(prior.automatic.contains(prior.order[prior.pos]))
        XCTAssertEqual(prior.position, 9)
        XCTAssertNil(SnapshotPick.pick(load, account: "u_2").snapshot)
    }

    func testRoundTripKeepsOrderRepeatsAndSource() throws {
        var snap = snapshot()
        // один и тот же трек дважды: два разных места в списке
        snap.tracks.append(track("sc:0"))
        snap.order = [5, 4, 3, 2, 1, 0]
        snap.pos = 0
        snap.source = .mix
        let back = try XCTUnwrap(SnapshotCodec.parse(try encoded(snap), account: account))
        XCTAssertEqual(back.order, [5, 4, 3, 2, 1, 0])
        XCTAssertEqual(back.tracks.map(\.ref), ["sc:0", "sc:1", "sc:2", "sc:3", "sc:4", "sc:0"], "повтор трека — отдельное место")
        XCTAssertEqual(back.current?.ref, "sc:0")
        XCTAssertEqual(back.pos, 0)
        XCTAssertEqual(back.position, 42)
        XCTAssertEqual(back.context, "Любимые")
        XCTAssertTrue(back.shuffle)
        XCTAssertEqual(back.repeatMode, .all)
        XCTAssertEqual(back.autoRefs, ["sc:3"])
        XCTAssertEqual(back.source, .mix)
    }

    func testBodyHasVersionAccountSeqAndNoStreamUrlOrSecrets() throws {
        var snap = snapshot()
        snap.tracks[0].coverURL = "https://c/0.jpg?size=500&access_token=ABC&Signature=XYZ"
        let text = try encoded(snap, seq: 7)
        let body = try jsonObject(text)
        XCTAssertEqual(body["v"] as? Int, 2)
        XCTAssertEqual(body["account"] as? String, account)
        XCTAssertEqual(body["seq"] as? Int, 7)
        XCTAssertEqual(body["savedAt"] as? Int, 1_800_000_000_000)
        XCTAssertFalse(text.contains("SECRET"), "временный адрес потока не хранится")
        XCTAssertFalse(text.contains("stream"))
        XCTAssertFalse(text.contains("ABC"), "токен в адресе обложки вырезан")
        XCTAssertFalse(text.contains("XYZ"))
        XCTAssertTrue(text.contains("size=500"), "обычные параметры остаются")
        XCTAssertNil(try XCTUnwrap(SnapshotCodec.parse(text, account: account)).tracks[0].url)
    }

    func testEmptyOrBrokenQueueIsNotWritten() {
        let empty = PlaybackSnapshot(tracks: [], order: [], pos: 0, position: 0, context: "", shuffle: false, repeatMode: .off, autoRefs: [])
        XCTAssertNil(SnapshotCodec.encode(empty, account: account, seq: 1, savedAt: Date()))
        var broken = snapshot()
        broken.order = [0, 9]
        broken.pos = 0
        XCTAssertNil(SnapshotCodec.encode(broken, account: account, seq: 1, savedAt: Date()))
        XCTAssertNil(SnapshotCodec.encode(snapshot(), account: "", seq: 1, savedAt: Date()), "без аккаунта писать некуда")
    }

    func testLongQueueIsCutToWindowAroundCurrent() throws {
        let count = 3000
        let long = PlaybackSnapshot(tracks: (0 ..< count).map { track("sc:\($0)") }, order: Array(0 ..< count), pos: 1000,
                                    position: 5, context: "Волна", shuffle: false, repeatMode: .off, autoRefs: ["sc:0", "sc:1100"],
                                    source: .wave)
        let back = try XCTUnwrap(SnapshotCodec.parse(try encoded(long), account: account))
        XCTAssertEqual(back.order.count, 2000)
        XCTAssertEqual(back.pos, 50)
        XCTAssertEqual(back.tracks.last?.ref, "sc:2949")
        XCTAssertEqual(back.current?.ref, "sc:1000")
        XCTAssertEqual(back.tracks.first?.ref, "sc:950")
        XCTAssertEqual(back.autoRefs, ["sc:1100"])
        XCTAssertEqual(back.source, .wave)
    }

    func testWindowBoundariesAndCurrentInShuffledQueue() throws {
        for (count, pos, expectedPos) in [(500, 0, 0), (2000, 1999, 1999), (2001, 2000, 1999), (3000, 0, 0)] {
            let original = snapshot(count: count, pos: pos)
            let back = try XCTUnwrap(SnapshotCodec.parse(try encoded(original), account: account))
            XCTAssertEqual(back.order.count, min(2000, count))
            XCTAssertEqual(back.current?.ref, original.current?.ref)
            XCTAssertEqual(back.pos, expectedPos)
            let from = pos - expectedPos
            let expected = original.order[from ..< from + back.order.count].map { original.tracks[$0].ref }
            XCTAssertEqual(back.order.map { back.tracks[$0].ref }, expected)
        }
    }

    func testOversizedMetadataShrinksTheWindowNotTheCurrentTrack() throws {
        var original = snapshot(count: 2000, pos: 700)
        let title = String(repeating: "я", count: 1100)
        for i in original.tracks.indices { original.tracks[i].title = title }
        let raw = try encoded(original)
        XCTAssertLessThanOrEqual(raw.utf8.count, SnapshotCodec.maxBodyBytes)
        let back = try XCTUnwrap(SnapshotCodec.parse(raw, account: account))
        XCTAssertLessThan(back.order.count, 2000)
        XCTAssertGreaterThan(back.order.count, 1000)
        XCTAssertEqual(back.current, original.current.map(SnapshotCodec.sanitized))
        XCTAssertEqual(back.position, original.position)
        let from = original.pos - back.pos
        let expected = original.order[from ..< from + back.order.count].map { original.tracks[$0].ref }
        XCTAssertEqual(back.order.map { back.tracks[$0].ref }, expected)
    }

    func testOneTrackOverByteLimitIsDistinguishedFromAnEmptyQueue() {
        var oversized = snapshot(count: 1, pos: 0)
        oversized.tracks[0].title = String(repeating: "x", count: SnapshotCodec.maxBodyBytes + 1)
        XCTAssertThrowsError(try SnapshotCodec.encodeFitting(oversized, account: account, seq: 1, savedAt: Date())) {
            XCTAssertEqual($0 as? SnapshotCodec.EncodingError, .tooLarge)
        }
    }

    func testWriteRejectsTheSameInvalidQueueAsRead() throws {
        let now = Date()
        var snap = snapshot()
        let current = snap.order[snap.pos]
        let other = try XCTUnwrap(snap.order.first { $0 != current })
        snap.tracks[other].durationMs = -1
        XCTAssertThrowsError(try SnapshotCodec.encodeFitting(snap, account: account, seq: 1, savedAt: now)) {
            XCTAssertEqual($0 as? SnapshotCodec.EncodingError, .invalidSnapshot)
        }
        snap.tracks[other].durationMs = 0
        snap.tracks[other].ref = ""
        XCTAssertNil(SnapshotCodec.encode(snap, account: account, seq: 1, savedAt: now))
        snap.tracks[other].ref = snap.tracks[current].ref
        let body = try encoded(snap)
        let back = try XCTUnwrap(SnapshotCodec.parse(body, account: account))
        XCTAssertEqual(back.order.count, snap.order.count, "одинаковый трек с разными индексами допустим")
        XCTAssertEqual(back.tracks.filter { $0.ref == snap.tracks[current].ref }.count, 2)
        XCTAssertEqual(back.tracks.filter { $0.durationMs == 0 }.count, 1, "неизвестная длина допустима")
        snap.order.append(snap.order[snap.pos])
        XCTAssertNil(SnapshotCodec.encode(snap, account: account, seq: 1, savedAt: now), "один индекс дважды недопустим")
        XCTAssertNil(SnapshotCodec.encode(snapshot(), account: account, seq: -1, savedAt: now))
    }

    func testPositionIsClampedToTrackLengthOnWrite() throws {
        var snap = snapshot()
        snap.position = 9_999
        let back = try XCTUnwrap(SnapshotCodec.parse(try encoded(snap), account: account))
        XCTAssertEqual(back.position, 200, "AVPlayer насчитал лишнего — снимок не теряем")
        snap.position = -5
        XCTAssertEqual(try XCTUnwrap(SnapshotCodec.parse(try encoded(snap), account: account)).position, 0)
        snap.position = .nan
        XCTAssertEqual(try XCTUnwrap(SnapshotCodec.parse(try encoded(snap), account: account)).position, 0)
    }

    func testStrictParseRejectsBrokenBodies() throws {
        let good = try encoded(snapshot())
        XCTAssertNotNil(SnapshotCodec.parse(good, account: account))
        XCTAssertNil(SnapshotCodec.parse(nil, account: account))
        XCTAssertNil(SnapshotCodec.parse("", account: account))
        XCTAssertNil(SnapshotCodec.parse("{не json", account: account), "битый JSON")
        XCTAssertNil(SnapshotCodec.parse(String(good.dropLast(20)), account: account), "обрезанное тело")
        XCTAssertNil(SnapshotCodec.parse(good, account: "u_2"), "чужой аккаунт")

        func mutated(_ change: (inout [String: Any]) -> Void) throws -> String {
            var body = try jsonObject(good)
            change(&body)
            return try json(body)
        }
        XCTAssertNil(SnapshotCodec.parse(try mutated { $0["v"] = 1 }, account: account), "версия 1")
        XCTAssertNil(SnapshotCodec.parse(try mutated { $0["v"] = 3 }, account: account), "версия из будущего")
        XCTAssertNil(SnapshotCodec.parse(try mutated { $0["order"] = [0, 1, 2, 9] }, account: account), "индекс мимо списка")
        XCTAssertNil(SnapshotCodec.parse(try mutated { $0["order"] = [0, 1, -1] }, account: account), "отрицательный индекс")
        XCTAssertNil(SnapshotCodec.parse(try mutated { $0["order"] = [0, 1, 1] }, account: account), "индекс дважды")
        XCTAssertNil(SnapshotCodec.parse(try mutated { $0["order"] = [] }, account: account), "пустой порядок")
        XCTAssertNil(SnapshotCodec.parse(try mutated { $0["pos"] = 5 }, account: account), "позиция за порядком")
        XCTAssertNil(SnapshotCodec.parse(try mutated { $0["pos"] = -1 }, account: account))
        XCTAssertNil(SnapshotCodec.parse(try mutated { $0["position"] = -1 }, account: account), "секунда меньше нуля")
        XCTAssertNil(SnapshotCodec.parse(try mutated { $0["position"] = 201 }, account: account), "секунда дальше длины трека")
        XCTAssertNil(SnapshotCodec.parse(try mutated { $0["tracks"] = [] }, account: account), "нет треков")
        XCTAssertNil(SnapshotCodec.parse(try mutated { $0["repeatMode"] = "forever" }, account: account))
        XCTAssertNil(SnapshotCodec.parse(try mutated { $0["seq"] = -3 }, account: account))
        XCTAssertNil(SnapshotCodec.parse(try mutated { $0.removeValue(forKey: "account") }, account: account))
        XCTAssertEqual(try XCTUnwrap(SnapshotCodec.parse(try mutated { $0["source"] = "что-то" }, account: account)).source, .queue,
                       "неизвестный источник — обычная очередь")
    }

    func testParseRejectsTrackWithoutRefOrWithNegativeLength() throws {
        var body = try jsonObject(try encoded(snapshot()))
        var list = try XCTUnwrap(body["tracks"] as? [[String: Any]])
        list[0]["ref"] = ""
        body["tracks"] = list
        XCTAssertNil(SnapshotCodec.parse(try json(body), account: account))
        list[0]["ref"] = "sc:0"
        list[0]["duration_ms"] = -1
        body["tracks"] = list
        XCTAssertNil(SnapshotCodec.parse(try json(body), account: account))
    }

    // MARK: - Старые тесты формата (режимы и окно)

    func testRestoredKeepsSourceAndTrackModeDropsIt() {
        var snap = snapshot()
        snap.source = .mix
        XCTAssertEqual(snap.restored(.queue)?.source, .mix)
        XCTAssertEqual(snap.restored(.track)?.source, .queue)
        XCTAssertNil(snap.restored(.none))
    }

    // MARK: - Файлы: две ячейки, номера, сумма

    func testSaveThenLoadReturnsCurWithSeq() throws {
        let store = tempStore()
        XCTAssertTrue(try store.save(account: account, seq: 5, body: "one"))
        let load = store.load(account: account)
        XCTAssertEqual(load.cur, "one")
        XCTAssertNil(load.prev)
        XCTAssertEqual(load.curSeq, 5)
        XCTAssertEqual(load.attempts, 0)
        XCTAssertTrue(load.existed)
    }

    func testLoadOfUnknownAccountIsEmpty() {
        let load = tempStore().load(account: account)
        XCTAssertEqual(load, SnapshotLoad(attempts: 0))
        XCTAssertFalse(load.existed)
    }

    func testNewSaveMovesCurToPrev() throws {
        let store = tempStore()
        XCTAssertTrue(try store.save(account: account, seq: 1, body: "one"))
        XCTAssertTrue(try store.save(account: account, seq: 2, body: "two"))
        XCTAssertTrue(try store.save(account: account, seq: 3, body: "three"))
        let load = store.load(account: account)
        XCTAssertEqual(load.cur, "three")
        XCTAssertEqual(load.prev, "two")
        XCTAssertEqual(load.curSeq, 3)
    }

    func testLateSeqIsRejectedAndCurStays() throws {
        let store = tempStore()
        XCTAssertTrue(try store.save(account: account, seq: 5, body: "five"))
        XCTAssertFalse(try store.save(account: account, seq: 5, body: "same"), "тот же номер — запоздалая")
        XCTAssertFalse(try store.save(account: account, seq: 4, body: "older"))
        let load = store.load(account: account)
        XCTAssertEqual(load.cur, "five")
        XCTAssertNil(load.prev, "отвергнутая запись ячейки не двигает")
        XCTAssertEqual(load.curSeq, 5)
    }

    func testAccountsDoNotMix() throws {
        let store = tempStore()
        XCTAssertTrue(try store.save(account: "a", seq: 1, body: "A"))
        XCTAssertTrue(try store.save(account: "b", seq: 1, body: "B"))
        XCTAssertEqual(store.load(account: "a").cur, "A")
        XCTAssertEqual(store.load(account: "b").cur, "B")
        XCTAssertNotEqual(store.directory("a"), store.directory("b"))
        XCTAssertNotEqual(store.directory("a").lastPathComponent, "a", "папка — по сумме аккаунта, не по имени")
        store.clear(account: "a")
        XCTAssertNil(store.load(account: "a").cur)
        XCTAssertEqual(store.load(account: "b").cur, "B", "стирание одного аккаунта чужого не трогает")
    }

    func testEmptyAccountAndHugeBodyAreRefused() {
        let store = tempStore()
        XCTAssertThrowsError(try store.save(account: "", seq: 1, body: "x"))
        XCTAssertThrowsError(try store.save(account: account, seq: 1, body: String(repeating: "x", count: SnapshotCodec.maxBodyBytes + 1)))
    }

    func testBrokenChecksumCellIsSkipped() throws {
        let store = tempStore()
        XCTAssertTrue(try store.save(account: account, seq: 1, body: "one"))
        XCTAssertTrue(try store.save(account: account, seq: 2, body: "two"))
        // тело подменили, сумма прежняя
        let url = file(store, "cur.json")
        let text = try String(contentsOf: url, encoding: .utf8).replacingOccurrences(of: "two", with: "twX")
        try text.write(to: url, atomically: true, encoding: .utf8)
        let load = store.load(account: account)
        XCTAssertNil(load.cur, "сумма не сошлась — ячейка пропущена")
        XCTAssertNil(load.curSeq)
        XCTAssertEqual(load.prev, "one")
    }

    func testGarbageCurFallsBackToPrevThroughPick() throws {
        let store = tempStore()
        XCTAssertTrue(try store.save(account: account, seq: 1, body: try encoded(snapshot(pos: 0), seq: 1)))
        XCTAssertTrue(try store.save(account: account, seq: 2, body: try encoded(snapshot(pos: 2), seq: 2)))
        try Data("мусор".utf8).write(to: file(store, "cur.json"))
        let load = store.load(account: account)
        XCTAssertTrue(load.existed, "битый файл — всё равно «снимки были»")
        let picked = SnapshotPick.pick(load, account: account)
        XCTAssertEqual(picked.snapshot?.pos, 0, "порча cur — предыдущий снимок")
        XCTAssertFalse(picked.clear)
    }

    func testBrokenCurDoesNotOverwriteIntactPrev() throws {
        let store = tempStore()
        XCTAssertTrue(try store.save(account: account, seq: 1, body: "one"))
        XCTAssertTrue(try store.save(account: account, seq: 2, body: "two"))
        try Data("мусор".utf8).write(to: file(store, "cur.json"))
        XCTAssertTrue(try store.save(account: account, seq: 3, body: "three"))
        let load = store.load(account: account)
        XCTAssertEqual(load.cur, "three")
        XCTAssertEqual(load.prev, "one", "битый cur целый prev не затирает")
    }

    func testAttemptsCountUpAndRestoredResets() {
        let store = tempStore()
        XCTAssertEqual(store.load(account: account).attempts, 0)
        XCTAssertEqual(store.load(account: account).attempts, 1)
        XCTAssertEqual(store.load(account: account).attempts, 2)
        store.restored(account: account)
        XCTAssertEqual(store.load(account: account).attempts, 0)
        XCTAssertEqual(store.load(account: account).attempts, 1)
    }

    func testClearAndClearAll() throws {
        let store = tempStore()
        XCTAssertTrue(try store.save(account: "a", seq: 1, body: "A"))
        XCTAssertTrue(try store.save(account: "b", seq: 1, body: "B"))
        _ = store.load(account: "a")
        store.clear(account: "a")
        let a = store.load(account: "a")
        XCTAssertEqual(a.attempts, 0, "счётчик стёрт вместе со снимками")
        XCTAssertFalse(a.existed)
        store.clearAll()
        XCTAssertFalse(FileManager.default.fileExists(atPath: store.directory("b").path), "load не в счёт: он заводит счётчик")
        XCTAssertNil(store.load(account: "b").cur)
    }

    func testSha256HexIsStandard() {
        XCTAssertEqual(PlaybackSnapshotStore.sha256Hex("abc"), "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
        XCTAssertEqual(PlaybackSnapshotStore.accountKey(nil), "local")
        XCTAssertEqual(PlaybackSnapshotStore.accountKey(""), "local")
        XCTAssertEqual(PlaybackSnapshotStore.accountKey("u_9"), "u_9")
    }

    // MARK: - Выбор по числу попыток

    private func makeLoad(attempts: Int, cur: PlaybackSnapshot?, prev: PlaybackSnapshot?) throws -> SnapshotLoad {
        SnapshotLoad(cur: try cur.map { try encoded($0, seq: 2) }, prev: try prev.map { try encoded($0, seq: 1) },
                     curSeq: 2, attempts: attempts, existed: true)
    }

    func testPickAttemptsZeroTakesValidCurElsePrev() throws {
        let cur = snapshot(pos: 2), prev = snapshot(pos: 0)
        XCTAssertEqual(SnapshotPick.pick(try makeLoad(attempts: 0, cur: cur, prev: prev), account: account).snapshot?.pos, 2)
        XCTAssertEqual(SnapshotPick.pick(try makeLoad(attempts: 0, cur: nil, prev: prev), account: account).snapshot?.pos, 0)
        var load = try makeLoad(attempts: 0, cur: cur, prev: prev)
        load.cur = "{битый"
        XCTAssertEqual(SnapshotPick.pick(load, account: account).snapshot?.pos, 0, "cur не разобрался — prev")
        XCTAssertNil(SnapshotPick.pick(try makeLoad(attempts: 0, cur: nil, prev: nil), account: account).snapshot)
    }

    func testPickAttemptOneTakesPrevEvenIfCurIsValid() throws {
        let picked = SnapshotPick.pick(try makeLoad(attempts: 1, cur: snapshot(pos: 2), prev: snapshot(pos: 0)), account: account)
        XCTAssertEqual(picked.snapshot?.pos, 0)
        XCTAssertFalse(picked.clear)
        XCTAssertNil(SnapshotPick.pick(try makeLoad(attempts: 1, cur: snapshot(), prev: nil), account: account).snapshot)
    }

    func testPickTwoFailuresMeansNoRestoreAndClear() throws {
        for attempts in [2, 3, 10] {
            let picked = SnapshotPick.pick(try makeLoad(attempts: attempts, cur: snapshot(), prev: snapshot()), account: account)
            XCTAssertNil(picked.snapshot)
            XCTAssertTrue(picked.clear)
        }
    }

    func testPickRejectsForeignAccount() throws {
        let picked = SnapshotPick.pick(try makeLoad(attempts: 0, cur: snapshot(), prev: snapshot()), account: "u_2")
        XCTAssertNil(picked.snapshot, "очередь чужого аккаунта не поднимается")
        XCTAssertFalse(picked.clear)
    }

    // MARK: - Ближайший доступный и офлайн

    func testNearestAvailableSelfThenForwardThenBack() {
        let list = [true, false, false, true, false]
        XCTAssertEqual(SnapshotRestore.nearestAvailable(list, pos: 0, isAvailable: { $0 }), 0, "сам")
        XCTAssertEqual(SnapshotRestore.nearestAvailable(list, pos: 1, isAvailable: { $0 }), 3, "вперёд раньше, чем назад")
        XCTAssertEqual(SnapshotRestore.nearestAvailable(list, pos: 4, isAvailable: { $0 }), 3, "вперёд пусто — назад")
        XCTAssertEqual(SnapshotRestore.nearestAvailable([true, false, false], pos: 2, isAvailable: { $0 }), 0)
        XCTAssertNil(SnapshotRestore.nearestAvailable([false, false], pos: 0, isAvailable: { $0 }))
        XCTAssertNil(SnapshotRestore.nearestAvailable([Bool](), pos: 0, isAvailable: { $0 }))
        XCTAssertEqual(SnapshotRestore.nearestAvailable([false, true], pos: 9, isAvailable: { $0 }), 1, "позиция за концом — назад")
    }

    func testOnlineQueueKeepsEverythingAndMovesToNearest() {
        let tracks = [track("a", available: true), track("b", available: false), track("c", available: true)]
        let same = SnapshotRestore.queue(tracks: tracks, order: [0, 1, 2], pos: 0, offline: false, isAvailable: \.available)
        XCTAssertEqual(same?.pos, 0)
        XCTAssertEqual(same?.moved, false)
        let moved = SnapshotRestore.queue(tracks: tracks, order: [0, 1, 2], pos: 1, offline: false, isAvailable: \.available)
        XCTAssertEqual(moved?.pos, 2, "недоступный текущий — следующий доступный")
        XCTAssertEqual(moved?.moved, true)
        XCTAssertEqual(moved?.tracks.count, 3, "очередь не режем")
        XCTAssertEqual(moved?.order, [0, 1, 2])
        let none = SnapshotRestore.queue(tracks: [track("x", available: false)], order: [0], pos: 0, offline: false, isAvailable: \.available)
        XCTAssertEqual(none?.pos, 0, "в сети некого играть — остаёмся на месте")
    }

    func testOfflineQueueKeepsOnlyLocalAndRemapsIndexes() throws {
        let tracks = (0 ..< 5).map { track("sc:\($0)") }
        let local: Set<String> = ["sc:0", "sc:2", "sc:4"]
        // порядок игры перемешан, текущий — sc:3 (не скачан) на позиции 2
        let queue = try XCTUnwrap(SnapshotRestore.queue(tracks: tracks, order: [4, 1, 3, 0, 2], pos: 2, offline: true,
                                                        isAvailable: { local.contains($0.ref) }))
        XCTAssertEqual(queue.tracks.map(\.ref), ["sc:0", "sc:2", "sc:4"])
        XCTAssertEqual(queue.order.map { queue.tracks[$0].ref }, ["sc:4", "sc:0", "sc:2"], "порядок игры сохранился без недоступных")
        XCTAssertEqual(queue.order.map { queue.tracks[$0].ref }[queue.pos], "sc:0", "текущий — ближайший доступный вперёд")
        XCTAssertTrue(queue.moved)
        let stay = try XCTUnwrap(SnapshotRestore.queue(tracks: tracks, order: [0, 1, 2, 3, 4], pos: 2, offline: true,
                                                       isAvailable: { local.contains($0.ref) }))
        XCTAssertEqual(stay.pos, 1, "индекс пересчитан: sc:2 теперь второй")
        XCTAssertFalse(stay.moved)
        XCTAssertNil(SnapshotRestore.queue(tracks: tracks, order: [0, 1], pos: 0, offline: true, isAvailable: { _ in false }),
                     "в офлайне нечего играть — не восстанавливаем")
    }

    func testOfflineSelectionAndFilteringUseOneAvailabilityReadPerRow() throws {
        let tracks = [track("a"), track("b"), track("c"), track("d")]
        var checked = Set<String>()
        let q = try XCTUnwrap(SnapshotRestore.queue(tracks: tracks, order: [2, 0, 3, 1], pos: 1, offline: true) {
            checked.insert($0.ref).inserted && $0.ref != "a"
        })
        XCTAssertEqual(q.order.map { q.tracks[$0].ref }, ["c", "d", "b"])
        XCTAssertEqual(q.pos, 1)
        XCTAssertTrue(q.moved)
    }

    func testQueueRejectsOrderOutsideTracks() {
        XCTAssertNil(SnapshotRestore.queue(tracks: [track("a")], order: [0, 3], pos: 0, offline: false, isAvailable: \.available))
    }

    // MARK: - Старый player-state.json

    private func writeLegacy(_ store: PlaybackSnapshotStore, position: Double = 42) throws {
        let tracks = (0 ..< 3).map { track("sc:\($0)") }
        let body: [String: Any] = [
            "tracks": try tracks.map { try XCTUnwrap(JSONSerialization.jsonObject(with: JSONEncoder().encode($0))) },
            "order": [2, 0, 1], "pos": 1, "position": position, "context": "Любимые", "shuffle": true,
            "repeatMode": "all", "autoRefs": ["sc:1"],
        ]
        try FileManager.default.createDirectory(at: store.legacyFile.deletingLastPathComponent(), withIntermediateDirectories: true)
        try JSONSerialization.data(withJSONObject: body).write(to: store.legacyFile)
    }

    func testLegacyFileMigratesOnceAndIsRemoved() throws {
        let store = tempStore()
        try writeLegacy(store)
        let first = store.load(account: account)
        XCTAssertTrue(SnapshotPick.useLegacyRestore(first, legacyDone: store.legacyDone), "снимков нет, флага нет")
        let migrated = try XCTUnwrap(store.legacySnapshot())
        XCTAssertEqual(migrated.current?.ref, "sc:0")
        XCTAssertEqual(migrated.order, [2, 0, 1])
        XCTAssertEqual(migrated.autoRefs, ["sc:1"])
        XCTAssertNil(migrated.tracks[0].url, "временный адрес из старого файла не переносится")
        store.finishLegacy()
        XCTAssertFalse(FileManager.default.fileExists(atPath: store.legacyFile.path), "старый файл удалён")
        XCTAssertTrue(store.legacyDone)
        XCTAssertNil(store.legacySnapshot())
        // файл вернули (откат / восстановление из копии) — второй раз миграция не идёт
        try writeLegacy(store)
        XCTAssertFalse(SnapshotPick.useLegacyRestore(store.load(account: account), legacyDone: store.legacyDone))
    }

    func testLegacyIsNotUsedWhenSnapshotsAlreadyExist() throws {
        let store = tempStore()
        try writeLegacy(store)
        XCTAssertTrue(try store.save(account: account, seq: 1, body: "x"))
        XCTAssertFalse(SnapshotPick.useLegacyRestore(store.load(account: account), legacyDone: store.legacyDone))
    }

    func testLegacyWithBrokenIndexesOrOverlongPositionIsHandledStrictly() throws {
        let store = tempStore()
        try writeLegacy(store, position: 9_999)
        XCTAssertEqual(store.legacySnapshot()?.position, 200, "лишняя секунда срезана, очередь жива")
        try Data("не json".utf8).write(to: store.legacyFile)
        XCTAssertNil(store.legacySnapshot())
    }

    func testClearAllRemovesLegacyFileToo() throws {
        let store = tempStore()
        try writeLegacy(store)
        store.clearAll()
        XCTAssertFalse(FileManager.default.fileExists(atPath: store.legacyFile.path), "чужая очередь следующему не достанется")
    }

    // MARK: - Смена аккаунта (единое правило трёх платформ)

    func testAccountChangeRule() {
        let local = PlaybackSnapshotStore.localAccount
        XCTAssertEqual(AccountChange.decide(prev: local, next: "u_1"), .keep, "local → пользователь: очередь остаётся")
        XCTAssertEqual(AccountChange.decide(prev: "u_1", next: "u_2"), .reset, "другой пользователь: стоп")
        XCTAssertEqual(AccountChange.decide(prev: "u_1", next: local), .reset, "выход: стоп")
        XCTAssertEqual(AccountChange.decide(prev: "u_1", next: "u_1"), .none)
        XCTAssertEqual(AccountChange.decide(prev: local, next: local), .none)
        XCTAssertEqual(AccountChange.decide(prev: nil, next: "u_1"), .adopt, "ключа не было — аккаунт занимает очередь")
        XCTAssertEqual(AccountChange.decide(prev: "u_1", next: nil), .none, "ключ не определён — ничего")
    }

    func testAccountKeyIsLocalWithoutUser() {
        XCTAssertEqual(PlaybackSnapshotStore.accountKey(nil), "local")
        XCTAssertEqual(PlaybackSnapshotStore.accountKey(""), "local")
        XCTAssertEqual(PlaybackSnapshotStore.accountKey("u_7"), "u_7")
    }

    func testCurSeqDoesNotCountAnAttempt() throws {
        let store = tempStore()
        XCTAssertNil(store.curSeq(account: account))
        XCTAssertTrue(try store.save(account: account, seq: 77, body: "x"))
        XCTAssertEqual(store.curSeq(account: account), 77)
        XCTAssertEqual(store.load(account: account).attempts, 0, "чтение номера — не попытка восстановления")
    }

    // MARK: - Запуск: «Ничего», попытки

    func testStartupNoneModeErasesSnapshotsAndRestoresNothing() throws {
        let store = tempStore()
        try writeLegacy(store)
        XCTAssertTrue(try store.save(account: account, seq: 5, body: try encoded(snapshot())))
        let startup = store.startup(account: account, mode: .none)
        XCTAssertNil(startup.snapshot)
        XCTAssertNil(startup.lastSeq)
        XCTAssertFalse(startup.loaded)
        XCTAssertFalse(store.load(account: account).existed, "снимки аккаунта стёрты")
        XCTAssertFalse(FileManager.default.fileExists(atPath: store.legacyFile.path), "старый файл тоже закрыт")
    }

    func testStartupReadsSnapshotCountsAttemptAndReportsSeq() throws {
        let store = tempStore()
        XCTAssertTrue(try store.save(account: account, seq: 9, body: try encoded(snapshot(), seq: 9)))
        let startup = store.startup(account: account, mode: .queue)
        XCTAssertEqual(startup.snapshot?.pos, 1)
        XCTAssertEqual(startup.lastSeq, 9)
        XCTAssertTrue(startup.loaded)
        XCTAssertEqual(store.load(account: account).attempts, 1, "попытка засчитана, пока не вызван restored")
        store.restored(account: account)
        XCTAssertEqual(store.load(account: account).attempts, 0)
    }

    func testStartupAfterTwoUnfinishedAttemptsClears() throws {
        let store = tempStore()
        XCTAssertTrue(try store.save(account: account, seq: 9, body: try encoded(snapshot(), seq: 9)))
        _ = store.startup(account: account, mode: .queue)
        _ = store.startup(account: account, mode: .queue)
        let third = store.startup(account: account, mode: .queue)
        XCTAssertNil(third.snapshot)
        XCTAssertNil(third.lastSeq)
        XCTAssertFalse(store.load(account: account).existed)
    }

    // MARK: - Позиция, «Трек», «в сети некого играть»

    func testTrackModeKeepsShuffleAndRepeat() {
        var snap = snapshot()
        snap.repeatMode = .one
        let only = snap.restored(.track)
        XCTAssertEqual(only?.shuffle, true)
        XCTAssertEqual(only?.repeatMode, .one)
        XCTAssertEqual(only?.order, [0])
        XCTAssertEqual(only?.tracks.count, 1)
        XCTAssertEqual(only?.position, 42)
        snap.repeatMode = .all
        XCTAssertEqual(snap.restored(.track)?.repeatMode, .all)
    }

    func testOnlineWithNoAvailableTrackStaysOnOriginalAndKeepsSecond() {
        let tracks = [track("a", available: false), track("b", available: false), track("c", available: false)]
        let queue = SnapshotRestore.queue(tracks: tracks, order: [2, 0, 1], pos: 1, offline: false, isAvailable: \.available)
        XCTAssertEqual(queue?.pos, 1, "в сети никого доступного — остаёмся на исходном")
        XCTAssertEqual(queue?.moved, false, "секунда внутри трека переносится")
        XCTAssertEqual(queue?.order, [2, 0, 1])
        XCTAssertEqual(queue?.tracks.count, 3)
    }
}

/// Запись: последовательная, по номерам, с защитой от запоздалой записи после выхода.
@MainActor
final class SnapshotWriterTests: XCTestCase {
    private let account = "u_1"

    private func track(_ ref: String) -> Track {
        Track(ref: ref, title: "Song \(ref)", artist: "A", artists: [], album: nil, durationMs: 200_000, coverURL: nil, url: nil,
              explicit: false, available: true, plays: nil, tags: nil)
    }

    private func state(pos: Int = 0) -> PlaybackSnapshot {
        PlaybackSnapshot(tracks: (0 ..< 4).map { track("sc:\($0)") }, order: [0, 1, 2, 3], pos: pos, position: 10,
                         context: "Любимые", shuffle: false, repeatMode: .off, autoRefs: [])
    }

    private final class Box: @unchecked Sendable {
        var snapshot: PlaybackSnapshot?
        var account = "u_1"
        var now = Date(timeIntervalSince1970: 1_800_000_000)
        var warnings: [String] = []
        var builds = 0
    }

    private func make(_ box: Box, save: SnapshotWriter.Deps.Save? = nil) -> (SnapshotWriter, PlaybackSnapshotStore) {
        let dir = URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("snapw-\(UUID().uuidString)")
        addTeardownBlock { try? FileManager.default.removeItem(at: dir) }
        let store = PlaybackSnapshotStore(root: dir.appendingPathComponent("player"), legacyFile: dir.appendingPathComponent("old.json"))
        var deps = SnapshotWriter.Deps(store: store, account: { box.account },
                                       build: { box.builds += 1; return box.snapshot },
                                       now: { box.now }, warn: { box.warnings.append($0) })
        if let save { deps.save = save }
        return (SnapshotWriter(deps), store)
    }

    func testNextSeqGrowsEvenIfClockGoesBack() {
        let now = Date(timeIntervalSince1970: 100)
        XCTAssertEqual(SnapshotWriter.nextSeq(last: 0, now: now), 100_000)
        XCTAssertEqual(SnapshotWriter.nextSeq(last: 100_000, now: now), 100_001, "часы откатились — номер всё равно растёт")
        XCTAssertEqual(SnapshotWriter.nextSeq(last: 5, now: now), 100_000)
    }

    func testWritesNothingBeforeStartOrWithEmptyQueue() async {
        let box = Box()
        let (writer, store) = make(box)
        box.snapshot = state()
        writer.schedule()
        await writer.idle()
        XCTAssertEqual(box.builds, 0, "до start запись закрыта (восстановление ещё идёт)")
        writer.start(lastSeq: nil)
        box.snapshot = nil
        writer.schedule()
        await writer.idle()
        XCTAssertNil(store.load(account: account).cur, "пустая очередь — писать нечего")
    }

    func testWriteLandsAndParses() async throws {
        let box = Box()
        let (writer, store) = make(box)
        box.snapshot = state(pos: 2)
        writer.start(lastSeq: nil)
        writer.schedule()
        await writer.idle()
        let load = store.load(account: account)
        XCTAssertEqual(load.curSeq, 1_800_000_000_000)
        XCTAssertEqual(SnapshotCodec.parse(load.cur, account: account)?.pos, 2)
    }

    func testSecondWriteMovesFirstToPrevWithGrowingSeq() async throws {
        let box = Box()
        let (writer, store) = make(box)
        writer.start(lastSeq: nil)
        box.snapshot = state(pos: 0)
        writer.schedule()
        await writer.idle()
        box.snapshot = state(pos: 3)
        box.now = Date(timeIntervalSince1970: 1_700_000_000) // часы откатились
        writer.schedule()
        await writer.idle()
        let load = store.load(account: account)
        XCTAssertEqual(load.curSeq, 1_800_000_000_001)
        XCTAssertEqual(SnapshotCodec.parse(load.cur, account: account)?.pos, 3)
        XCTAssertEqual(SnapshotCodec.parse(load.prev, account: account)?.pos, 0)
    }

    func testRequestsDuringWriteCollapseIntoOneFreshWrite() async throws {
        let box = Box()
        let (writer, store) = make(box)
        writer.start(lastSeq: nil)
        box.snapshot = state(pos: 0)
        writer.schedule()           // пошла запись
        box.snapshot = state(pos: 1)
        writer.schedule()
        box.snapshot = state(pos: 2)
        writer.schedule()
        writer.schedule()
        await writer.idle()
        XCTAssertEqual(box.builds, 2, "запись и одна догоняющая, а не по записи на запрос")
        XCTAssertEqual(SnapshotCodec.parse(store.load(account: account).cur, account: account)?.pos, 2, "в файле самое свежее")
    }

    func testLateWriteIsRejectedByStoreAndNewerStateStays() async throws {
        let box = Box()
        let (writer, store) = make(box)
        // другой экземпляр записал позже (номер в будущем)
        XCTAssertTrue(try store.save(account: account, seq: 9_000_000_000_000, body: try XCTUnwrap(SnapshotCodec.encode(
            state(pos: 3), account: account, seq: 9_000_000_000_000, savedAt: box.now))))
        writer.start(lastSeq: nil)
        box.snapshot = state(pos: 0)
        writer.schedule()
        await writer.idle()
        XCTAssertTrue(writer.lateRejected)
        XCTAssertEqual(SnapshotCodec.parse(store.load(account: account).cur, account: account)?.pos, 3, "запоздалая не затёрла")
        // номер из load — следующая запись выше и проходит
        writer.start(lastSeq: 9_000_000_000_000)
        writer.schedule()
        await writer.idle()
        XCTAssertEqual(SnapshotCodec.parse(store.load(account: account).cur, account: account)?.pos, 0)
    }

    func testStopDuringWriteErasesOldAccountAfterwards() async throws {
        let box = Box()
        let (writer, store) = make(box)
        writer.start(lastSeq: nil)
        box.snapshot = state()
        writer.schedule()          // запись ушла
        writer.stop()              // вышли из аккаунта, пока она шла
        await writer.idle()
        XCTAssertFalse(store.load(account: account).existed, "запись старого аккаунта не воскресила снимок")
    }

    func testStopDropsPendingAndBlocksUntilStart() async throws {
        let box = Box()
        let (writer, store) = make(box)
        writer.start(lastSeq: nil)
        box.snapshot = state()
        writer.schedule()
        writer.schedule()          // ожидающая догоняющая
        writer.stop()
        await writer.idle()
        let builds = box.builds
        writer.schedule()
        await writer.idle()
        XCTAssertEqual(builds, 1, "ожидающая запись отброшена")
        XCTAssertEqual(box.builds, builds, "после stop запись закрыта")
        XCTAssertFalse(store.load(account: account).existed)
        // новый аккаунт: запись снова открыта, номера с нуля
        box.account = "u_2"
        writer.start(lastSeq: nil)
        writer.schedule()
        await writer.idle()
        XCTAssertNotNil(store.load(account: "u_2").cur)
        XCTAssertFalse(store.load(account: account).existed, "очередь не утекла между аккаунтами")
    }

    func testOversizedCurrentKeepsPreviousValidSaveAndWarnsOnce() async throws {
        let box = Box()
        let (writer, store) = make(box)
        writer.start(lastSeq: nil)
        box.snapshot = state()
        writer.schedule()
        await writer.idle()
        let previous = try XCTUnwrap(store.load(account: account).cur)
        var huge = state()
        huge.tracks[0].title = String(repeating: "я", count: SnapshotCodec.maxBodyBytes / 2 + 1)
        box.snapshot = huge
        for _ in 0 ..< 2 {
            writer.schedule()
            await writer.idle()
        }
        XCTAssertEqual(store.load(account: account).cur, previous)
        XCTAssertEqual(box.warnings, ["снимок очереди не помещается в лимит даже с одним треком"])
    }

    func testInvalidQueuesDoNotReplaceLastTwoReadableSnapshots() async throws {
        let box = Box()
        let (writer, store) = make(box)
        writer.start(lastSeq: nil)
        for _ in 0 ..< 2 {
            box.snapshot = state()
            writer.schedule()
            await writer.idle()
        }
        let before = store.load(account: account)
        XCTAssertNotNil(SnapshotCodec.parse(before.cur, account: account))
        XCTAssertNotNil(SnapshotCodec.parse(before.prev, account: account))
        var invalid = state()
        invalid.tracks[0].durationMs = -1
        for _ in 0 ..< 2 {
            box.snapshot = invalid
            writer.schedule()
            await writer.idle()
        }
        let after = store.load(account: account)
        XCTAssertEqual(after.cur, before.cur)
        XCTAssertEqual(after.prev, before.prev)
        XCTAssertEqual(box.warnings, ["снимок очереди не записан"])
    }

    func testStoreFailureWarnsOnceAndKeepsWorking() async throws {
        let box = Box()
        let (writer, store) = make(box)
        // вместо папки аккаунта лежит файл — запись не пройдёт
        try FileManager.default.createDirectory(at: store.root, withIntermediateDirectories: true)
        try Data("x".utf8).write(to: store.directory(account))
        writer.start(lastSeq: nil)
        box.snapshot = state()
        writer.schedule()
        await writer.idle()
        box.now = Date(timeIntervalSince1970: 1_800_000_100)
        writer.schedule()
        await writer.idle()
        XCTAssertEqual(box.warnings.count, 1, "в журнале одна строка, а не по строке на каждую запись")
    }

    func testSwitchAccountKeepErasesOnlyOldAndContinuesUnderNewId() async throws {
        let box = Box()
        box.account = "local"
        let (writer, store) = make(box)
        writer.start(lastSeq: nil)
        box.snapshot = state(pos: 1)
        writer.schedule()
        await writer.idle()
        XCTAssertNotNil(store.load(account: "local").cur)
        // вошли: очередь осталась, у нового аккаунта уже лежит запись с номером «из будущего» (часы шли иначе)
        XCTAssertTrue(try store.save(account: "u_2", seq: 9_000_000_000_000, body: try XCTUnwrap(SnapshotCodec.encode(
            state(pos: 0), account: "u_2", seq: 9_000_000_000_000, savedAt: box.now))))
        box.account = "u_2"
        writer.switchAccount(erase: .account("local"))
        await writer.idle()
        XCTAssertFalse(store.load(account: "local").existed, "снимок local стёрт")
        XCTAssertFalse(writer.lateRejected, "номер взят из хранилища нового аккаунта — запись не отвергнута")
        let load = store.load(account: "u_2")
        XCTAssertEqual(SnapshotCodec.parse(load.cur, account: "u_2")?.pos, 1, "очередь пишется под новым id")
        XCTAssertEqual(load.curSeq, 9_000_000_000_001)
    }

    func testSwitchAccountResetErasesOldAndWritesNothingForEmptyQueue() async throws {
        let box = Box()
        let (writer, store) = make(box)
        writer.start(lastSeq: nil)
        box.snapshot = state()
        writer.schedule()
        await writer.idle()
        XCTAssertNotNil(store.load(account: account).cur)
        // другой пользователь: очередь из памяти ушла, снимок прежнего стёрт, под новым пока пусто
        box.snapshot = nil
        box.account = "u_2"
        writer.switchAccount(erase: .account(account))
        await writer.idle()
        XCTAssertFalse(store.load(account: account).existed)
        XCTAssertFalse(store.load(account: "u_2").existed)
    }

    func testSwitchAccountAllErasesEveryAccountOnSignOut() async throws {
        let box = Box()
        let (writer, store) = make(box)
        XCTAssertTrue(try store.save(account: "u_9", seq: 1, body: "x"))
        writer.start(lastSeq: nil)
        box.snapshot = state()
        writer.schedule()
        await writer.idle()
        box.snapshot = nil
        box.account = "local"
        writer.switchAccount(erase: .all)
        await writer.idle()
        XCTAssertFalse(store.load(account: account).existed)
        XCTAssertFalse(store.load(account: "u_9").existed)
    }

    func testSwitchAccountDuringWriteOfOldAccountDoesNotResurrectIt() async throws {
        let box = Box()
        let (writer, store) = make(box)
        writer.start(lastSeq: nil)
        box.snapshot = state()
        writer.schedule()                              // запись старого аккаунта ушла
        box.snapshot = nil
        box.account = "u_2"
        writer.switchAccount(erase: .account(account)) // сразу сменили аккаунт
        await writer.idle()
        XCTAssertFalse(store.load(account: account).existed, "запоздавшая запись не воскресила снимок")
    }

    func testSecondSwitchSupersedesTheFirstOne() async throws {
        let box = Box()
        let (writer, store) = make(box)
        box.snapshot = state()
        box.account = "u_2"
        writer.switchAccount(erase: .account(account))
        box.account = "u_3"
        writer.switchAccount(erase: .account("u_2"))
        await writer.idle()
        XCTAssertNil(store.load(account: "u_2").cur, "запись под промежуточным аккаунтом не прошла")
        XCTAssertNotNil(store.load(account: "u_3").cur)
    }

    func testReturnToSameAccountBeforeStartupCompletesRejectsItsOldQueue() async throws {
        let box = Box()
        let (writer, store) = make(box)
        let seq: Int64 = 9_000_000_000_000
        let body = try XCTUnwrap(SnapshotCodec.encode(state(pos: 1), account: account, seq: seq, savedAt: box.now))
        XCTAssertTrue(try store.save(account: account, seq: seq, body: body))

        // Все команды на главном акторе до первого await. Ответ от первого A придёт
        // гарантированно после того, как уже выбрали A второй раз.
        writer.restore(mode: .queue) { stale in
            XCTFail("старая сессия A открыла очередь после повторного входа")
            box.snapshot = stale
            return false
        }
        box.account = "u_2"
        writer.switchAccount(erase: .account(account))
        box.account = account
        writer.switchAccount(erase: .account("u_2"))
        box.snapshot = state(pos: 3)
        await writer.idle()

        let load = store.load(account: account)
        XCTAssertEqual(SnapshotCodec.parse(load.cur, account: account)?.pos, 3)
        XCTAssertEqual(load.curSeq, 1_800_000_000_000, "нумерация взята после очистки первого A")
        XCTAssertNil(load.prev)
        XCTAssertFalse(store.load(account: "u_2").existed)
        XCTAssertEqual(box.builds, 1)
    }

    func testSignOutAndBackDuringWriteKeepsOnlyTheNewQueue() async throws {
        let box = Box()
        let (writer, store) = make(box)
        writer.start(lastSeq: nil)
        for pos in 0 ..< 4 {
            box.snapshot = state(pos: (pos + 1) % 4)
            writer.schedule()
            box.account = PlaybackSnapshotStore.localAccount
            writer.switchAccount(erase: .all)
            box.account = account
            writer.switchAccount(erase: .account(PlaybackSnapshotStore.localAccount))
            box.snapshot = state(pos: pos)
            await writer.idle()
            let load = store.load(account: account)
            XCTAssertEqual(SnapshotCodec.parse(load.cur, account: account)?.pos, pos)
            XCTAssertNil(load.prev)
            XCTAssertEqual(load.curSeq, 1_800_000_000_000)
            XCTAssertFalse(store.load(account: PlaybackSnapshotStore.localAccount).existed)
        }
    }

    func testLateSaveResultAfterSwitchingAwayAndBackCannotEraseNewQueueOrWarn() async throws {
        enum Response: CaseIterable, Sendable { case saved, rejected, failed }
        for response in Response.allCases {
            let box = Box()
            let (started, start) = AsyncStream<Void>.makeStream()
            let (resumed, resume) = AsyncStream<Void>.makeStream()
            defer { resume.finish() }
            let (writer, store) = make(box) { store, account, seq, body in
                let saved = Result {
                    response == .saved ? try store.save(account: account, seq: seq, body: body) : false
                }
                start.finish()
                for await _ in resumed {}
                if response == .failed { throw CocoaError(.fileWriteUnknown) }
                return try saved.get()
            }
            box.snapshot = state(pos: 1)
            writer.start(lastSeq: nil)
            writer.schedule()
            for await _ in started {}

            writer.stop()
            box.account = "u_2"
            writer.start(lastSeq: 20)
            writer.stop()
            box.account = account
            let seq: Int64 = 1_800_000_000_001
            writer.start(lastSeq: seq)
            let body = try XCTUnwrap(SnapshotCodec.encode(state(pos: 3), account: account, seq: seq, savedAt: box.now))
            XCTAssertTrue(try store.save(account: account, seq: seq, body: body))
            resume.finish()
            await writer.idle()

            XCTAssertEqual(store.load(account: account).cur, body, "\(response)")
            XCTAssertFalse(writer.lateRejected, "\(response)")
            XCTAssertEqual(box.warnings, [], "\(response)")
        }
    }

    func testStopCancelsTheWriteBeforeItReachesDisk() async {
        let box = Box()
        let (writer, store) = make(box) { _, _, _, _ in
            XCTFail("отложенная запись прошлого аккаунта ушла на диск")
            return false
        }
        box.snapshot = state()
        writer.start(lastSeq: nil)
        writer.schedule()
        writer.stop()
        box.account = "u_2"
        writer.start(lastSeq: 20)
        await writer.idle()
        XCTAssertFalse(store.load(account: account).existed)
        XCTAssertFalse(store.load(account: box.account).existed)
    }

    func testOldCompletionClearsOnlyItsOwnSequence() throws {
        let (_, store) = make(Box())
        XCTAssertTrue(try store.save(account: account, seq: 10, body: "old"))
        XCTAssertTrue(try store.save(account: account, seq: 11, body: "current"))
        store.clear(account: account, ifSeq: 10)
        XCTAssertEqual(store.load(account: account).cur, "current")
        store.clear(account: account, ifSeq: 11)
        XCTAssertFalse(store.load(account: account).existed)
    }

    func testStartingPlaybackDuringRestorePreservesNewSelectionAndOldFallback() async throws {
        let box = Box()
        let (writer, store) = make(box)
        let seq: Int64 = 9_000_000_000_000
        let body = try XCTUnwrap(SnapshotCodec.encode(state(pos: 1), account: account, seq: seq, savedAt: box.now))
        XCTAssertTrue(try store.save(account: account, seq: seq, body: body))
        writer.restore(mode: .queue) { snapshot in
            XCTAssertEqual(snapshot?.pos, 1)
            return box.snapshot != nil
        }
        box.snapshot = state(pos: 2)
        await writer.idle()
        let load = store.load(account: account)
        XCTAssertEqual(SnapshotCodec.parse(load.cur, account: account)?.pos, 2)
        XCTAssertEqual(load.prev, body)
        XCTAssertEqual(load.curSeq, seq + 1)
        XCTAssertEqual(load.attempts, 0)
    }
}

/// Выход из аккаунта сообщает плееру (он останавливается и забывает очередь).
@MainActor
final class SignedOutHookTests: XCTestCase {
    private final class Counter { var count = 0 }

    func testLogoutCallsPlayerHookOnce() async {
        let secrets = MemorySecrets()
        SessionVault(secrets: secrets).save(AuthResult(session: "t", user: AccountUser(id: "u_1", login: "folzy", username: "folzy", displayName: "F")))
        let api = FakeAPI()
        api.on("POST /auth/logout", 200, "{}")
        let settings = SettingsStore(storage: UserDefaults(suiteName: "snap-\(UUID().uuidString)")!)
        settings.set(AccountStore.enabledKey, true)
        let store = AccountStore(settings: settings, secrets: secrets, plistURL: "https://try-sonar.ru/api", fetch: api.fetch,
                                 pollInterval: .milliseconds(1),
                                 device: { DeviceDescriptor(id: $0, name: "iPhone 15 Pro", platform: .ios, os: "iOS 18.1", appVersion: "0.1.0", build: 7) })
        let counter = Counter()
        store.onSignedOut = { counter.count += 1 }
        await store.logout()
        XCTAssertEqual(counter.count, 1)
        XCTAssertFalse(store.signedIn)
    }
}
