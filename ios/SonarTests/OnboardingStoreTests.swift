import XCTest
@testable import Sonar

/// Подмена того, что стор берёт у приложения: аккаунт, офлайн, сервисы, первый синк.
@MainActor
private final class FakeSources: OnboardingSources {
    var signedIn = false
    var serverEnabled = true
    var serverReachable = true
    var offline = false
    var firstSync: Task<Void, Never>?
    var services: [ServiceID] = []
    private(set) var reads = 0

    func connectedServices() async -> [ServiceID] {
        reads += 1
        return services
    }
}

/// Поток первого запуска на iPhone (`OnboardingStore`): те же сценарии, что в `windows/src/lib/onboarding.svelte.test.ts`.
@MainActor
final class OnboardingStoreTests: XCTestCase {
    private var source: FakeSources!
    private var settings: SettingsStore!

    override func setUp() async throws {
        source = FakeSources()
        settings = SettingsStore(storage: UserDefaults(suiteName: "onb-\(UUID().uuidString)")!)
    }

    private func makeStore(syncWait: Duration = .milliseconds(200)) -> OnboardingStore {
        OnboardingStore(sources: source, settings: settings, syncWait: syncWait)
    }

    func testOnlyExplicitSkipDismissesFirstArtistSelection() {
        var count = 0
        let store = OnboardingStore(sources: source, settings: settings, skipFirstArtists: { count += 1 })
        store.finish()
        XCTAssertEqual(count, 0)
        store.finish(explicitSkip: true)
        XCTAssertEqual(count, 1)
    }

    // MARK: старт

    func testSignedOutAccountStepSurvivesFirstHealthFailureAndRetry() {
        let store = makeStore()
        XCTAssertEqual(store.step, .account)
        source.serverReachable = false
        XCTAssertEqual(store.step, .account)
        source.serverReachable = true
        XCTAssertEqual(store.step, .account)
        source.offline = true
        XCTAssertEqual(store.step, .hidden)
        source.offline = false
        XCTAssertEqual(store.step, .account)
    }

    func testSignedOutWithServerSwitchedOffShowsNothing() {
        let store = makeStore()
        source.serverEnabled = false
        XCTAssertEqual(store.step, .hidden, "сервер выключен — шага «аккаунт» нет, даже если он отвечает")
        source.serverEnabled = true
        XCTAssertEqual(store.step, .account)
    }

    func testSignedInIsLoadingUntilServicesAreRead() async {
        source.signedIn = true
        let store = makeStore()
        XCTAssertNil(store.step, "ещё считаю — ничего не рисуем")
        await store.refresh()
        XCTAssertEqual(store.step, .service)
        XCTAssertFalse(store.canContinue)
    }

    func testExistingUserWithServiceGetsTipsOfferAndDoneStaysOff() async {
        source.signedIn = true
        source.services = [.sc]
        let store = makeStore()
        await store.refresh()
        XCTAssertEqual(store.step, .tipsOffer)
        XCTAssertFalse(store.done)
    }

    func testFinishedDeviceIsLeftAloneAndNothingIsRead() async {
        settings.set(OnboardingCore.doneKey, true)
        source.signedIn = true
        let store = makeStore()
        XCTAssertEqual(store.step, .hidden)
        await store.refresh()
        XCTAssertEqual(store.step, .hidden)
        XCTAssertEqual(source.reads, 0)
    }

    // MARK: шаг 2

    func testContinueNeedsAService() async {
        source.signedIn = true
        let store = makeStore()
        await store.refresh()
        store.finishService()
        XCTAssertEqual(store.step, .service, "без сервисов «Дальше» ничего не делает")
        source.services = [.sc]
        await store.refresh()
        XCTAssertEqual(store.step, .service, "шаг не закрывается сам")
        XCTAssertTrue(store.canContinue)
        store.finishService()
        XCTAssertEqual(store.step, .tipsOffer, "старый аккаунт — сначала предложение")
    }

    func testDisconnectingTheOnlyServiceTakesContinueAway() async {
        source.signedIn = true
        source.services = [.sc]
        let store = makeStore()
        store.markCreatedHere()
        await store.refresh()
        XCTAssertEqual(store.step, .tips)
        source.services = []
        await store.refresh()
        XCTAssertFalse(store.canContinue)
    }

