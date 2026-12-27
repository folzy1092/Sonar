import XCTest
@testable import Sonar

// Подбор «В темпе трека»: решение «продолжать / молча / что сказать» (зеркало FixedTempoGuardTest.kt на Android).
// Баг: подбор находил темп и треки, но итог не говорился. Автоплей дописывал хвост, человек ставил паузу — и подбор
// молча бросался; отмена шита тоже убивала его без слова.
final class FixedTempoGuardTests: XCTestCase {
    private let start = FixedTempoSnapshot(account: "u1", ref: "sc:1", context: "Любимые", inRoom: false, isRecap: false, remote: false, rate: 1, queueRevision: 7)

    private func verdict(_ now: FixedTempoSnapshot, cancelled: Bool = false, offline: Bool = false) -> FixedTempoVerdict {
        FixedTempoGuard.check(start: start, now: now, cancelled: cancelled, offline: offline)
    }

    private func changed(account: String? = nil, ref: String?? = nil, context: String? = nil, inRoom: Bool = false,
                         isRecap: Bool = false, remote: Bool = false, rate: Double? = nil, queueRevision: UInt64? = nil) -> FixedTempoSnapshot {
        FixedTempoSnapshot(account: account ?? start.account, ref: ref ?? start.ref, context: context ?? start.context, inRoom: inRoom, isRecap: isRecap, remote: remote, rate: rate ?? start.rate, queueRevision: queueRevision ?? start.queueRevision)
    }

    func testPauseWhilePreparingDifferentSeedCancelsAutoplay() {
        var before = FixedTempoSnapshot(account: "a", ref: "playing", context: "list", inRoom: false,
                                        isRecap: false, remote: false, rate: 1, queueRevision: 1)
        before.pauseSequence = 1
        var paused = before
        paused.pauseSequence = 2
        XCTAssertEqual(FixedTempoGuard.check(start: before, now: paused, cancelled: false, offline: false), .cancelled)
        before.pauseSequence = nil
        paused.pauseSequence = nil
        XCTAssertEqual(FixedTempoGuard.check(start: before, now: paused, cancelled: false, offline: false), .ok)
    }

    func testSameStateContinues() {
        XCTAssertEqual(verdict(start), .ok)
        XCTAssertNil(FixedTempoGuard.message(for: .ok))
    }

    /// Автодогрузка, позиция, перемотка, пауза и shuffle / repeat не меняют поколение ручной правки списка.
    func testQueuePositionSeekPauseDoNotChangeVerdict() {
        XCTAssertEqual(verdict(changed()), .ok)
        XCTAssertEqual(verdict(changed(ref: "sc:1")), .ok)
    }

    /// Счётчик пауз нужен только при запуске с другой записи. Ручная правка очереди учитывается отдельно.
    func testSnapshotHoldsNarrowQueueRevision() {
        let labels = Mirror(reflecting: start).children.compactMap(\.label)
        XCTAssertEqual(labels, ["account", "ref", "context", "inRoom", "isRecap", "remote", "rate", "queueRevision", "pauseSequence"])
        XCTAssertNil(start.pauseSequence)
    }

    func testCancelledTaskIsSilentEvenIfEverythingChanged() {
        let now = changed(account: "u2", ref: "sc:2")
        XCTAssertEqual(verdict(now, cancelled: true, offline: true), .cancelled)
        XCTAssertNil(FixedTempoGuard.message(for: .cancelled))
    }

    func testOfflineSaysNoNetwork() {
        XCTAssertEqual(verdict(start, offline: true), .offline)
        XCTAssertEqual(FixedTempoGuard.message(for: .offline), "Нет сети для подбора по темпу")
    }

    func testTrackChangeSaysCancelled() {
        XCTAssertEqual(verdict(changed(ref: "sc:2")), .changed)
        XCTAssertEqual(verdict(changed(ref: .some(nil))), .changed)
        XCTAssertEqual(FixedTempoGuard.message(for: .changed), "Подбор по темпу отменён: сменился трек")
    }

    /// Тот же первый трек, но «Слушать» нажали на другом плейлисте — очередь другая, подбор отменяется.
    func testSameTrackInOtherContextSaysCancelled() {
        XCTAssertEqual(verdict(changed(context: "Плейлист «Дорога»")), .changed)
        XCTAssertEqual(verdict(changed(context: "")), .changed)
        XCTAssertEqual(FixedTempoGuard.message(for: .changed), "Подбор по темпу отменён: сменился трек")
    }

    func testSameTrackSameContextContinues() {
        XCTAssertEqual(verdict(changed(context: "Любимые")), .ok)
    }

    func testAccountRoomRecapRemoteSayCancelled() {
        XCTAssertEqual(verdict(changed(account: "u2")), .changed)
        XCTAssertEqual(verdict(changed(inRoom: true)), .changed)
        XCTAssertEqual(verdict(changed(isRecap: true)), .changed)
        XCTAssertEqual(verdict(changed(remote: true)), .changed)
    }

    func testManualQueueEditCancelsEvenIfTrackContextAndRateAreTheSame() {
        let afterEdit = changed(queueRevision: 8)
        XCTAssertEqual(verdict(afterEdit), .queueEdited)
        XCTAssertEqual(FixedTempoGuard.message(for: .queueEdited), "Сейчас режим не включился. Попробуй ещё раз.")
    }

    func testManualRateChangeIsUnsafeWithRetryText() {
        XCTAssertEqual(verdict(changed(rate: 1.1)), .unsafe)
        XCTAssertEqual(verdict(changed(rate: 1.00005)), .ok)
        XCTAssertEqual(FixedTempoGuard.message(for: .unsafe), "Сейчас режим не включился. Попробуй ещё раз.")
    }

    func testEveryVerdictExceptOkAndCancelledHasText() {
        for verdict in [FixedTempoVerdict.offline, .changed, .queueEdited, .unsafe] {
            XCTAssertNotNil(FixedTempoGuard.message(for: verdict), "\(verdict)")
        }
    }
}
