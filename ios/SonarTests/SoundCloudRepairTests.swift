import XCTest
@testable import Sonar

/// Починка ключей SoundCloud после 401 (`Core/Providers/SoundCloudRepair.swift`, docs/POLISH_PROMPT.md п. 8) —
/// те же случаи, что `services/sc_repair.rs` на ПК.
final class SoundCloudRepairTests: XCTestCase {
    private actor Seen {
        var calls: [String] = []
        func add(_ value: String) { calls.append(value) }
    }

    private struct NoToken: Error {}

    private static let unauthorized = ServiceError(message: "SoundCloud: HTTP 401")

    private func creds(_ id: String, _ token: String?) -> SoundCloudCreds {
        SoundCloudCreds(clientId: id, oauthToken: token)
    }

    /// Запрос проходит только с этими id и токеном; все попытки записываются.
    private func server(_ okId: String, _ okToken: String, _ seen: Seen) -> @Sendable (SoundCloudCreds) async throws -> Int {
        { creds in
            let token = creds.oauthToken ?? ""
            await seen.add("\(creds.clientId)/\(token)")
            guard creds.clientId == okId, token == okToken else { throw Self.unauthorized }
            return 7
        }
    }

    func testNewClientIdIsEnough() async throws {
        let seen = Seen()
        let out = await SoundCloudRepair.repair(old: creds("old", "tok"), error: Self.unauthorized,
                                                call: server("new", "tok", seen),
                                                freshId: { "new" }, relogin: { _ in XCTFail("тихий вход не нужен"); return .noCookie })
        XCTAssertEqual(try out.result.get(), 7)
        XCTAssertEqual(out.save?.creds.clientId, "new")
        XCTAssertEqual(out.save?.fix, .clientId)
        XCTAssertFalse(out.relogin)
        let calls = await seen.calls
        XCTAssertEqual(calls, ["new/tok"])
    }

    func testFallsBackToSilentReloginWithNewId() async throws {
        let seen = Seen()
        let out = await SoundCloudRepair.repair(old: creds("old", "tok"), error: Self.unauthorized,
                                                call: server("new", "fresh", seen),
                                                freshId: { "new" }, relogin: { _ in .fresh("fresh") })
        XCTAssertEqual(try out.result.get(), 7)
        XCTAssertEqual(out.save?.creds, creds("new", "fresh"))
        XCTAssertEqual(out.save?.fix, .token)
        let calls = await seen.calls
        XCTAssertEqual(calls, ["new/tok", "new/fresh"])
    }

    func testSameIdOnSiteGoesStraightToRelogin() async throws {
        let seen = Seen()
        let out = await SoundCloudRepair.repair(old: creds("old", "tok"), error: Self.unauthorized,
                                                call: server("old", "fresh", seen),
                                                freshId: { "old" }, relogin: { old in old == "tok" ? .fresh("fresh") : .noCookie })
        XCTAssertEqual(try out.result.get(), 7)
        let calls = await seen.calls
        XCTAssertEqual(calls, ["old/fresh"])
    }

    func testNothingHelpsAsksToLogInAgain() async {
        let seen = Seen()
        // тихий вход вернул тот же токен — повторять нечего
        let out = await SoundCloudRepair.repair(old: creds("old", "tok"), error: Self.unauthorized,
                                                call: server("x", "y", seen),
                                                freshId: { "new" }, relogin: { _ in .fresh("tok") })
        XCTAssertTrue(out.relogin)
        XCTAssertNil(out.save)
        XCTAssertThrowsError(try out.result.get()) { error in
            XCTAssertTrue((error as? ServiceError)?.message.contains("войди в SoundCloud заново") == true)
        }
        let calls = await seen.calls
        XCTAssertEqual(calls, ["new/tok"])
    }

