import XCTest
@testable import Sonar

@MainActor
final class ListeningArchiveTests: XCTestCase {
    private final class Profile {
        var owner: ListeningOwner = .guest
    }

    private func account(_ id: String, base: String = "https://one.invalid/api") throws -> ListeningOwner {
        .account(try XCTUnwrap(SmartPlaylistScope.accountKey(base: XCTUnwrap(URL(string: base)), userID: id)))
    }

    private func stores(_ root: URL, _ profile: Profile) -> (PlayHistory, PlayLog) {
        let history = PlayHistory(file: root.appendingPathComponent("history.json"), owner: { profile.owner })
        let log = PlayLog(file: root.appendingPathComponent("plays.json"), owner: { profile.owner })
        history.log = log
        return (history, log)
    }

    func testAccountGuestAnotherAccountAndRestartKeepSeparateRowsAndTaste() async throws {
        let dir = tempDirectory(), profile = Profile()
        defer { try? FileManager.default.removeItem(at: dir) }
        let (history, log) = stores(dir, profile)
        profile.owner = try account("A")
        let a = makeTrack("sc:1", "A")
        history.record(a)
        history.ended(a, listenedMs: 190_000, manualSkip: false)
        let firstRevision = log.revision
        XCTAssertEqual(history.finishedRefs(limit: 2), [a.ref])
        XCTAssertEqual(log.rows.first?.ms, 190_000)
        profile.owner = .guest
        XCTAssertNotEqual(log.revision, firstRevision)
        XCTAssertTrue(log.rows.isEmpty && log.tracks.isEmpty && history.recent.isEmpty && history.signals.isEmpty)
        history.record(makeTrack("sc:guest", "Guest"))

        profile.owner = try account("B")
        XCTAssertTrue(history.allPlayedRefs().isEmpty && log.rows.isEmpty)
        XCTAssertTrue(history.taste(liked: []).plays.isEmpty)
        history.record(makeTrack("sc:1", "B"))
        history.skipped(makeTrack("sc:2", "B"))
        XCTAssertEqual(log.tracks["sc:1"]?.artist, "B")
        profile.owner = try account("A", base: "https://two.invalid/api")
        XCTAssertTrue(history.recent.isEmpty && log.rows.isEmpty)
        history.record(makeTrack("sc:server2", "Other"))

        profile.owner = try account("A", base: "https://ONE.invalid:443/api/")
        XCTAssertEqual(history.recent, [a])
        XCTAssertEqual(history.signals.map(\.kind), [.play, .finish])
        XCTAssertEqual(log.rows.map(\.ms), [190_000])
        XCTAssertEqual(log.tracks[a.ref], a)
        let (reopened, stats) = stores(dir, profile)
        XCTAssertEqual(reopened.recent, [a])
        XCTAssertEqual(stats.rows, log.rows)
        reopened.clear()
        XCTAssertTrue(stats.rows.isEmpty)
        profile.owner = try account("B")
        XCTAssertEqual(reopened.signals.map(\.kind), [.play, .skip])
        XCTAssertEqual(stats.rows.map(\.artist), ["B"])
        profile.owner = .guest
        XCTAssertEqual(stats.rows.map(\.ref), ["sc:guest"])
    }

    func testUnattributedFilesAreNeitherClaimedNorModified() async throws {
        let dir = tempDirectory(), profile = Profile()
        defer { try? FileManager.default.removeItem(at: dir) }
        let h = dir.appendingPathComponent("history.json"), p = dir.appendingPathComponent("plays.json")
        let old = PlayHistory(file: h)
        old.log = PlayLog(file: p)
        old.record(makeTrack("sc:old", "Old"))
        let original = try [Data(contentsOf: h), Data(contentsOf: p)]
        let (history, log) = stores(dir, profile)
        for scope in [ListeningOwner.guest, try account("first"), .unverified, .account("../"), try account("next")] {
            profile.owner = scope
            XCTAssertTrue(history.recent.isEmpty && history.signals.isEmpty && log.rows.isEmpty)
            history.record(makeTrack("sc:new", "New"))
            if scope == .unverified || scope == .account("../") {
                XCTAssertTrue(history.recent.isEmpty && log.rows.isEmpty)
                XCTAssertEqual(log.fileBytes, 0)
            }
            history.clear()
        }
        XCTAssertEqual(try [Data(contentsOf: h), Data(contentsOf: p)], original)
    }