    // MARK: «Позже»

    func testPostponeClosesFlowUntilNextLaunchWithoutDone() async {
        source.signedIn = true
        let store = makeStore()
        await store.refresh()
        store.postpone()
        XCTAssertEqual(store.step, .hidden)
        XCTAssertFalse(store.done)
        XCTAssertFalse(settings.bool(OnboardingCore.doneKey))
        await store.refresh()
        XCTAssertEqual(store.step, .hidden, "повторное чтение не возвращает поток")
        store.reset()   // следующий запуск — состояние с нуля
        await store.refresh()
        XCTAssertEqual(store.step, .service)
    }

    func testPostponeDoesNothingForNewAccount() async {
        source.signedIn = true
        let store = makeStore()
        store.markCreatedHere()
        await store.refresh()
        store.postpone()
        XCTAssertEqual(store.step, .service)
        XCTAssertFalse(store.postponed)
    }

    func testOfflineHidesFlowAndLeavingItBringsItBack() async {
        source.signedIn = true
        let store = makeStore()
        await store.refresh()
        source.offline = true
        XCTAssertEqual(store.step, .hidden)
        source.offline = false
        XCTAssertEqual(store.step, .service)
    }

    func testOfflineAtDecisionTimeDoesNotLoseTheFlow() async {
        source.signedIn = true
        source.offline = true
        let store = makeStore()
        await store.refresh()
        XCTAssertEqual(store.step, .hidden)
        source.offline = false
        XCTAssertEqual(store.step, .service)
    }

    // MARK: новый аккаунт

    func testNewAccountOnFinishedDeviceGetsFullFlow() async {
        settings.set(OnboardingCore.doneKey, true)
        source.signedIn = true
        let store = makeStore()
        store.markCreatedHere()
        XCTAssertFalse(store.closed)
        await store.refresh()
        XCTAssertEqual(store.step, .service)
        source.services = [.sc]
        await store.refresh()
        store.finishService()
        XCTAssertEqual(store.step, .tips, "новый аккаунт — подсказки сразу")
        store.finish()
        XCTAssertEqual(store.step, .hidden)
        XCTAssertTrue(settings.bool(OnboardingCore.doneKey))
    }

    func testCreatedHereMarkIsRemovedOnFailureAndOnReset() {
        let store = makeStore()
        store.markCreatedHere()
        XCTAssertTrue(store.createdHere)
        store.unmarkCreatedHere()
        XCTAssertFalse(store.createdHere)
        store.markCreatedHere()
        store.reset()
        XCTAssertFalse(store.createdHere)
    }

    // MARK: ожидание первого синка

    func testServicesArrivedDuringSyncSkipStepTwo() async {
        source.signedIn = true
        let fake: FakeSources = source
        source.firstSync = Task {
            try? await Task.sleep(for: .milliseconds(30))
            fake.services = [.sc]
        }
        let store = makeStore(syncWait: .seconds(5))
        await store.refresh()
        XCTAssertEqual(store.step, .tipsOffer)
        XCTAssertFalse(store.waitingSync)
        XCTAssertEqual(source.reads, 2, "до синка и после него")
    }

    func testSyncEndedWithoutServicesShowsStepTwo() async {
        source.signedIn = true
        source.firstSync = Task {}
        let store = makeStore(syncWait: .seconds(5))
        await store.refresh()
        XCTAssertEqual(store.step, .service)
    }

    func testHungSyncShowsCardsAfterTheDeadline() async {
        source.signedIn = true
        let hung = Task<Void, Never> { try? await Task.sleep(for: .seconds(30)) }
        defer { hung.cancel() }
        source.firstSync = hung
        let store = makeStore(syncWait: .milliseconds(60))
        let started = Date()
        await store.refresh()
        XCTAssertEqual(store.step, .service)
        XCTAssertGreaterThanOrEqual(Date().timeIntervalSince(started), 0.05)
        XCTAssertFalse(store.waitingSync)
    }

