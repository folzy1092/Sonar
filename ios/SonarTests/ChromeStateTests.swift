import XCTest
@testable import Sonar

@MainActor
final class ChromeStateTests: XCTestCase {
    func testSmallScrollKeepsBarExpanded() {
        let chrome = ChromeState()
        chrome.scrolled(to: 10)
        chrome.scrolled(to: 20)
        XCTAssertFalse(chrome.collapsed)
    }

    func testScrollDownCollapsesAndUpExpands() {
        let chrome = ChromeState()
        chrome.scrolled(to: 30)
        XCTAssertTrue(chrome.collapsed)
        chrome.scrolled(to: 200)
        chrome.scrolled(to: 190)
        XCTAssertTrue(chrome.collapsed, "мелкий откат вверх не разворачивает")
        chrome.scrolled(to: 170)
        XCTAssertFalse(chrome.collapsed)
    }

    func testTopEdgeAlwaysExpands() {
        let chrome = ChromeState()
        chrome.scrolled(to: 100)
        chrome.scrolled(to: 0)
        XCTAssertFalse(chrome.collapsed)
    }

    func testDeepLinks() {
        XCTAssertEqual(DeepLink(URL(string: "sonar://track/sc:123")!), .track("sc:123"))
        XCTAssertEqual(DeepLink(URL(string: "sonar://track/sc%3A123")!), .track("sc:123"))
        XCTAssertNil(DeepLink(URL(string: "sonar://track/sc%253A123")!))
        XCTAssertNil(DeepLink(URL(string: "sonar://track/sc%3A123%2F9")!))
        for bad in ["sonar://track/sc:123/extra", "sonar://track/local:3", "sonar://track/yt:short",
                    "sonar://track/sc:123?extra=1", "sonar://track:12/sc:123", "sonar://someone@track/sc:123"] {
            XCTAssertNil(DeepLink(URL(string: bad)!))
        }
        XCTAssertEqual(DeepLink(URL(string: "sonar://user/folzy")!), .user("folzy"))
        XCTAssertNil(DeepLink(URL(string: "https://try-sonar.ru")!))
    }
}

final class TabTapTests: XCTestCase {
    func testOtherTabIsSelected() {
        XCTAssertEqual(TabTap.of(.library, current: .home, collapsed: false), .select)
        XCTAssertEqual(TabTap.of(.search, current: .profile, collapsed: true), .select)
    }

    func testCurrentTabGoesToTop() {
        XCTAssertEqual(TabTap.of(.profile, current: .profile, collapsed: false), .toTop)
    }

    func testCollapsedCircleOnlyExpands() {
        for tab in Tab.allCases {
            XCTAssertEqual(TabTap.of(tab, current: tab, collapsed: true), .expand,
                           "левый круг свёрнутой панели только разворачивает её (IOS_COMPACT Э4)")
        }
    }
}

@MainActor
final class ChromeExpandTests: XCTestCase {
    func testExpandButtonDoesNotRecollapseAtOnce() {
        let chrome = ChromeState()
        chrome.scrolled(to: 300)
        XCTAssertTrue(chrome.collapsed)
        chrome.expand()
        chrome.scrolled(to: 302)
        chrome.scrolled(to: 310)
        XCTAssertFalse(chrome.collapsed, "после разворота кнопкой мелкая прокрутка не сворачивает")
        chrome.scrolled(to: 340)
        XCTAssertTrue(chrome.collapsed)
        chrome.select(.library)
        XCTAssertFalse(chrome.collapsed)
        XCTAssertEqual(chrome.tab, .library)
    }
}

@MainActor
final class ChromeNestedTests: XCTestCase {
    func testNestedScreenIgnoresScroll() {
        let chrome = ChromeState()
        chrome.nested = true
        chrome.scrolled(to: 500)
        XCTAssertFalse(chrome.collapsed, "на вложенном экране прокрутка панель не трогает")
        chrome.nested = false
        chrome.scrolled(to: 510)
        XCTAssertFalse(chrome.collapsed, "вернулись в корень — опора с нового места, мелочь не сворачивает")
        chrome.scrolled(to: 560)
        XCTAssertTrue(chrome.collapsed)
    }
}
