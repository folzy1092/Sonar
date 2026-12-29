import XCTest
@testable import Sonar

/// «Продолжить с другого устройства» — как ПК `home-server.test.ts`.
final class HomeServerTests: XCTestCase {
    private func e(_ ref: String = "sc:1", at: Int64 = 1000) throws -> Elsewhere {
        let json = #"{"state":{"ref":"\#(ref)","position_ms":5000,"track":{"title":"zombie","artist":"A"}},"updated_at":\#(at),"device":{"name":"PC","platform":"windows"}}"#
        return try JSONDecoder().decode(Elsewhere.self, from: Data(json.utf8))
    }

    @MainActor
    func testDesktopDeviceNameFallsBackOnlyWhenBlank() {
        for (platform, fallback) in [("macos", "Mac"), ("windows", t("ПК"))] {
            for name: String? in [nil, "", "  \t\n"] {
                XCTAssertEqual(HomeServerMath.deviceName(.init(name: name, platform: platform)), fallback)
            }
            let name = "  Студия у окна  "
            XCTAssertEqual(HomeServerMath.deviceName(.init(name: name, platform: platform)), name)
        }
    }

    func testShouldOffer() throws {
        XCTAssertTrue(HomeServerMath.shouldOffer(try e(), currentRef: nil, now: 2000))
        XCTAssertFalse(HomeServerMath.shouldOffer(try e(), currentRef: "sc:1", now: 2000))
        XCTAssertFalse(HomeServerMath.shouldOffer(try e(at: 0), currentRef: nil, now: HomeServerMath.freshMs + 1))
        XCTAssertFalse(HomeServerMath.shouldOffer(nil, currentRef: nil, now: 0))
    }

    func testDecodeQueueWindowAndCards() throws {
        let json = #"{"state":{"ref":"sc:2","queue":["sc:1","sc:2"],"queue_index":1,"queue_total":9},"updated_at":1,"device":{},"tracks":[{"ref":"sc:1","title":"One","album":{"ref":"scalb:1","title":"LP"}},{"ref":5},{"ref":"sc:2","title":"Two"}]}"#
        let got = try JSONDecoder().decode(Elsewhere.self, from: Data(json.utf8))
        XCTAssertEqual(got.handoffPlan, .init(refs: ["sc:1", "sc:2"], index: 1, more: 7))
        XCTAssertEqual(got.tracks.map(\.ref), ["sc:1", "sc:2"])
        XCTAssertEqual(got.tracks.first?.track.album?.title, "LP")
    }

    func testOldOrBrokenQueueFallsBackToOneTrack() throws {
        let old = try e()
        XCTAssertTrue(old.tracks.isEmpty)
        XCTAssertEqual(old.handoffPlan.refs, ["sc:1"])
        let json = #"{"state":{"ref":"sc:1","queue":["sc:1",5],"queue_index":"0"},"updated_at":1,"device":{},"tracks":"x"}"#
        let broken = try JSONDecoder().decode(Elsewhere.self, from: Data(json.utf8))
        XCTAssertEqual(broken.handoffPlan, .init(refs: ["sc:1"], index: 0, more: 0))
        XCTAssertTrue(broken.tracks.isEmpty)
    }

    @MainActor
    func testHandoffQueueFillsMissingFromService() async throws {
        let json = #"{"state":{"ref":"sc:2","track":{"title":"Two"},"queue":["sc:1","sc:2","ym:3","local:x"],"queue_index":1},"updated_at":1,"device":{},"tracks":[{"ref":"sc:1","title":"One"}]}"#
        let e = try JSONDecoder().decode(Elsewhere.self, from: Data(json.utf8))
        let store = HomeServerStore()
        var asked: [String] = []
        store.fetchTracks = { refs in
            asked = refs
            return ["ym:3": Track(ref: "ym:3", title: "Three", artist: "", artists: [], album: nil, durationMs: 0,
                                  coverURL: nil, url: nil, explicit: false, available: true)]
        }
        let got = await store.handoffQueue(e)
        XCTAssertEqual(asked, ["sc:2", "ym:3"])
        XCTAssertEqual(got.tracks.map(\.title), ["One", "Two", "Three"])
        XCTAssertEqual(got.index, 1)
    }

    func testDecodeCharts() throws {
        let json = #"{"updated_at":1,"week":[{"ref":"sc:1","title":"t","artist":"a","cover_url":null,"duration_ms":null,"plays":4,"listeners":2}],"rising":[],"fresh":[]}"#
        let c = try JSONDecoder().decode(SonarCharts.self, from: Data(json.utf8))
        XCTAssertEqual(c.week.first?.track.ref, "sc:1")
        XCTAssertEqual(c.week.first?.listeners, 2)
    }

    func testDecodeChartsWithArtistsAndAlbums() throws {
        let json = #"{"week":[],"rising":[],"fresh":[],"artists":[{"name":"A","plays":5,"listeners":2,"cover_url":"c","track_ref":"sc:1"}],"albums":[{"ref":"ymalb:9","title":"Come Over","artist":"A","cover_url":null,"plays":3,"listeners":1}]}"#
        let c = try JSONDecoder().decode(SonarCharts.self, from: Data(json.utf8))
        XCTAssertEqual(c.artists.first?.trackRef, "sc:1")
        XCTAssertEqual(c.albums.first?.ref, "ymalb:9")
    }

    func testArtistRefPrefersNameMatch() {
        let a = ArtistRef(ref: "sc-user:1", name: "First", avatarURL: nil)
        let b = ArtistRef(ref: "sc-user:2", name: "Second", avatarURL: nil)
        let track = Track(ref: "sc:1", title: "t", artist: "First, Second", artists: [a, b], album: nil, durationMs: 0,
                          coverURL: nil, url: nil, explicit: false, available: true)
        XCTAssertEqual(HomeServerMath.artistRef(track, name: " second "), "sc-user:2")
        XCTAssertEqual(HomeServerMath.artistRef(track, name: "Nobody"), "sc-user:1")
        XCTAssertNil(HomeServerMath.artistRef(nil, name: "x"))
    }
}
