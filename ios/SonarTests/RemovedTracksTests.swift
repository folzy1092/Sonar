import XCTest
@testable import Sonar

@MainActor
final class RemovedTracksTests: XCTestCase {
    func testDetectsSoundCloud404Only() {
        XCTAssertTrue(RemovedTracks.isRemoved(ref: "sc:1", error: ServiceError.http("SoundCloud", 404)))
        XCTAssertFalse(RemovedTracks.isRemoved(ref: "sc:1", error: ServiceError.http("SoundCloud", 429)))
        XCTAssertFalse(RemovedTracks.isRemoved(ref: "ym:1", error: ServiceError.http("Яндекс Музыка", 404)))
    }

    func testNoBrokenBadgeOnTemporaryOrOtherServiceErrors() {
        for status in [401,403,408,429,500,503,504] {
            XCTAssertFalse(RemovedTracks.isRemoved(ref: "sc:1", error: ServiceError.http("SoundCloud",status)))
        }
        XCTAssertFalse(RemovedTracks.isRemoved(ref: "sc:1", error: URLError(.notConnectedToInternet)))
        XCTAssertFalse(RemovedTracks.isRemoved(ref: "sc:1", error: URLError(.timedOut)))
        XCTAssertFalse(RemovedTracks.isRemoved(ref: "sc:1", error: ServiceError.http("Other",404)))
        let error = ServiceError(message: "SoundCloud: offline (HTTP 404)", httpService: "SoundCloud", httpStatus: 429)
        XCTAssertFalse(RemovedTracks.isRemoved(ref: "sc:1", error: error))
    }

    func testBrokenRowsKeepOccurrenceLimitAndUniqueCount() {
        let a = makeTrack("sc:1", "A"), b = makeTrack("sc:2", "B"), c = makeTrack("ym:1", "C")
        let result = RemovedTracks.Broken(tracks: [a,c,b,a], removed: [a.ref,b.ref,c.ref], indices: [0,1])
        XCTAssertEqual(result.count, 2)
        XCTAssertEqual(result.allowed, [a])
        XCTAssertEqual(result.excluded, 2)
    }

    func testMarkAndUnmark() {
        let defaults = UserDefaults(suiteName: "RemovedTracksTests")!
        defaults.removePersistentDomain(forName: "RemovedTracksTests")
        let store = RemovedTracks(defaults: defaults)
        store.mark("sc:1", true)
        XCTAssertTrue(store.refs.contains("sc:1"))
        XCTAssertTrue(RemovedTracks(defaults: defaults).refs.contains("sc:1"))
        store.mark("sc:1", false)
        XCTAssertTrue(store.refs.isEmpty)
    }
}
