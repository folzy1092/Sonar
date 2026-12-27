import SwiftUI
import XCTest
@testable import Sonar

@MainActor
final class BlendPreviewViewTests: XCTestCase {
    func testLongLanguageGraphAndRulerAtNarrowWidth() throws {
        let settings = SettingsStore.shared
        let before = settings.value(Lang.settingKey)
        defer { settings.set(Lang.settingKey, before ?? .string(""), fromSync: true) }
        let plan = BlendFixtures.planOf(.bass) {
            $0.bars = 8
            $0.tempoA = 120
            $0.tempoB = 120
            $0.outMs = 84000
            $0.endAMs = 100000
            $0.bassSwapBar = 4
        }
        let tool = BlendPreview(plan: plan, bpmA: 120, bpmB: 120, durationA: 120000, durationB: 120000,
                                stableA: true, stableB: true)
        var draft = BlendPreview.Draft()
        draft.set(.swap, to: 17, in: tool)
        let timing = BlendVocalTiming(confidence: 1, spans: [.init(startMs: 86000, endMs: 89900, role: .main)])
        let graph = try XCTUnwrap(BlendPreviewLanes(tool, marks: draft.state.marks, a: timing, b: nil))
        for lang in Lang.allCases {
            settings.set(Lang.settingKey, .string(lang.rawValue), fromSync: true)
            let source = BlendPreviewTime.clock(tool.ms(17))
            let relative = BlendPreviewTime.seconds(try XCTUnwrap(graph.swap) * graph.seconds)
            XCTAssertTrue(source.hasPrefix("1:32"))
            XCTAssertFalse(relative.contains("1:32"))
            for key in ["Начало", "Конец", "Настроить пробу", "Передача баса", "Привязка к долям", "Конец перехода",
                        "Начало перехода", "Без разметки вокала", "Применить к пробе B"] where lang != .ru {
                XCTAssertNotNil(I18n.dictionaries[lang]?[key], "\(lang): \(key)")
            }
            let sample = VStack(alignment: .leading, spacing: 14) {
                BlendPreviewGraph(lanes: graph, titleA: "Nachts zwischen unzähligen leuchtenden Sternen",
                                  titleB: "Медленный поезд. Инструментальная версия")
                BlendPreviewAdjustment(tool: tool, draft: draft, typing: false, change: { _ in })
                PreviewButtons {
                    PreviewAction(t("Сохранить пробу"), selected: true) {}
                    PreviewAction(t("Рецепт перехода")) {}
                }
            }
            .foregroundStyle(Theme.text)
            .padding(18)
            .background(Theme.background)
            .environment(\.colorScheme, .dark)
            .environment(\.dynamicTypeSize, lang == .de ? .accessibility1 : .large)
            let host = UIHostingController(rootView: sample)
            host.safeAreaRegions = []
            let size = host.sizeThatFits(in: CGSize(width: 320, height: 4096))
            let window = UIWindow(frame: CGRect(origin: .zero, size: size))
            window.rootViewController = host
            window.isHidden = false
            defer { window.isHidden = true }
            window.layoutIfNeeded()
            host.view.layoutIfNeeded()
            let format = UIGraphicsImageRendererFormat()
            format.scale = 1
            let image = UIGraphicsImageRenderer(bounds: host.view.bounds, format: format).image { _ in
                host.view.drawHierarchy(in: host.view.bounds, afterScreenUpdates: true)
            }
            XCTAssertEqual(image.size.width, 320, accuracy: 1)
            XCTAssertGreaterThan(image.size.height, 400)
            let attachment = XCTAttachment(image: image)
            attachment.name = "BlendPreview-320-" + lang.rawValue
            attachment.lifetime = .keepAlways
            add(attachment)
        }
    }
}
