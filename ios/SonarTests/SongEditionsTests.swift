import Foundation
import XCTest
@testable import Sonar

final class SongEditionsTests: XCTestCase {
    private func row(_ ref: String, _ title: String, _ artist: String = "Север") -> Track {
        makeTrack(ref, artist, title: title)
    }

    func testVersionsKeepOriginalReferencesAndOrder() {
        let first = row("sc:1", "Поля 1")
        let rows = [first, first, row("ym:1", "Поля 1 (Guest Remix)"), row("sp:1", "Поля 1 – Live 2024"),
                    row("yt:1", "Поля 1 (Remastered 2000) [Radio Edit]"), row("sc:2", "Поля 2"),
                    row("sc:3", "Поля 1", "Юг"), row("ym:2", "Поля 1 (часть 2)")]
        let result = SongEditions(rows, apart: [])
        XCTAssertEqual(result.groups.map(\.indices), [[0,2,3,4]])
        XCTAssertEqual(rows.map(\.ref), ["sc:1","sc:1","ym:1","sp:1","yt:1","sc:2","sc:3","ym:2"])
        for name in ["Live Forever", "(Live)", "Вечер (часть 2)", "Вечер — часть 2", "Небо (Remixing)"] {
            XCTAssertEqual(SongEditions.workTitle(name), name)
        }
        XCTAssertEqual(SongEditions.workTitle("🌊 Вечер (концертная версия) [Radio Edit]"), "🌊 Вечер")
        XCTAssertEqual(SongEditions([row("sc:1","Счёт  １"), row("yt:2", "счет 1 (Лайв)", "СЕВЕР")],
                                    apart: []).groups.map(\.indices), [[0,1]])
    }

    func testNoTransitiveReunionOrStaleRemoval() {
        let a = row("sc:1", "Берег"), b = row("ym:1", "Берег (Live)"), c = row("sp:2", "Берег (Acoustic)")
        let pair = SongEditions.Pair(b.ref, a.ref)
        for rows in [[a,b,c],[c,a,b],[b,c,a]] {
            let data = SongEditions(rows, apart: [pair])
            XCTAssertEqual(data.exceptions.map(\.id), [pair])
            for group in data.groups {
                let refs = group.indices.map { rows[$0].ref }
                XCTAssertFalse(refs.contains(a.ref) && refs.contains(b.ref))
            }
            XCTAssertEqual(SongEditions(rows, apart: []).groups.first?.indices, [0,1,2])
        }
        XCTAssertTrue(SongEditions([a,c], apart: [pair]).exceptions.isEmpty)
    }

    func testExceptionsDoNotLeakBetweenOwnersOrLists() throws {
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        func storage(_ owner: String, _ id: String?, _ date: Int?) -> SongEditions.Storage {
            .init(owner: owner, playlist: id, createdAt: date, defaults: defaults)
        }
        let pair = SongEditions.Pair("sc:1","ym:1")
        XCTAssertTrue(storage("a","pl",1).change(pair, separate: true))
        XCTAssertTrue(storage("b","pl",1).pairs.isEmpty)
        XCTAssertTrue(storage("a",nil,nil).pairs.isEmpty)
        XCTAssertTrue(storage("a","pl",2).pairs.isEmpty)
        XCTAssertEqual(storage("a","pl",1).pairs, [pair])
        XCTAssertTrue(storage("a","pl",1).change(.init("ym:1","sc:1"), separate: false))
        XCTAssertTrue(storage("a","pl",1).pairs.isEmpty)
    }
}
