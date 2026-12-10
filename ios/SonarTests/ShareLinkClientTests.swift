import XCTest
@testable import Sonar

/// Быстрая ссылка «Поделиться» треком: код у сервера ≤ 1,5 с и кэш кодов — те же случаи, что `quickShareLink`
/// в `windows/src/lib/share.test.ts`: кэш по аккаунту, таймаут без ожидания запроса.
@MainActor
final class ShareLinkClientTests: XCTestCase {
    private let ref = "sc:123"
    private let userA = "user-a"
    private let userB = "user-b"

    override func setUp() async throws {
        ShareLinkClient.clearCodes()
    }

    override func tearDown() async throws {
        ShareLinkClient.clearCodes()
    }

    /// Ждать, пока условие не станет истинным (запрос после таймаута идёт в своей задаче).
    private func waitFor(_ check: @escaping @MainActor () -> Bool) async {
        for _ in 0 ..< 300 {
            if check() { return }
            try? await Task.sleep(nanoseconds: 10_000_000)
        }
        XCTFail("не дождались")
    }

    private func resolve(
        user: String? = nil,
        current: String? = nil,
        wait: Duration = .seconds(5),
        fetch: @escaping @Sendable () async -> String?
    ) async -> String? {
        let owner = user ?? userA
        let now = current ?? owner
        return await ShareLinkClient.resolveCode(ref: ref, userId: owner, wait: wait, currentUserId: { now }, fetch: fetch)
    }

    private func scData() -> ShareData {
        ShareData(t: "t", a: "a", d: nil, c: nil, src: "sc", ids: ["sc": "123"], sl: nil, play: nil, by: nil)
    }

    func testCodeInTimeIsReturnedAndCached() async {
        let code = await resolve { "AbC1234" }
        XCTAssertEqual(code, "AbC1234")
        XCTAssertEqual(ShareLinkClient.cachedCode(ref: ref, userId: userA), "AbC1234")
    }

    func testLateCodeIsCachedAndNextTapNeedsNoNetwork() async {
        let late = await resolve(wait: .milliseconds(10)) {
            try? await Task.sleep(for: .milliseconds(150))
            return "AbC1234"
        }
        XCTAssertNil(late, "не успели — длинная ссылка")
        await waitFor { ShareLinkClient.cachedCode(ref: self.ref, userId: self.userA) == "AbC1234" }

        // повторное нажатие: сети нет (запрос упал бы), код отдаёт кэш
        let again = await resolve(wait: .milliseconds(10)) { nil }
        XCTAssertEqual(again, "AbC1234")
    }

    func testTimeoutDoesNotWaitForSlowRequest() async {
        let clock = ContinuousClock()
        let start = clock.now
        let code = await resolve(wait: .milliseconds(10)) {
            try? await Task.sleep(for: .milliseconds(500))
            return "AbC1234"
        }
        let elapsed = clock.now - start
        XCTAssertNil(code)
        XCTAssertLessThan(elapsed, .milliseconds(200), "таймаут не должен ждать запрос")
        // поздний код всё равно попадает в кэш
        await waitFor { ShareLinkClient.cachedCode(ref: self.ref, userId: self.userA) == "AbC1234" }
    }

    func testInvalidCodeIsNotCached() async {
        for bad in ["short", "toolong99", "ab-1234", "Ab Cd12", ""] {
            let code = await resolve { bad }
            XCTAssertNil(code, bad)
            XCTAssertNil(ShareLinkClient.cachedCode(ref: ref, userId: userA), bad)
        }
    }

    func testFailedRequestGivesNothingAndIsNotCached() async {
        let code = await resolve { nil }
        XCTAssertNil(code)
        XCTAssertNil(ShareLinkClient.cachedCode(ref: ref, userId: userA))
    }