    func testSyncIsNotAwaitedWhenServiceIsAlreadyHere() async {
        source.signedIn = true
        source.services = [.sc]
        let hung = Task<Void, Never> { try? await Task.sleep(for: .seconds(30)) }
        defer { hung.cancel() }
        source.firstSync = hung
        let store = makeStore(syncWait: .seconds(5))
        let started = Date()
        await store.refresh()
        XCTAssertEqual(store.step, .tipsOffer)
        XCTAssertLessThan(Date().timeIntervalSince(started), 2)
        XCTAssertEqual(source.reads, 1)
    }

    func testNewAccountDoesNotAwaitSync() async {
        source.signedIn = true
        let hung = Task<Void, Never> { try? await Task.sleep(for: .seconds(30)) }
        defer { hung.cancel() }
        source.firstSync = hung
        let store = makeStore(syncWait: .seconds(5))
        store.markCreatedHere()
        let started = Date()
        await store.refresh()
        XCTAssertEqual(store.step, .service)
        XCTAssertLessThan(Date().timeIntervalSince(started), 2)
    }

    func testResetWhileWaitingWakesUpAndLeavesStateEmpty() async {
        source.signedIn = true
        let hung = Task<Void, Never> { try? await Task.sleep(for: .seconds(30)) }
        defer { hung.cancel() }
        source.firstSync = hung
        let store = makeStore(syncWait: .seconds(5))
        let started = Date()
        let pending = Task { await store.refresh() }
        for _ in 0..<400 where !store.waitingSync { try? await Task.sleep(for: .milliseconds(5)) }
        XCTAssertTrue(store.waitingSync)
        store.reset()
        await pending.value
        XCTAssertLessThan(Date().timeIntervalSince(started), 2)
        XCTAssertFalse(store.waitingSync)
        XCTAssertNil(store.step, "старый ответ состояние не трогает: снова считаем")
        XCTAssertNil(store.connected)
    }

    // MARK: настройки и подсчёт

    func testOnboardingKeysAreLocal() {
        XCTAssertFalse(SyncPolicy.settingSyncs("onboarding.done"), "у каждого устройства свой первый запуск")
        XCTAssertFalse(SyncPolicy.settingSyncs("onboarding.tips"))
        XCTAssertTrue(SyncPolicy.settingSyncs("general.haptics"), "остальное синкается как раньше")
    }