    func testSiteUnreachableAndNoTokenKeepsOriginalError() async {
        let seen = Seen()
        let out = await SoundCloudRepair.repair(old: creds("own", nil), error: Self.unauthorized,
                                                call: server("x", "y", seen),
                                                freshId: { throw NoToken() },
                                                relogin: { _ in XCTFail("без токена входить нечем"); return .noCookie })
        XCTAssertFalse(out.relogin)
        XCTAssertNil(out.save)
        XCTAssertTrue(MusicCore.isAuthError(out.result.failure ?? NoToken()))
        let calls = await seen.calls
        XCTAssertTrue(calls.isEmpty)
    }

    func testOtherErrorWithNewIdStillSavesIt() async {
        // 404 на новом id: ключ подошёл, просто трека нет — id сохраняем, ошибку отдаём
        let out = await SoundCloudRepair.repair(old: creds("old", "tok"), error: Self.unauthorized,
                                                call: { creds -> Int in
                                                    throw creds.clientId == "new" ? ServiceError(message: "SoundCloud: HTTP 404") : Self.unauthorized
                                                },
                                                freshId: { "new" }, relogin: { _ in .noCookie })
        XCTAssertEqual((out.result.failure as? ServiceError)?.message, "SoundCloud: HTTP 404")
        XCTAssertEqual(out.save?.fix, .clientId)
    }

    func testJournalLinesCarryNoValues() {
        for line in [SoundCloudRepair.Fix.clientId.journal, SoundCloudRepair.Fix.token.journal, SoundCloudRepair.journalRelogin,
                     SoundCloudRepair.journalDeferred] {
            XCTAssertTrue(line.hasPrefix("SoundCloud: 401"))
        }
    }

    func testBannerStringsAreTranslated() {
        for key in ["Войди в SoundCloud заново", "Войти заново", "SoundCloud снова подключён", "Вход устарел"] {
            XCTAssertNotEqual(I18n.translate(key, lang: .en), key)
            XCTAssertNotEqual(I18n.translate(key, lang: .uk), key)
        }
    }

    // MARK: - Вход с сервера (IOS_COMPACT Э9)

    func testServerTokenBeforeRelogin() async throws {
        let seen = Seen()
        let out = await SoundCloudRepair.repair(old: creds("old", "tok"), error: Self.unauthorized,
                                                call: server("old", "pc", seen),
                                                freshId: { "old" }, relogin: { _ in .same },
                                                server: { SoundCloudCreds(clientId: "old", oauthToken: "pc") })
        XCTAssertEqual(try out.result.get(), 7)
        XCTAssertEqual(out.save?.fix, .server)
        XCTAssertEqual(out.save?.creds, creds("old", "pc"))
        XCTAssertFalse(out.relogin, "плашки нет — помог вход с сервера")
        XCTAssertEqual(out.notes, [SoundCloudRepair.SilentNote.sameCookie.rawValue])
    }

    func testPlaqueOnlyAfterServerToo() async throws {
        let seen = Seen()
        let out = await SoundCloudRepair.repair(old: creds("old", "tok"), error: Self.unauthorized,
                                                call: server("x", "never", seen),
                                                freshId: { "old" }, relogin: { _ in .fresh("fresh") },
                                                server: { SoundCloudCreds(clientId: "old", oauthToken: "pc") })
        XCTAssertTrue(out.relogin)
        let calls = await seen.calls
        XCTAssertEqual(calls, ["old/fresh", "old/pc"], "порядок: тихий вход, потом сервер")
        XCTAssertEqual(out.notes, [SoundCloudRepair.SilentNote.newCookieStill401.rawValue, SoundCloudRepair.journalServerStill401])
    }

    func testServerWithSameTokenIsSkipped() async throws {
        let seen = Seen()
        let out = await SoundCloudRepair.repair(old: creds("old", "tok"), error: Self.unauthorized,
                                                call: server("x", "never", seen),
                                                freshId: { "old" }, relogin: { _ in .noCookie },
                                                server: { SoundCloudCreds(clientId: "old", oauthToken: "tok") })
        XCTAssertTrue(out.relogin)
        let calls = await seen.calls
        XCTAssertEqual(calls, [], "тот же токен с сервера не пробуем второй раз")
        XCTAssertEqual(out.notes, [SoundCloudRepair.SilentNote.noCookie.rawValue, SoundCloudRepair.journalServerNone])
    }

