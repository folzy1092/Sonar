import XCTest
@testable import Sonar

/// Кнопки полного плеера (`Features/Player/ControlsLayout.swift`, PLAYER_D4 §2.1): состав, подпись скорости, цели касания,
/// ширина колонки. Состав iPhone свой (PLAYER_D4 §8), у ПК — `controls-layout.test.ts`.
final class PlayerControlsLayoutTests: XCTestCase {
    private typealias Bottom = PlayerMetrics.Bottom

    func testColumnFollowsCoverEdge() {
        let narrowest = PlayerControlsLayout.columnMinimumWidth
        // высокий экран — обложка во всю ширину: колонка как раньше, 10 от поля плеера
        XCTAssertEqual(CoverColumn.inset(area: CGSize(width: 339, height: 500), style: .standard, minimum: 10, narrowest: narrowest), 10)
        // обложка ужата высотой — колонка по её краю
        let inset = CoverColumn.inset(area: CGSize(width: 390, height: 336), style: .standard, minimum: 10, narrowest: narrowest)
        XCTAssertEqual(inset, (390 - 300) / 2)
        // совсем низко — не уже кнопок
        let tight = CoverColumn.inset(area: CGSize(width: 390, height: 150), style: .standard, minimum: 10, narrowest: narrowest)
        XCTAssertEqual(390 - tight * 2, narrowest, accuracy: 0.001)
        XCTAssertEqual(CoverColumn.inset(area: CGSize(width: 390, height: 200), style: .large, minimum: 10, narrowest: narrowest), 10)
    }

    func testCapsuleOrder() {
        XCTAssertEqual(PlayerControlsLayout.transport.map(\.rawValue), ["repeat", "previous", "play", "next", "shuffle"])
        XCTAssertEqual(PlayerControlsLayout.capsule.map(\.rawValue), ["like", "add", "lyrics", "equalizer", "speed"])
        XCTAssertEqual(PlayerControlsLayout.transport.count, 5)
        XCTAssertEqual(PlayerControlsLayout.capsule.count, 5)
        XCTAssertEqual(PlayerControlsLayout.capsule.count, Bottom.IconCapsule.columns)
    }

    func testEveryButtonHasOnePlace() {
        let all = PlayerControlsLayout.transport + PlayerControlsLayout.capsule
        XCTAssertEqual(Set(all).count, all.count)
        XCTAssertEqual(Set(all), Set(PlayerControlsLayout.Button.allCases))
    }

    func testSpeedLabel() {
        XCTAssertEqual(PlayerControlsLayout.speedLabel(rate: 1), "1×")
        XCTAssertEqual(PlayerControlsLayout.speedLabel(rate: 0.75), "0.75×")
        XCTAssertEqual(PlayerControlsLayout.speedLabel(rate: 1.25), "1.25×")
        XCTAssertEqual(PlayerControlsLayout.speedLabel(rate: 2), "2×")
        XCTAssertEqual(PlayerControlsLayout.speedLabel(rate: 0.8), "0.8×")
    }

    /// После сведения `rate` неокруглённый (1.0003): кнопка скорости и «менялась» смотрят на значение до 0,01.
    func testSpeedButtonUsesRoundedRateAfterBlend() {
        let afterBlend: Float = 1.0003
        let shown = PlaybackEngine.displayRate(afterBlend)
        XCTAssertEqual(shown, 1)
        XCTAssertEqual(PlayerControlsLayout.speedLabel(rate: shown), "1×")
        let semitones = PlaybackEngine.displaySemitones(rate: afterBlend, pitch: 0, linked: true)
        XCTAssertEqual(semitones, 0)
        XCTAssertFalse(PlayerControlsLayout.speedChanged(rate: shown, semitones: semitones))
        // пресет «1.25×» подсвечивается и после сведения на 1.2504
        XCTAssertEqual(PlaybackEngine.displayRate(1.2504), 1.25)
        // настоящая скорость и свой тон остаются «менялись»
        XCTAssertTrue(PlayerControlsLayout.speedChanged(rate: PlaybackEngine.displayRate(1.067), semitones: 0))
        XCTAssertEqual(PlaybackEngine.displaySemitones(rate: 1.0003, pitch: 2, linked: false), 2)
    }

    func testCapsuleFitsNarrowestPhone() {
        // 375 − поля капсулы 12 × 2
        XCTAssertLessThanOrEqual(PlayerControlsLayout.capsuleMinimumWidth, 375 - Bottom.capsuleSideInset * 2)
        XCTAssertEqual(PlayerControlsLayout.capsuleMinimumWidth, 240)
    }

    func testTransportFitsNarrowestPhone() {
        // 375 − края 24 × 2: пять рамок помещаются, между ними остаются промежутки
        let row = 375 - Bottom.edgeInset * 2
        XCTAssertEqual(PlayerControlsLayout.transportContentWidth, 256)
        XCTAssertLessThan(PlayerControlsLayout.transportContentWidth, row)
        XCTAssertLessThanOrEqual(PlayerControlsLayout.columnMinimumWidth, row)
    }

    func testButtonsStayTappable() {
        // Apple HIG: цель касания не меньше 44 pt
        XCTAssertGreaterThanOrEqual(Bottom.IconCapsule.button, 44)
        XCTAssertGreaterThanOrEqual(Bottom.Transport.toggleFrame, 44)
        XCTAssertGreaterThanOrEqual(Bottom.Transport.skipFrame, 52)
        XCTAssertGreaterThanOrEqual(Bottom.Transport.playCircle, 64)
        // значок целиком внутри своей рамки
        XCTAssertLessThanOrEqual(Bottom.Transport.toggleIcon, Bottom.Transport.toggleFrame)
        XCTAssertLessThanOrEqual(Bottom.Transport.skipIcon, Bottom.Transport.skipFrame)
        XCTAssertLessThanOrEqual(Bottom.IconCapsule.lyricsActiveCircle, Bottom.IconCapsule.button)
        // кнопка влезает в капсулу
        XCTAssertLessThanOrEqual(Bottom.IconCapsule.button, Bottom.capsuleHeight)
    }

    func testSpeedChanged() {
        XCTAssertFalse(PlayerControlsLayout.speedChanged(rate: 1, semitones: 0))
        XCTAssertTrue(PlayerControlsLayout.speedChanged(rate: 0.75, semitones: 0))
        XCTAssertTrue(PlayerControlsLayout.speedChanged(rate: 1, semitones: 2))
        XCTAssertTrue(PlayerControlsLayout.speedChanged(rate: 1.25, semitones: -1))
    }
}