    func testSeenTipsComeFromSettingsAndGarbageIsEmpty() {
        let store = makeStore()
        XCTAssertEqual(store.seenTips, [])
        settings.set(OnboardingCore.tipsKey, .string(#"["mix","search","mix","nope"]"#))
        XCTAssertEqual(store.seenTips, ["mix", "search"])
        settings.set(OnboardingCore.tipsKey, .string("не json"))
        XCTAssertEqual(store.seenTips, [])
    }

    func testConnectedIDsListStoredLoginsAndSpotifyInRegistryOrder() {
        let account = ServiceAccount(name: "Тест")
        XCTAssertEqual(OnboardingStore.connectedIDs(MusicCore.Status(), spotify: false), [])
        XCTAssertEqual(OnboardingStore.connectedIDs(MusicCore.Status(), spotify: true), [.sp])
        let all = MusicCore.Status(soundCloud: account, yandex: account, youtube: account)
        XCTAssertEqual(OnboardingStore.connectedIDs(all, spotify: true), [.sc, .ym, .yt, .sp])
        XCTAssertEqual(OnboardingStore.connectedIDs(MusicCore.Status(yandex: account), spotify: false), [.ym])
    }

    func testStoreKeepsNamesAndCountIsTheirNumber() async {
        source.signedIn = true
        source.services = [.ym, .sp]
        let store = makeStore()
        XCTAssertNil(store.connectedServices)
        XCTAssertNil(store.connected)
        await store.refresh()
        XCTAssertEqual(store.connectedServices, [.ym, .sp])
        XCTAssertEqual(store.connected, 2)
        store.reset()
        XCTAssertNil(store.connectedServices)
    }

    // MARK: подсказки (шаг 3)

    private func tipsStore(newAccount: Bool = true) async -> OnboardingStore {
        source.signedIn = true
        source.services = [.sc]
        let store = makeStore()
        if newAccount { store.markCreatedHere() }
        await store.refresh()
        return store
    }

    func testAcceptOfferStartsTips() async {
        let store = await tipsStore(newAccount: false)
        XCTAssertEqual(store.step, .tipsOffer)
        XCTAssertTrue(store.offerOn)
        XCTAssertFalse(store.tipsOn)
        store.acceptOffer()
        XCTAssertEqual(store.step, .tips)
        XCTAssertTrue(store.tipsOn)
        XCTAssertFalse(store.done)
    }

    func testDeclineOfferFinishesFlow() async {
        let store = await tipsStore(newAccount: false)
        store.declineOffer()
        XCTAssertEqual(store.step, .hidden)
        XCTAssertTrue(store.done, "«Не надо» — поток пройден")
    }

    func testOfferAnswersDoNothingOutsideTheOffer() async {
        let store = await tipsStore()
        XCTAssertEqual(store.step, .tips)
        store.declineOffer()
        XCTAssertEqual(store.step, .tips, "новый аккаунт без плашки: «Не надо» ничего не закрывает")
        XCTAssertFalse(store.done)
        store.acceptOffer()
        XCTAssertEqual(store.step, .tips)
    }

    func testTipsGoInCoreOrderAndSkipInvisibleOnes() async {
        let store = await tipsStore()
        let onScreen: Set<String> = ["search", "library", "settings"]
        let visible: (String) -> Bool = { onScreen.contains($0) }
        XCTAssertEqual(store.pickTip(visible: visible), "search")
        store.advanceTip("search", visible: visible)
        XCTAssertEqual(store.seenTips, ["search"])
        XCTAssertEqual(store.pickTip(visible: visible), "library", "mix и player не на экране — пропущены")
        store.advanceTip("library", visible: visible)
        XCTAssertEqual(store.step, .tips)
        store.advanceTip("settings", visible: visible)
        XCTAssertEqual(store.seenTips, ["search", "library", "settings"])
        XCTAssertEqual(store.step, .hidden, "показывать нечего — поток пройден")
        XCTAssertTrue(store.done)
    }

    func testAdvanceTipKeepsFlowWhileSomethingVisibleIsLeft() async {
        let store = await tipsStore()
        store.advanceTip("search", visible: { _ in true })
        XCTAssertEqual(store.step, .tips)
        XCTAssertFalse(store.done)
        XCTAssertEqual(store.pickTip(visible: { _ in true }), "mix")
    }

    func testMarkTipSeenHasNoDuplicatesAndPersistsAsJSON() {
        let store = makeStore()
        store.markTipSeen("mix")
        store.markTipSeen("mix")
        store.markTipSeen("sync")
        XCTAssertEqual(store.seenTips, ["mix", "sync"])
        XCTAssertEqual(settings.string(OnboardingCore.tipsKey), #"["mix","sync"]"#)
    }

    func testAdvanceTipOutsideTipsStepDoesNothing() async {
        let store = await tipsStore(newAccount: false)
        XCTAssertEqual(store.step, .tipsOffer)
        store.advanceTip("search", visible: { _ in false })
        XCTAssertEqual(store.seenTips, [])
        XCTAssertEqual(store.step, .tipsOffer)
    }

    func testShowTipsAgainReplaysInMemoryAndKeepsDoneOnDisk() async {
        settings.set(OnboardingCore.doneKey, true)
        source.signedIn = true
        let store = makeStore()
        store.markTipSeen("search")
        XCTAssertTrue(store.canShowTipsAgain)
        store.showTipsAgain()
        XCTAssertEqual(store.step, .tips)
        XCTAssertEqual(store.seenTips, [], "показанные забыты")
        XCTAssertTrue(store.replay)
        XCTAssertTrue(store.done, "done на диске не сбрасываем: закрыли посреди повтора — плашка не вернётся")
        XCTAssertTrue(settings.bool(OnboardingCore.doneKey))

        store.advanceTip("search", visible: { $0 == "search" })
        XCTAssertEqual(store.step, .hidden)
        XCTAssertFalse(store.replay)
        XCTAssertTrue(store.done)
    }

    func testShowTipsAgainSurvivesRestartAsNothing() async {
        settings.set(OnboardingCore.doneKey, true)
        source.signedIn = true
        makeStore().showTipsAgain()
        let next = makeStore()   // новый запуск: память пуста, на диске done
        XCTAssertEqual(next.step, .hidden)
        await next.refresh()
        XCTAssertEqual(next.step, .hidden)
    }

    func testShowTipsAgainIsBlockedOfflineAndSignedOut() {
        settings.set(OnboardingCore.doneKey, true)
        let store = makeStore()
        XCTAssertFalse(store.canShowTipsAgain, "без входа")
        store.showTipsAgain()
        XCTAssertFalse(store.replay)
        XCTAssertEqual(store.step, .account, "подсказки не начались: человеку по-прежнему нужен вход")
        source.signedIn = true
        source.offline = true
        XCTAssertFalse(store.canShowTipsAgain, "офлайн-режим")
        store.showTipsAgain()
        XCTAssertFalse(store.replay)
        XCTAssertEqual(store.step, .hidden)
        source.offline = false
        XCTAssertTrue(store.canShowTipsAgain)
    }

    func testOfflineHidesReplayAndLeavingItBringsItBack() {
        settings.set(OnboardingCore.doneKey, true)
        source.signedIn = true
        let store = makeStore()
        store.showTipsAgain()
        source.offline = true
        XCTAssertEqual(store.step, .hidden)
        source.offline = false
        XCTAssertEqual(store.step, .tips)
    }

    func testResetEndsReplay() {
        settings.set(OnboardingCore.doneKey, true)
        source.signedIn = true
        let store = makeStore()
        store.showTipsAgain()
        store.reset()
        XCTAssertFalse(store.replay)
        XCTAssertEqual(store.step, .hidden)
    }

    func testShowTipsAgainAfterPostponeReplaysToo() async {
        source.signedIn = true
        let store = makeStore()
        await store.refresh()
        store.postpone()
        XCTAssertEqual(store.step, .hidden)
        store.showTipsAgain()
        XCTAssertEqual(store.step, .tips)
    }

    // MARK: хуки AccountStore

    private func makeAccount(api: FakeAPI) -> AccountStore {
        let settings = SettingsStore(storage: UserDefaults(suiteName: "onb-acc-\(UUID().uuidString)")!)
        settings.set(AccountStore.enabledKey, true)
        return AccountStore(settings: settings, secrets: MemorySecrets(), plistURL: "https://try-sonar.ru/api", fetch: api.fetch,
                            pollInterval: .milliseconds(1),
                            device: { DeviceDescriptor(id: $0, name: "iPhone", platform: .ios, os: "iOS 18", appVersion: "0.2.0", build: 7) })
    }

    func testRegisterMarksAccountAsCreatedHereAndFailureTakesMarkOff() async throws {
        OnboardingStore.shared.reset()
        defer { OnboardingStore.shared.reset() }
        let api = FakeAPI()
        // Очередь ответов: первый снимается, последний повторяется (FakeAPI.on).
        api.on("POST /auth/register", 409, #"{"error":{"code":"login_taken","message":"Логин занят"}}"#)
        api.on("POST /auth/register", 200, #"{"session":"tok_1","user":\#(userJSON)}"#)
        let account = makeAccount(api: api)
        do {
            try await account.register("anna", password: "password1")
            XCTFail("сервер отказал")
        } catch {}
        XCTAssertFalse(OnboardingStore.shared.createdHere, "ошибка снимает метку")
        try await account.register("anna", password: "password1")
        XCTAssertTrue(OnboardingStore.shared.createdHere)
        XCTAssertTrue(account.signedIn)
    }

    func testInvalidRegistrationNeverMarksAccount() async {
        OnboardingStore.shared.reset()
        let account = makeAccount(api: FakeAPI())
        _ = try? await account.register("ab", password: "1")
        XCTAssertFalse(OnboardingStore.shared.createdHere)
    }

    func testSignOutClearsFirstSyncAndResetsOnboarding() async {
        let account = makeAccount(api: FakeAPI())
        account.firstSync = Task {}
        OnboardingStore.shared.markCreatedHere()
        await account.logout()
        XCTAssertNil(account.firstSync)
        XCTAssertFalse(OnboardingStore.shared.createdHere)
    }
}
