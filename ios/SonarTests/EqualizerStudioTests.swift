import Foundation
import XCTest
@testable import Sonar

final class EqualizerStudioTests: XCTestCase {
    private func curve(_ value: Double) -> [Double] { Array(repeating: value, count: 12) }

    @MainActor func testConsentPersistenceAndOwnerIsolation() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let a = dir.appendingPathComponent("one")
        let b = dir.appendingPathComponent("two")
        let wired = try XCTUnwrap(EqualizerStudio.Output(type: "headphones", uid: "fixture-private"))
        let other = try XCTUnwrap(EqualizerStudio.Output(type: "headphones", uid: "fixture-other"))
        XCTAssertNil(EqualizerStudio.Output(type: "speaker", uid: "  "))
        let studio = EqualizerStudio()
        studio.synchronize(owner: a, epoch: 1, output: wired)
        XCTAssertFalse(FileManager.default.fileExists(atPath: a.path))
        XCTAssertTrue(studio.save(.phones, gains: curve(3)))
        studio.synchronize(owner: a, epoch: 1, output: other)
        XCTAssertNil(studio.active)
        studio.synchronize(owner: a, epoch: 1, output: wired)
        XCTAssertNil(studio.active)
        XCTAssertFalse(studio.link(.phones, to: other))
        XCTAssertFalse(studio.link(.car, to: wired))
        XCTAssertTrue(studio.link(.phones, to: wired))
        let bytes = try Data(contentsOf: a.appendingPathComponent("equalizer-profiles-v1.json"))
        XCTAssertFalse(String(decoding: bytes, as: UTF8.self).contains("fixture-private"))
        studio.useSession(curve(7))
        studio.synchronize(owner: b, epoch: 2, output: wired)
        XCTAssertFalse(studio.has(.phones))
        XCTAssertNil(studio.session)
        XCTAssertNil(studio.active)
        let restored = EqualizerStudio()
        restored.synchronize(owner: a, epoch: 3, output: wired)
        XCTAssertEqual(restored.active, .phones)
        XCTAssertEqual(restored.linkCount, 1)
        restored.synchronize(owner: a, epoch: 3, output: nil)
        XCTAssertNil(restored.active)
        restored.synchronize(owner: a, epoch: 3, output: wired)
        XCTAssertTrue(restored.link(nil, to: wired))
        restored.synchronize(owner: a, epoch: 4, output: wired)
        XCTAssertNil(restored.active)
        XCTAssertTrue(restored.link(.phones, to: wired))
        restored.unlinkAll()
        restored.synchronize(owner: a, epoch: 5, output: wired)
        XCTAssertNil(restored.active)
        XCTAssertEqual(restored.linkCount, 0)
    }

    @MainActor func testLayerPrecedenceLegacyTrackAndExactCancellation() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let studio = EqualizerStudio()
        let track = curve(4), session = curve(3), device = curve(2), base = curve(1)
        studio.synchronize(owner: dir, epoch: 1, output: nil)
        XCTAssertEqual(studio.layer(track: nil, own: true), .track)
        XCTAssertTrue(studio.save(.car, gains: device))
        XCTAssertEqual(studio.effective(track: nil, own: true, general: base), device)
        studio.useSession(session)
        XCTAssertEqual(studio.effective(track: nil, own: true, general: base), session)
        XCTAssertEqual(studio.effective(track: track, own: true, general: base), track)
        studio.useTrack(false)
        XCTAssertEqual(studio.effective(track: track, own: true, general: base), session)
        studio.preview = curve(-1)
        studio.audition = EqualizerAudition()
        studio.useSession(nil)
        XCTAssertNil(studio.preview)
        XCTAssertNil(studio.audition)
        XCTAssertEqual(studio.effective(track: track, own: true, general: base), device)
        studio.select(nil)
        XCTAssertEqual(studio.effective(track: track, own: true, general: base), base)
        studio.trackChanged()
        XCTAssertEqual(studio.effective(track: track, own: true, general: base), track)
        studio.useSession(session)
        studio.synchronize(owner: dir, epoch: 2, output: nil)
        XCTAssertNil(studio.session)
        XCTAssertTrue(studio.has(.car))
    }

    @MainActor func testInvalidGainsAndBrokenFileCannotReplaceSavedCurve() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let studio = EqualizerStudio()
        studio.synchronize(owner: dir, epoch: 1, output: nil)
        XCTAssertTrue(studio.save(.speaker, gains: curve(2)))
        for invalid in [curve(.nan), curve(13), [0], []] {
            XCTAssertFalse(studio.save(.speaker, gains: invalid))
            XCTAssertEqual(studio.effective(track: nil, own: false, general: curve(0)), curve(2))
        }
        let file = dir.appendingPathComponent("equalizer-profiles-v1.json")
        let broken = Data("x".utf8)
        try broken.write(to: file)
        studio.synchronize(owner: dir, epoch: 2, output: nil)
        XCTAssertFalse(studio.ready)
        XCTAssertFalse(studio.save(.speaker, gains: curve(1)))
        XCTAssertEqual(try Data(contentsOf: file), broken)
        studio.synchronize(owner: nil, epoch: 3, output: nil)
        XCTAssertFalse(studio.ready)
        XCTAssertFalse(studio.save(.phones, gains: curve(2)))
    }

    func testABDoesNotAccumulateRoundingAndPreservesExactOriginal() {
        let original = curve(0.123456789)
        var blend = EqualizerBlend(original, name: "start", revision: 4)
        XCTAssertEqual(blend.gains, original)
        blend.pick(.init(name: "B", gains: curve(8)))
        XCTAssertEqual(blend.gains, curve(8))
        blend.listen(.a)
        XCTAssertEqual(blend.gains, original)
        blend.pick(.init(name: "A", gains: curve(-4)))
        for i in 0...2000 {
            blend.balance = Double(i % 100) / 100
            blend.balance = 0.25
            XCTAssertEqual(blend.gains, curve(-1))
        }
        blend.pick(.init(name: "bad", gains: [1]))
        XCTAssertEqual(blend.gains, curve(-1))
        XCTAssertEqual(blend.original, original)
        XCTAssertEqual(blend.revision, 4)
        blend.balance = .nan
        XCTAssertEqual(blend.gains, curve(-4))
    }
}
