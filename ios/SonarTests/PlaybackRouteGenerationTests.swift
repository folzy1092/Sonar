import Foundation
import XCTest
@testable import Sonar

final class PlaybackRouteGenerationTests: XCTestCase {
    @MainActor
    func testPlayRequestSurvivesRouteChangeBeforeAttachment() {
        let trace = PlaybackRouteTrace()
        let second = NSObject()
        trace.requestedPlay(second)
        trace.change(at: 1)
        let id = trace.identify(second)
        XCTAssertEqual(id.playRequest, 0)
        XCTAssertEqual(id.attached, -1)
        id.attached = trace.generation
        XCTAssertEqual(id.attached, 1)
        XCTAssertEqual(id.playRequest, 0)
        XCTAssertEqual(trace.identify(NSObject()).playRequest, -1)
    }
}
