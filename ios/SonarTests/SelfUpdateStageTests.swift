import XCTest
@testable import Sonar

/// Стадии обновления, на которых плеер молчит: от запуска сервера до установки включительно.
final class SelfUpdateStageTests: XCTestCase {
    func testBlocksAudioFromStartingServerToInstalling() {
        XCTAssertTrue(SelfUpdateStage.startingServer.blocksAudio)
        XCTAssertTrue(SelfUpdateStage.waitingForConfirmation(hint: false).blocksAudio)
        XCTAssertTrue(SelfUpdateStage.waitingForConfirmation(hint: true).blocksAudio)
        XCTAssertTrue(SelfUpdateStage.sending(sent: 10, total: 100).blocksAudio)
        XCTAssertTrue(SelfUpdateStage.installing.blocksAudio)
    }

    func testDoesNotBlockAudioBeforeServerOrAfterFailure() {
        XCTAssertFalse(SelfUpdateStage.idle.blocksAudio)
        XCTAssertFalse(SelfUpdateStage.downloading(received: 1, total: 2).blocksAudio)
        XCTAssertFalse(SelfUpdateStage.unpacking(0.5).blocksAudio)
        XCTAssertFalse(SelfUpdateStage.signing.blocksAudio)
        XCTAssertFalse(SelfUpdateStage.packing(0.5).blocksAudio)
        XCTAssertFalse(SelfUpdateStage.failed("x").blocksAudio)
    }
}