    func testAccountsDoNotShareCache() async {
        _ = await resolve(user: userA) { "AbC1234" }
        XCTAssertNil(ShareLinkClient.cachedCode(ref: ref, userId: userB), "код A чужому не отдаём")

        let other = await resolve(user: userB) { "Zz98765" }
        XCTAssertEqual(other, "Zz98765", "у B свой запрос, не кэш A")
        XCTAssertEqual(ShareLinkClient.cachedCode(ref: ref, userId: userA), "AbC1234")
        XCTAssertEqual(ShareLinkClient.cachedCode(ref: ref, userId: userB), "Zz98765")
    }

    func testLateCodeAfterAccountChangeIsNotWritten() async {
        let late = await resolve(user: userA, current: userB, wait: .milliseconds(10)) {
            try? await Task.sleep(for: .milliseconds(100))
            return "AbC1234"
        }
        XCTAssertNil(late)
        try? await Task.sleep(for: .milliseconds(300))
        XCTAssertNil(ShareLinkClient.cachedCode(ref: ref, userId: userA))
        XCTAssertNil(ShareLinkClient.cachedCode(ref: ref, userId: userB))
    }

    func testClearCodesForgetsEverything() async {
        _ = await resolve { "AbC1234" }
        ShareLinkClient.clearCodes()
        XCTAssertNil(ShareLinkClient.cachedCode(ref: ref, userId: userA))
    }

    func testCacheKeyIsRefOfSharedTrack() {
        let data = ShareData(t: "t", a: "a", d: nil, c: nil, src: "ym", ids: ["ym": "42", "sc": "7"], sl: nil, play: nil, by: nil)
        XCTAssertEqual(ShareLinkClient.cacheKey(data), "ym:42")
        let bare = ShareData(t: "t", a: "a", d: nil, c: nil, src: "ym", ids: [:], sl: nil, play: nil, by: nil)
        XCTAssertNil(ShareLinkClient.cacheKey(bare))
    }

    func testQuickReportsFailureOnlyWhenRequestWasPossible() {
        XCTAssertTrue(ShareLinkClient.Quick(code: nil, asked: true).failed, "вошёл и онлайн, кода нет — подпись нужна")
        XCTAssertFalse(ShareLinkClient.Quick(code: nil, asked: false).failed, "офлайн или не вошёл — молча длинная")
        let ok = ShareLinkClient.Quick(code: "AbC1234", asked: true)
        XCTAssertTrue(ok.short)
        XCTAssertFalse(ok.failed)
    }

    func testQuickCodeFromCacheForSignedInUser() async {
        _ = await resolve { "AbC1234" }
        let quick = await ShareLinkClient.quickCode(for: scData(), userId: userA, currentUserId: { self.userA },
                                                    wait: .seconds(5), fetch: nil)
        XCTAssertEqual(quick, .init(code: "AbC1234", asked: true))
    }

    func testQuickCodeSignedOutIgnoresCacheAndAsksNothing() async {
        _ = await resolve { "AbC1234" }
        let quick = await ShareLinkClient.quickCode(for: scData(), userId: nil, currentUserId: { nil },
                                                    wait: .seconds(5)) { "AbC1234" }
        XCTAssertEqual(quick, .init(code: nil, asked: false))
        XCTAssertFalse(quick.failed)
    }

    func testQuickCodeOtherAccountDoesNotGetCachedCode() async {
        _ = await resolve(user: userA) { "AbC1234" }
        let quick = await ShareLinkClient.quickCode(for: scData(), userId: userB, currentUserId: { self.userB },
                                                    wait: .seconds(5)) { nil }
        XCTAssertEqual(quick, .init(code: nil, asked: true))
        XCTAssertTrue(quick.failed)
    }

    func testQuickCodeSignedInOfflineWithoutCacheIsNotAsked() async {
        let quick = await ShareLinkClient.quickCode(for: scData(), userId: userA, currentUserId: { self.userA },
                                                    wait: .seconds(5), fetch: nil)
        XCTAssertEqual(quick, .init(code: nil, asked: false))
    }
}
