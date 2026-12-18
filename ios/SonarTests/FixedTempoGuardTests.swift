import XCTest
@testable import Sonar

// Подбор «В темпе трека»: решение «продолжать / молча / что сказать» (зеркало FixedTempoGuardTest.kt на Android).
// Баг: подбор находил темп и треки, но итог не говорился. Автоплей дописывал хвост, человек ставил паузу — и подбор
// молча бросался; отмена шита тоже убивала его без слова.
final class FixedTempoGuardTests: XCTestCase {
    private let start = FixedTempoSnapshot(account: "u1", ref: "sc:1", context: "Любимые", inRoom: false, isRecap: false, remote: false, rate: 1)

    private func verdict(_ now: FixedTempoSnapshot, cancelled: Bool = false, offline: Bool = false) -> FixedTempoVerdict {
        FixedTempoGuard.check(start: start, now: now, cancelled: cancelled, offline: offline)
    }

    private func changed(account: String? = nil, ref: String?? = nil, context: String? = nil, inRoom: Bool = false,
                         isRecap: Bool = false, remote: Bool = false, rate: Double? = nil) -> FixedTempoSnapshot {
        FixedTempoSnapshot(account: account ?? start.account, ref: ref ?? start.ref, context: context ?? start.context, inRoom: inRoom, isRecap: isRecap, remote: remote, rate: rate ?? start.rate)
    }

    func testSameStateContinues() {
        XCTAssertEqual(verdict(start), .ok)
        XCTAssertNil(FixedTempoGuard.message(for: .ok))
    }

    /// Дописанный хвост, другая позиция или очередь, перемотка, пауза, shuffle / repeat — на подбор не влияют:
    /// в снимке только трек, контекст и аккаунт (счётчика «ручных действий» в нём нет). Пока трек тот же — продолжаем.
    func testQueuePositionSeekPauseDoNotChangeVerdict() {
        XCTAssertEqual(verdict(changed()), .ok)
        XCTAssertEqual(verdict(changed(ref: "sc:1")), .ok)
    }

    /// Поля снимка — ровно те, что нужны; счётчик действий с плеером обратно не пролезет.
    func testSnapshotHoldsOnlyTrackContextAccount() {
        let labels = Mirror(reflecting: start).children.compactMap(\.label)
        XCTAssertEqual(labels, ["account", "ref", "context", "inRoom", "isRecap", "remote", "rate"])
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

    func testManualRateChangeIsUnsafeWithRetryText() {
        XCTAssertEqual(verdict(changed(rate: 1.1)), .unsafe)
        XCTAssertEqual(verdict(changed(rate: 1.00005)), .ok)
        XCTAssertEqual(FixedTempoGuard.message(for: .unsafe), "Сейчас режим не включился. Попробуй ещё раз.")
    }

    func testEveryVerdictExceptOkAndCancelledHasText() {
        for verdict in [FixedTempoVerdict.offline, .changed, .unsafe] {
            XCTAssertNotNil(FixedTempoGuard.message(for: verdict), "\(verdict)")
        }
    }
}