    // MARK: - Честный журнал и правило двух отказов (PACK_3 §2, как ПК `sc_repair.rs`)

    private func silentNotes(after silent: SoundCloudRepair.Silent) async -> [String] {
        let seen = Seen()
        let out = await SoundCloudRepair.repair(old: creds("old", "tok"), error: Self.unauthorized,
                                                call: server("x", "never", seen),
                                                freshId: { "old" }, relogin: { _ in silent })
        XCTAssertTrue(out.relogin)
        return out.notes
    }

    func testDeviceCheckIsLoggedHonestly() async {
        let notes = await silentNotes(after: .deviceCheck)
        XCTAssertEqual(notes, [SoundCloudRepair.SilentNote.deviceCheck.rawValue, SoundCloudRepair.journalServerNone])
        XCTAssertFalse(notes.contains(SoundCloudRepair.SilentNote.noCookie.rawValue))
    }

    func testWindowFailureIsNotCalledMissingCookie() async {
        let notes = await silentNotes(after: .windowFailed)
        XCTAssertEqual(notes, [SoundCloudRepair.SilentNote.windowFailed.rawValue, SoundCloudRepair.journalServerNone])
    }

    func testSameCookieReportedAsSame() async {
        let notes = await silentNotes(after: .fresh("tok"))
        XCTAssertEqual(notes, [SoundCloudRepair.SilentNote.sameCookie.rawValue, SoundCloudRepair.journalServerNone])
        let empty = await silentNotes(after: .fresh(""))
        XCTAssertEqual(empty.first, SoundCloudRepair.SilentNote.noCookie.rawValue)
    }

    func testSilentOutcomeIsHonest() {
        typealias S = SoundCloudRepair.Silent
        XCTAssertEqual(S.outcome(fresh: "new", deviceCheck: true, seenSame: true), .fresh("new"))
        XCTAssertEqual(S.outcome(fresh: nil, deviceCheck: true, seenSame: true), .deviceCheck)
        XCTAssertEqual(S.outcome(fresh: "", deviceCheck: false, seenSame: true), .same)
        XCTAssertEqual(S.outcome(fresh: nil, deviceCheck: false, seenSame: false), .noCookie)
    }

    /// Как ПК `plaque_only_on_second_refusal_in_a_row`: те же точки времени.
    func testPlaqueOnlyOnSecondRefusalInARow() {
        typealias S = SoundCloudRepair.Strikes
        let t0 = Date()
        let first = S().refused(t0)
        XCTAssertFalse(first.plaqueDue, "первый отказ — без плашки")
        // остальные запросы той же страницы — та же пачка, вторым отказом не считаются
        XCTAssertTrue(first.inBurst(t0.addingTimeInterval(1)))
        XCTAssertTrue(first.inBurst(t0.addingTimeInterval(29)))
        // следующий запрос позже — уже второй отказ
        let later = t0.addingTimeInterval(SoundCloudRepair.burst)
        XCTAssertFalse(first.inBurst(later))
        XCTAssertTrue(first.refused(later).plaqueDue)
        // между отказами прошёл запрос — счёт с нуля
        XCTAssertFalse(S().inBurst(later))
        XCTAssertFalse(S().refused(later).plaqueDue)
        XCTAssertEqual(SoundCloudRepair.strikesToPlaque, 2)
        XCTAssertEqual(SoundCloudRepair.burst, 30)
    }

    func testSilentNotesCarryNoValues() {
        let all: [SoundCloudRepair.SilentNote] = [.noCookie, .deviceCheck, .windowFailed, .sameCookie, .newCookieStill401]
        for note in all { XCTAssertTrue(note.rawValue.hasPrefix("SoundCloud: тихий вход — ")) }
        XCTAssertTrue(SoundCloudRepair.journalFirstStrike.hasPrefix("SoundCloud: 401"))
    }
}

private extension Result {
    var failure: Failure? {
        if case .failure(let error) = self { return error }
        return nil
    }

}

