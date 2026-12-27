import XCTest
@testable import Sonar

/// Починка ключей SoundCloud после 401 (`Core/Providers/SoundCloudRepair.swift`, docs/POLISH_PROMPT.md п. 8) —
/// те же случаи, что `services/sc_repair.rs` на ПК.
final class SoundCloudRepairTests: XCTestCase {
    private actor Seen {
        var calls: [String] = []
        func add(_ value: String) { calls.append(value) }
    }

    func testGuestInitialLookupAndConcurrentRefusals() async throws {
        let ids = SoundCloudPublicIDs()
        let seen = Seen()
        let first = try await ids.resolve(fallback: nil) {
            await seen.add("initial")
            return "old"
        }
        let results = try await withThrowingTaskGroup(of: String.self) { group in
            for _ in 0..<8 {
                group.addTask {
                    try await ids.resolve(fallback: nil, rejected: first) {
                        await seen.add("retry")
                        await Task.yield()
                        return "new"
                    }
                }
            }
            var answers = [String]()
            for try await id in group { answers.append(id) }
            return answers
        }
        XCTAssertEqual(results, Array(repeating: "new", count: 8))
        let refused = try await ids.resolve(fallback: nil, rejected: "new") {
            await seen.add("unexpected")
            return "third"
        }
        XCTAssertEqual(refused, "new")
        let calls = await seen.calls
        XCTAssertEqual(calls, ["initial", "retry"])
    }

    private struct NoToken: Error {}

    private static let unauthorized = ServiceError.http("SoundCloud", 401)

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

    func testAnUnconfirmedProbeNeverSavesCredentialsOrAsksForLogin() async {
        let failures: [any Error] = [URLError(.timedOut), URLError(.notConnectedToInternet), URLError(.secureConnectionFailed),
                                     ServiceError.http("SoundCloud", 503), ServiceError.http("SoundCloud", 404),
                                     ServiceError.http("SoundCloud", 429),
                                     DecodingError.dataCorrupted(.init(codingPath: [], debugDescription: "synthetic")),
                                     CancellationError()]
        for failure in failures {
            for stage in 0..<3 {
                let out = await SoundCloudRepair.repair(old: creds("old", "tok"), error: Self.unauthorized,
                    call: { _ -> Int in throw failure }, freshId: { stage == 0 ? "new" : "old" },
                    relogin: { _ in stage == 1 ? .fresh("fresh") : .same },
                    server: { SoundCloudCreds(clientId: "old", oauthToken: "remote") })
                XCTAssertNil(out.save)
                XCTAssertFalse(out.relogin)
                guard let returned = out.result.failure else { XCTFail("missing error"); continue }
                XCTAssertTrue(FallbackGate.keepsCurrent(returned))
                if failure is URLError || failure is CancellationError {
                    XCTAssertEqual(returned.localizedDescription, failure.localizedDescription)
                    XCTAssertFalse(returned is SoundCloudRepair.VerificationPending)
                } else {
                    XCTAssertTrue(returned is SoundCloudRepair.VerificationPending)
                }
            }
        }
    }

    func testTransportFailureFetchingPublicIDIsNotARefusal() async {
        let out = await SoundCloudRepair.repair(old: creds("old", "tok"), error: Self.unauthorized,
            call: { _ -> Int in XCTFail(); return 0 }, freshId: { throw URLError(.timedOut) },
            relogin: { _ in XCTFail(); return .windowFailed })
        XCTAssertFalse(out.relogin)
        XCTAssertNil(out.save)
        XCTAssertEqual((out.result.failure as? URLError)?.code, .timedOut)
    }

    func testFailedSonarCheckIsNotAMissingLoginOrSoundCloudRefusal() async {
        let failures: [any Error] = [URLError(.timedOut), ServiceError.http("Sonar", 401), ServiceError.http("Sonar", 503)]
        for cause in failures {
            let out = await SoundCloudRepair.repair(old: creds("old", "tok"), error: Self.unauthorized,
                call: { _ -> Int in throw Self.unauthorized }, freshId: { "old" }, relogin: { _ in .same },
                server: { throw cause })
            XCTAssertFalse(out.relogin)
            XCTAssertNil(out.save)
            XCTAssertFalse(out.notes.contains(SoundCloudRepair.journalServerNone))
            XCTAssertFalse(MusicCore.isAuthError(out.result.failure ?? NoToken()))
        }
    }

    func testOnlyExplicitSoundCloudDenialStartsAuthRepair() {
        for code in [401, 403] {
            XCTAssertTrue(MusicCore.isAuthError(ServiceError.http("SoundCloud", code)))
            XCTAssertFalse(MusicCore.isAuthError(ServiceError.http("Sonar", code)))
            XCTAssertFalse(MusicCore.isAuthError(ServiceError(message: "offline (HTTP \(code))")))
        }
        XCTAssertFalse(MusicCore.isAuthError(ServiceError.http("SoundCloud", 503)))
        XCTAssertFalse(MusicCore.isAuthError(URLError(.networkConnectionLost)))
    }

    func testConcurrentRefusalsJoinOneFlightAndOldFinisherCannotClearNewFlight() async {
        let seen = Seen()
        var flight = SoundCloudRepair.Flight<Int>()
        let group = (0..<12).map { _ in flight.join { await seen.add("profile"); return 42 } }
        XCTAssertEqual(Set(group.map(\.id)).count, 1)
        for e in group {
            let value = await e.task.value
            XCTAssertEqual(value, 42)
        }
        let calls = await seen.calls
        XCTAssertEqual(calls, ["profile"])
        flight.finish(group[0].id)
        let next = flight.join { 13 }
        flight.finish(group[1].id)
        XCTAssertEqual(flight.join { 0 }.id, next.id)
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
        XCTAssertEqual(out.relogin, silent != .windowFailed)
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

    func testDeferredNotificationRequiresCompletedAccountRepair() {
        let window = SoundCloudRepair.SilentNote.windowFailed.rawValue
        XCTAssertTrue(SoundCloudRepair.confirmedWindowFailure([window, SoundCloudRepair.journalServerNone]))
        XCTAssertTrue(SoundCloudRepair.confirmedWindowFailure([window, SoundCloudRepair.journalServerStill401]))
        XCTAssertFalse(SoundCloudRepair.confirmedWindowFailure([window, "SoundCloud: проверка входа на сервере Sonar недоступна"]))
        XCTAssertFalse(SoundCloudRepair.confirmedWindowFailure([SoundCloudRepair.journalServerNone]))
    }

    func testPersonalPlaybackFallbackDoesNotRetryTransportOrRateLimit() {
        for status in [401, 403, 404] {
            XCTAssertTrue(SoundCloudRepair.mayTryPersonalPlayback(after: ServiceError.http("SoundCloud", status)))
        }
        for status in [429, 451, 500, 503] {
            XCTAssertFalse(SoundCloudRepair.mayTryPersonalPlayback(after: ServiceError.http("SoundCloud", status)))
        }
        XCTAssertFalse(SoundCloudRepair.mayTryPersonalPlayback(after: URLError(.timedOut)))
        XCTAssertFalse(SoundCloudRepair.mayTryPersonalPlayback(after: SoundCloudRepair.VerificationPending()))
        XCTAssertFalse(SoundCloudRepair.mayTryPersonalPlayback(after: SoundCloudRepair.PublicAdmissionDenied()))
        XCTAssertFalse(FallbackGate.mayRetryOwn(SoundCloudRepair.PublicAdmissionDenied()))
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

