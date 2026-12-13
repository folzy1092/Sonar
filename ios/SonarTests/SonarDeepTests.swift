import XCTest
@testable import Sonar

/// Sonar Deep на iPhone: цены как на ПК (`lib/subscription.ts`), ссылка на оплату, статус Dev по нику и строки экрана.
@MainActor
final class SonarDeepTests: XCTestCase {
    private func plan(_ id: String) -> SonarDeep.Plan { SonarDeep.plans.first { $0.id == id }! }
    private func period(_ id: String) -> SonarDeep.Period { SonarDeep.periods.first { $0.id == id }! }

    func testTiersAndPeriods() {
        XCTAssertEqual(SonarDeep.plans.map(\.id), ["ping", "echo", "pod", "fleet"])
        XCTAssertEqual(SonarDeep.plans.map(\.seats), [1, 2, 3, 4])
        XCTAssertEqual(SonarDeep.periods.map(\.months), [1, 3, 6, 12])
    }

    func testPricesMatchPc() {
        XCTAssertEqual(SonarDeep.price(plan("fleet"), period("1m")), 570)
        XCTAssertEqual(SonarDeep.price(plan("echo"), period("3m")), 765)
        XCTAssertEqual(SonarDeep.price(plan("pod"), period("6m")), 2165)
        XCTAssertEqual(SonarDeep.price(plan("ping"), period("12m")), 1350)
        XCTAssertEqual(SonarDeep.price(plan("fleet"), period("12m")), 5130)
    }

    func testPricesRoundDownToFive() {
        for p in SonarDeep.plans {
            for d in SonarDeep.periods {
                XCTAssertEqual(SonarDeep.price(p, d) % 5, 0, "\(p.id) \(d.id)")
                XCTAssertLessThanOrEqual(SonarDeep.price(p, d), p.monthly * d.months)
            }
        }
    }

    func testSavedPercent() {
        XCTAssertEqual(SonarDeep.savedPercent(plan("fleet"), period("1m")), 0)
        XCTAssertEqual(SonarDeep.savedPercent(plan("echo"), period("3m")), 11)
        XCTAssertEqual(SonarDeep.savedPercent(plan("ping"), period("12m")), 25)
    }

    func testPayURL() {
        XCTAssertEqual(SonarDeep.payURL(plan: "echo", period: "3m", username: "folzy")?.absoluteString,
                       "https://try-sonar.ru/pay?plan=echo&period=3m&u=folzy")
        XCTAssertEqual(SonarDeep.payURL(plan: "echo", period: "3m", username: " @folzy ")?.absoluteString,
                       "https://try-sonar.ru/pay?plan=echo&period=3m&u=folzy")
        XCTAssertEqual(SonarDeep.payURL(plan: "ping", period: "1m", username: "")?.absoluteString,
                       "https://try-sonar.ru/pay?plan=ping&period=1m")
        XCTAssertEqual(SonarDeep.payURL(plan: "ping", period: "1m", username: nil)?.absoluteString,
                       "https://try-sonar.ru/pay?plan=ping&period=1m")
    }

    func testRub() {
        XCTAssertEqual(SonarDeep.rub(100), "100\u{00A0}₽")
        XCTAssertEqual(SonarDeep.rub(3420), "3\u{202F}420\u{00A0}₽")
        XCTAssertEqual(SonarDeep.rub(1_234_567), "1\u{202F}234\u{202F}567\u{00A0}₽")
    }

    func testOwnerNickIsDev() {
        for nick in ["folzy", "@Folzy", " folzy ", "  @FOLZY  "] {
            let sub = SonarDeep.subscriptionOf(username: nick)
            XCTAssertEqual(sub, SonarDeep.devSubscription, nick)
            XCTAssertEqual(sub.tier, .dev, nick)
            XCTAssertTrue(sub.deep, nick)
            XCTAssertTrue(sub.unlimited, nick)
            XCTAssertNil(sub.until, nick)
        }
    }

    func testOtherOrEmptyNickIsFree() {
        for nick in ["other", "folzy2", "fol zy", "", "   ", "@", nil] as [String?] {
            let sub = SonarDeep.subscriptionOf(username: nick)
            XCTAssertEqual(sub, SonarDeep.freeSubscription, String(describing: nick))
            XCTAssertFalse(sub.deep)
            XCTAssertFalse(sub.unlimited)
        }
    }

    func testNormalizeUsername() {
        XCTAssertEqual(SonarDeep.normalizeUsername("  @@FolZy "), "folzy")
        XCTAssertEqual(SonarDeep.normalizeUsername(nil), "")
    }

    func testDevStringsTranslated() {
        let keys = ["Разработчик Sonar: открыто всё Sonar Deep", "без срока",
                    "Ты разработчик Sonar: всё Sonar Deep открыто, лимитов нет. Тарифы ниже — для остальных."]
        for lang in [Lang.en, .uk] {
            let dict = I18n.dictionaries[lang] ?? [:]
            for key in keys { XCTAssertNotNil(dict[key], "\(lang): \(key)") }
        }
    }

