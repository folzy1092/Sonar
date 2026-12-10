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

    // MARK: старт

    func testSignedOutShowsAccountStepOnlyWhenServerAnswers() {
        let store = makeStore()
        XCTAssertEqual(store.step, .account)
        source.serverReachable = false
        XCTAssertEqual(store.step, .hidden)
        source.serverReachable = true
        source.offline = true
        XCTAssertEqual(store.step, .hidden)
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
        api.on("POST /auth/register", 409, #"{"error":{"code":"login_taken","message":"Логин занят"}}"#)
        let account = makeAccount(api: api)
        do {
            try await account.register("anna", password: "password1")
            XCTFail("сервер отказал")
        } catch {}
        XCTAssertFalse(OnboardingStore.shared.createdHere, "ошибка снимает метку")
        api.on("POST /auth/register", 200, #"{"session":"tok_1","user":\#(userJSON)}"#)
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
