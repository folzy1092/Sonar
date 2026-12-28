import XCTest
@testable import Sonar

// Подписи вариантов и сведения для диагностики.

final class BlendViewTests: XCTestCase {
    private let aMinor = 21
    private let eMinor = 16

    func testButtonLabel() {
        XCTAssertEqual(BlendView.buttonLabel(on: true, type: .auto), "Авто")
        XCTAssertEqual(BlendView.buttonLabel(on: true, type: .bass), "Бас")
        XCTAssertEqual(BlendView.buttonLabel(on: false, type: .bass), "")
    }

    func testAnalysisLine() {
        var a = BlendFixtures.track("a", key: aMinor)
        a.loudness = -9.84
        XCTAssertEqual(BlendView.analysisLine(a), "128.0 BPM · \(String(format: "%.2f", a.bpmConf)) · 8A · \(String(format: "%.2f", a.keyConf)) · −9.8 LUFS")
        a.key = nil
        XCTAssertTrue(BlendView.analysisLine(a).contains(" · — · "))
    }

    func testMinusSign() {
        XCTAssertEqual(BlendView.minus(-9.84, 1), "−9.8")
        XCTAssertEqual(BlendView.minus(-0.01, 1), "0.0")
        XCTAssertEqual(BlendView.minus(3), "3")
    }

    func testPhaseText() {
        XCTAssertEqual(BlendView.phaseText(.running), "Отладка::идёт")
        XCTAssertEqual(BlendView.phaseText(.fallback), "Отладка::кроссфейд")
    }
}