    func testStatisticsCannotPublishAcrossSwitchClearOrRepeatedSignIn() async throws {
        enum Change: CaseIterable { case none, account, login, server, clear }
        let dir = tempDirectory(), profile = Profile()
        defer { try? FileManager.default.removeItem(at: dir) }
        let a = try account("A"), b = try account("B")
        let (history, log) = stores(dir, profile)
        for change in Change.allCases {
            profile.owner = a
            history.clear()
            history.record(makeTrack("sc:first", "A"))
            let stamp = AccountStore.SessionStamp(epoch: 1, serverRevision: 1, base: nil, enabled: true)
            let session = ListeningSession(owner: a, stamp: stamp)
            let read = PlayLog.Read(session: session, revision: log.revision)
            var checks = 0
            let result = await read.compute(from: log, priority: .utility, current: {
                checks += 1
                // Второе чтение — сразу перед публикацией уже посчитанного результата.
                guard checks > 1 else { return session }
                if change == .account { profile.owner = b }
                if change == .clear { history.clear() }
                let after = AccountStore.SessionStamp(epoch: change == .login ? 3 : 1,
                                                       serverRevision: change == .server ? 3 : 1, base: nil, enabled: true)
                return ListeningSession(owner: profile.owner, stamp: after)
            }) { rows, tracks in
                StatsEngine.compute(rows: rows, tracks: tracks, period: .all, now: Date())
            }
            XCTAssertEqual(checks, 2)
            if change == .none { XCTAssertEqual(result?.tracks.first?.track.ref, "sc:first") }
            else { XCTAssertNil(result) }
        }
    }

    func testBackfillOnlyFromSameProfileAndOnlyOnce() async throws {
        let dir = tempDirectory(), profile = Profile()
        defer { try? FileManager.default.removeItem(at: dir) }
        profile.owner = try account("A")
        let source = PlayHistory(file: dir.appendingPathComponent("history.json"), owner: { profile.owner })
        source.record(makeTrack("sc:known", "A"))
        let (history, log) = stores(dir, profile)
        profile.owner = try account("B")
        XCTAssertTrue(history.recent.isEmpty && log.rows.isEmpty)
        profile.owner = try account("A")
        history.record(makeTrack("sc:next", "A"))
        XCTAssertEqual(log.rows.map(\.ref), ["sc:known", "sc:next"])
        profile.owner = .guest
        XCTAssertTrue(history.signals.isEmpty)
        profile.owner = try account("A")
        XCTAssertEqual(history.recent.map(\.ref), ["sc:next", "sc:known"])
        XCTAssertEqual(log.rows.count, 2)
    }

    func testCorruptFilesCannotOverwriteAnotherProfileOrBeReplacedWithEmptyData() async throws {
        let dir = tempDirectory(), profile = Profile()
        defer { try? FileManager.default.removeItem(at: dir) }
        let (history, log) = stores(dir, profile)
        profile.owner = try account("A")
        history.record(makeTrack("sc:ok", "A"))
        profile.owner = try account("B")
        let folder = try XCTUnwrap(profile.owner.directory(in: dir))
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let damaged = Data("{".utf8)
        let files = ["history.json", "plays.json"].map { folder.appendingPathComponent($0) }
        for url in files { try damaged.write(to: url) }
        XCTAssertTrue(history.recent.isEmpty && log.rows.isEmpty)
        history.record(makeTrack("sc:no", "B"))
        history.clear()
        for url in files { XCTAssertEqual(try Data(contentsOf: url), damaged) }
        profile.owner = try account("A")
        XCTAssertEqual(log.rows.map(\.ref), ["sc:ok"])
        XCTAssertEqual(history.recent.map(\.ref), ["sc:ok"])
    }
}
