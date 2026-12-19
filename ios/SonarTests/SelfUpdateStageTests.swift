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
    func testPreparedCopiesHaveDistinctLaunchRoutesAndPreserveSharedScheme() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let infoURL = root.appendingPathComponent("Info.plist")
        let canonical = "com.folzy.sonar"
        let custom = "example.owner.sonar"
        let shared = ["CFBundleURLSchemes": ["sonar"]]
        let input: [String: Any] = ["CFBundleIdentifier": canonical, "CFBundleURLTypes": [shared]]
        try PropertyListSerialization.data(fromPropertyList: input, format: .xml, options: 0).write(to: infoURL)

        func prepare(from source: String, to target: String) throws -> [String] {
            _ = try BundlePreparer.prepare(app: root, installed: .init(bundleId: source, plugIns: [], hasWatch: false),
                                           profileURL: nil, targetBundleId: target)
            let plist = try PropertyListSerialization.propertyList(from: Data(contentsOf: infoURL), format: nil)
            let info = try XCTUnwrap(plist as? [String: Any])
            let types = try XCTUnwrap(info["CFBundleURLTypes"] as? [[String: Any]])
            return types.flatMap { $0["CFBundleURLSchemes"] as? [String] ?? [] }
        }

        let canonicalRoute = try XCTUnwrap(BundlePreparer.personalLaunchURL(bundleID: canonical)?.scheme)
        let customRoute = try XCTUnwrap(BundlePreparer.personalLaunchURL(bundleID: custom)?.scheme)
        XCTAssertNotEqual(canonicalRoute, customRoute)
        XCTAssertNil(BundlePreparer.personalLaunchURL(bundleID: "example/invalid"))
        XCTAssertNil(PersonalInstallNotice(sourceID: custom.uppercased(), targetID: custom).launchURL)
        // The downloaded plist already has the default ID; custom → default still needs the target route.
        XCTAssertEqual(try prepare(from: custom, to: canonical), ["sonar", canonicalRoute])
        XCTAssertEqual(try prepare(from: canonical, to: custom), ["sonar", customRoute])
        XCTAssertEqual(try prepare(from: custom, to: custom), ["sonar", customRoute])
    }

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
        notice.userConfirmedNewCopy = true
        notice.save(in: defaults)
        XCTAssertEqual(PersonalInstallNotice.load(sourceID: "com.example.old", from: defaults), notice)
    }
}
