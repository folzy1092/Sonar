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

final class PersonalInstallNoticeTests: XCTestCase {
    func testOnlyDifferentBundleHandoffCreatesSourceLocalNotice() throws {
        let suite = "PersonalInstallNoticeTests.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }

        XCTAssertNil(PersonalInstallNotice.load(sourceID: "com.example.old", from: defaults))
        XCTAssertNil(PersonalInstallNotice.record(sourceID: "com.example.old", targetID: "com.example.old", in: defaults))
        XCTAssertNil(PersonalInstallNotice.record(sourceID: nil, targetID: "com.example.new", in: defaults))
        var notice = try XCTUnwrap(PersonalInstallNotice.record(
            sourceID: "com.example.old", targetID: "com.example.new", in: defaults
        ))
        XCTAssertFalse(notice.acknowledged)
        XCTAssertEqual(PersonalInstallNotice.load(sourceID: "com.example.old", from: defaults), notice)
        XCTAssertNil(PersonalInstallNotice.load(sourceID: "com.example.new", from: defaults))

        notice.acknowledged = true
        notice.save(in: defaults)
        XCTAssertEqual(PersonalInstallNotice.load(sourceID: "com.example.old", from: defaults), notice)
    }
}