    func testScreenStringsTranslated() {
        let keys = SonarDeep.perks + [
            "Подписка", "Тариф", "Срок", "Итого", "1 год", "Подписка на {period}", "Перейти к оплате",
            "{n} месяц|{n} месяца|{n} месяцев", "Deep только для тебя",
            "Deep для тебя и ещё одного друга, у которого есть аккаунт Sonar",
            "Deep для тебя и ещё двух друзей, у которых есть аккаунт Sonar",
            "Deep для тебя и ещё трёх друзей, у которых есть аккаунт Sonar",
            "Музыка, лайки, плейлисты, синхронизация и скачивание треков: бесплатно.",
            "Оплата откроется на сайте Sonar. Подписка придёт на аккаунт, с которого ты её оформил.",
        ]
        for lang in Lang.allCases where lang != .ru {
            let dict = I18n.dictionaries[lang] ?? [:]
            for key in keys { XCTAssertNotNil(dict[key], "\(lang): \(key)") }
        }
    }

    /// Строка под тарифами: Ping — только ты, Echo / Pod / Fleet — ты и ещё 1 / 2 / 3 друга.
    func testSeatsNote() {
        XCTAssertEqual(SonarDeep.plans.map { SonarDeep.seatsNote(seats: $0.seats, lang: .ru) }, [
            "Deep только для тебя",
            "Deep для тебя и ещё одного друга, у которого есть аккаунт Sonar",
            "Deep для тебя и ещё двух друзей, у которых есть аккаунт Sonar",
            "Deep для тебя и ещё трёх друзей, у которых есть аккаунт Sonar",
        ])
        XCTAssertEqual(SonarDeep.seatsNote(seats: 1, lang: .en), "Deep just for you")
        XCTAssertEqual(SonarDeep.seatsNote(seats: 6, lang: .ru), "Deep для тебя и ещё 5 друзей, у которых есть аккаунт Sonar")
        XCTAssertEqual(SonarDeep.seatsNote(seats: 6, lang: .en), "Deep for you and 5 more friends who have a Sonar account")
        for lang in Lang.allCases {
            let notes = SonarDeep.plans.map { SonarDeep.seatsNote(seats: $0.seats, lang: lang) }
            XCTAssertEqual(Set(notes).count, 4, "\(lang)")
            XCTAssertFalse(notes.contains { $0.contains("{n}") }, "\(lang)")
        }
    }

    /// Подписка с сервера (`GET /me` → `subscription`): Deep своя и место в чужой, замки — только при `limits`.
    func testServerSubscriptionAndLocks() {
        let off = SonarDeep.subscriptionOf(username: "ann", server: nil)
        XCTAssertFalse(SonarDeep.locked(off))
        XCTAssertEqual(SonarDeep.gatedSpace(16, off), 16)
        let on = SonarDeep.subscriptionOf(username: "ann", server: .init(deep: false, plan: nil, until: nil, via: nil, limits: true))
        XCTAssertTrue(SonarDeep.locked(on))
        XCTAssertEqual(SonarDeep.gatedSpace(8, on), 0)
        XCTAssertEqual(SonarDeep.gatedSpace(2, on), 2)
        XCTAssertEqual(SonarDeep.gatedReverb(0.4, on), 0)
        let seat = SonarDeep.subscriptionOf(username: "ann",
                                            server: .init(deep: true, plan: "echo", until: 1_800_000_000_000, via: "seat", limits: true),
                                            now: Date(timeIntervalSince1970: 1_700_000_000))
        XCTAssertEqual(seat.tier, .deep)
        XCTAssertTrue(seat.seat)
        XCTAssertEqual(seat.plan, "echo")
        XCTAssertEqual(seat.until, Date(timeIntervalSince1970: 1_800_000_000))
        XCTAssertFalse(SonarDeep.locked(seat))
        // статус «Dev» своего аккаунта — флаг с сервера, ник при ответе сервера ничего не даёт
        XCTAssertEqual(SonarDeep.subscriptionOf(username: "@folzy", server: .init(deep: false, plan: nil, until: nil, via: nil, limits: true)).tier, .free)
        XCTAssertEqual(SonarDeep.subscriptionOf(username: "ann", server: .init(deep: false, plan: nil, until: nil, via: nil, limits: true, dev: true)).tier, .dev)
    }

    /// Срок с сервера прошёл, а `/me` ещё старый — Deep уже не действует (как ПК `subscriptionOf(…, now)`).
    func testExpiredUntilIsFree() {
        let server = SonarDeep.ServerSubscription(deep: true, plan: "echo", until: 1_800_000_000_000, via: "own", limits: true)
        let before = SonarDeep.subscriptionOf(username: "ann", server: server, now: Date(timeIntervalSince1970: 1_799_999_999))
        XCTAssertTrue(before.deep)
        let after = SonarDeep.subscriptionOf(username: "ann", server: server, now: Date(timeIntervalSince1970: 1_800_000_000))
        XCTAssertEqual(after.tier, .free)
        XCTAssertTrue(SonarDeep.locked(after))
        var open = server
        open.until = nil
        XCTAssertTrue(SonarDeep.subscriptionOf(username: "ann", server: open, now: Date(timeIntervalSince1970: 1_900_000_000)).deep)
    }

    // MARK: Значок подписки у имени (зеркало ПК `profile-badges.test.ts`)

    private func own(_ plan: String?, via: String = "own", until: Int64? = nil) -> SonarDeep.ServerSubscription {
        .init(deep: true, plan: plan, until: until, via: via, limits: false)
    }

    /// Своя подписка считается без ника (`SonarDeep.minePaid`), как ПК `myPaidSubscription`.
    private func paid(_ server: SonarDeep.ServerSubscription?) -> SonarDeep.Subscription {
        SonarDeep.subscriptionOf(username: nil, server: server)
    }

    func testBadgeDevWithoutRealSubscriptionHasNone() {
        XCTAssertNil(SonarDeep.deepBadgeText(paid(nil)))
        // сам по себе статус «Dev» (по нику) — не подписка
        XCTAssertNil(SonarDeep.deepBadgeText(SonarDeep.subscriptionOf(username: "folzy")))
        XCTAssertNil(SonarDeep.deepBadgeText(SonarDeep.subscriptionOf(username: "@Folzy")))
    }

    func testBadgeDevWithRealSubscriptionShowsPlan() {
        XCTAssertEqual(SonarDeep.deepBadgeText(paid(own("echo"))), "Echo")
    }

    func testBadgeOwnSubscriptionShowsPlanName() {
        XCTAssertEqual(SonarDeep.deepBadgeText(paid(own("fleet"))), "Fleet")
        XCTAssertEqual(SonarDeep.deepBadgeText(paid(own("ping"))), "Ping")
        XCTAssertEqual(SonarDeep.deepBadgeText(paid(own("pod"))), "Pod")
    }

    func testBadgeSeatAndUnknownPlanShowDeep() {
        XCTAssertEqual(SonarDeep.deepBadgeText(paid(own("fleet", via: "seat"))), "Deep")
        XCTAssertEqual(SonarDeep.deepBadgeText(paid(own(nil))), "Deep")
        XCTAssertEqual(SonarDeep.deepBadgeText(paid(own("mystery"))), "Deep")
    }

    func testBadgeFreeOrExpiredHasNone() {
        XCTAssertNil(SonarDeep.deepBadgeText(SonarDeep.subscriptionOf(username: "ann")))
        XCTAssertNil(SonarDeep.deepBadgeText(paid(own("fleet", until: 1))))
    }

    func testBadgeFriendShowsDeepOnlyWhenServerSaysSo() {
        XCTAssertEqual(SonarDeep.deepBadgeText(nil, serverDeep: true), "Deep")
        XCTAssertNil(SonarDeep.deepBadgeText(nil, serverDeep: false))
        XCTAssertNil(SonarDeep.deepBadgeText(nil))
    }

    /// Публичный профиль друга: `deep` разбирается, без поля — `nil` (значка нет).
    func testFriendProfileDecodesDeep() throws {
        let on = #"{"username":"bob","display_name":"Bob","deep":true}"#
        let off = #"{"username":"bob","display_name":"Bob"}"#
        let withDeep = try JSONDecoder().decode(FriendProfile.self, from: Data(on.utf8))
        XCTAssertEqual(SonarDeep.deepBadgeText(nil, serverDeep: withDeep.deep == true), "Deep")
        let without = try JSONDecoder().decode(FriendProfile.self, from: Data(off.utf8))
        XCTAssertNil(without.deep)
        XCTAssertNil(SonarDeep.deepBadgeText(nil, serverDeep: without.deep == true))
    }

    /// `subscription` в ответе `/me` разбирается, кривое поле не ломает вход.
    func testAccountUserDecodesSubscription() throws {
        let json = #"{"id":"u1","login":"ann","username":"ann","display_name":"Ann","has_password":true,"subscription":{"deep":true,"plan":"pod","until":5,"via":"own","limits":false}}"#
        let user = try JSONDecoder().decode(AccountUser.self, from: Data(json.utf8))
        XCTAssertEqual(user.subscription?.plan, "pod")
        let broken = #"{"id":"u1","login":"ann","subscription":"oops"}"#
        XCTAssertNil(try JSONDecoder().decode(AccountUser.self, from: Data(broken.utf8)).subscription)
    }

    /// Что входит в Deep — то же, что на сайте (`site/data/plans.json`, а он сверен с ПК тестом сайта).
    func testPerksMirrorSite() throws {
        let url = URL(fileURLWithPath: #filePath).deletingLastPathComponent().appendingPathComponent("../../site/data/plans.json")
        guard let data = try? Data(contentsOf: url) else { throw XCTSkip("нет site/data/plans.json рядом с тестами") }
        let plans = try JSONSerialization.jsonObject(with: data) as? [String: Any]
        XCTAssertEqual(plans?["perks"] as? [String], SonarDeep.perks)
    }
}
