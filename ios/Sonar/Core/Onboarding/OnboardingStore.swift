import Foundation
import Observation

// Поток первого запуска на iPhone (docs/ONBOARDING.md §2–§3, этап Э4): состояние поверх ядра. Кому и что показывать,
// решает только `OnboardingCore.startStep`; здесь — на каком шаге мы, создан ли аккаунт в этом потоке, ждём ли синк.
// Зеркало — ПК `windows/src/lib/onboarding.svelte.ts`, **менять в обоих местах**. Экраны шагов 1–2 — `OnboardingView`,
// подсказки (шаг 3, Э5) — `OnboardingTips.swift`: берут отсюда `step` (`tips` / `tipsOffer`), `pickTip` и `advanceTip` (порядок и
// пропуск невидимых — `OnboardingCore.nextTip`), `acceptOffer` / `declineOffer`, `finish` («Пропустить») и `showTipsAgain`.

/// То, что стор знает не сам: аккаунт, офлайн-режим, сервисы. Протокол — чтобы тестировать логику без сети и Keychain.
@MainActor
protocol OnboardingSources: AnyObject {
    var signedIn: Bool { get }
    /// Сервер Sonar включён в настройках (`server.enabled`): выключен — входа нет, шаг «аккаунт» не показываем.
    var serverEnabled: Bool { get }
    /// Сервер ответил на `/health` при последней проверке.
    var serverReachable: Bool { get }
    var offline: Bool { get }
    /// Первый обмен с сервером после входа в этом запуске; nil — входа не было или синка нет.
    var firstSync: Task<Void, Never>? { get }
    /// Какие сервисы подключены на этом телефоне (SoundCloud, Яндекс, YouTube Music, Spotify), по порядку реестра.
    func connectedServices() async -> [ServiceID]
}

@MainActor
@Observable
final class OnboardingStore {
    static let shared = OnboardingStore(sources: LiveOnboardingSources(), settings: .shared)

    /// Сколько ждём первый синк после входа: входы с других устройств приезжают после него. Дольше — показываем карточки.
    nonisolated static let syncWaitSeconds = 8

    /// Аккаунт создан в этом потоке (`register`): весь поток, а не «показать, что где?».
    private(set) var createdHere = false
    /// «Позже» на шаге 2: поток закрыт до следующего запуска, `done` не ставили.
    private(set) var postponed = false
    /// Идёт ожидание первого синка (≤ `syncWaitSeconds`): экран держит загрузку, а не карточки.
    private(set) var waitingSync = false
    /// Идёт повтор подсказок из «О приложении»: `done` на диске не трогаем, а потоку считаем его снятым — только в памяти.
    private(set) var replay = false
    /// Какие сервисы подключены; nil — ещё не читали. Единственное место подсчёта: экран шага 2 читает отсюда.
    private(set) var connectedServices: [ServiceID]?
    /// Сколько сервисов подключено; nil — ещё не читали.
    var connected: Int? { connectedServices?.count }

    /// Шаг, выбранный при первом чтении сервисов: дальше его меняет только человек, а не число подключённых.
    private var held: OnboardingCore.Step?
    /// Первое чтение сервисов закончилось, шаг выбран.
    private var decided = false
    /// Номер «жизни» потока: выход обнуляет состояние, а ждущий ответа `refresh` его не трогает.
    @ObservationIgnored private var generation = 0
    @ObservationIgnored private var timer: Task<Void, Never>?
    @ObservationIgnored private let sources: OnboardingSources
    @ObservationIgnored private let settings: SettingsStore
    @ObservationIgnored private let syncWait: Duration

    @ObservationIgnored private let skipFirstArtists: @MainActor () -> Void

    init(sources: OnboardingSources, settings: SettingsStore, syncWait: Duration = .seconds(OnboardingStore.syncWaitSeconds),
         skipFirstArtists: @escaping @MainActor () -> Void = { FirstArtistsStore.shared.skipForAccount() }) {
        self.skipFirstArtists = skipFirstArtists
        self.sources = sources
        self.settings = settings
        self.syncWait = syncWait
    }

    // MARK: что показывать

    /// Шаг на экране. nil — вошли, но ещё считаю (ждём сервисы или синк): ничего не рисовать. `.hidden` — поток ничего не показывает.
    var step: OnboardingCore.Step? {
        let core = OnboardingCore.startStep(input(connected: connected ?? 0))
        guard sources.signedIn, core != .hidden else { return core }
        if postponed { return .hidden }
        guard decided else { return nil }
        return held ?? .hidden
    }

    /// Поток пройден или пропущен на этом устройстве (`onboarding.done`).
    var done: Bool { settings.bool(OnboardingCore.doneKey) }

    /// Поток этому входу не нужен: пройден на устройстве, а аккаунт не новый (новый получает весь поток).
    var closed: Bool { done && !createdHere }

    /// Какие подсказки уже видел. Мусор в настройке — пустой список.
    var seenTips: [String] { OnboardingCore.parseSeenTips(settings.string(OnboardingCore.tipsKey)) }

    /// «Дальше» на шаге 2 доступно, когда подключён хотя бы один сервис.
    var canContinue: Bool { OnboardingCore.canContinueFromService(connected ?? 0) }

    /// Какие сервисы подключены по статусу `MusicCore` и входу в Spotify (по порядку реестра). Чистая функция — для теста.
    nonisolated static func connectedIDs(_ status: MusicCore.Status, spotify: Bool) -> [ServiceID] {
        var ids: [ServiceID] = []
        if status.soundCloud != nil { ids.append(.sc) }
        if status.yandex != nil { ids.append(.ym) }
        if status.youtube != nil { ids.append(.yt) }
        if spotify { ids.append(.sp) }
        return ids
    }

    private func input(connected: Int, offline: Bool? = nil) -> OnboardingCore.StartInput {
        // сервер выключен — для потока он всё равно что не отвечает (как `AccountStore.needsGate`)
        OnboardingCore.StartInput(signedIn: sources.signedIn, serverReachable: sources.serverEnabled && sources.serverReachable,
                                  isNewAccount: createdHere, connectedServices: connected, done: done && !replay,
                                  offline: offline ?? sources.offline)
    }

    // MARK: регистрация

    /// Регистрация начинается: метка «создан здесь» — до запроса, иначе шаг выберется раньше, чем придёт ответ.
    func markCreatedHere() {
        createdHere = true
    }

    /// Регистрация не удалась — метка снимается.
    func unmarkCreatedHere() {
        createdHere = false
    }

    // MARK: чтение сервисов

    /// Прочитать сервисы. Первое чтение выбирает шаг (`startStep`). Вошли в уже существующий аккаунт и сервисов нет — входы с
    /// других устройств приедут после первого синка: ждём его (≤ `syncWaitSeconds`) и читаем ещё раз, чтобы не показать
    /// «Подключи сервис» человеку, у которого всё уже подключено. Сбой синка или таймаут — читаем как есть (карточки).
    func refresh() async {
        guard sources.signedIn, !closed else { return }
        let epoch = generation
        connectedServices = await sources.connectedServices()
        guard epoch == generation else { return }
        if !decided, !createdHere, connected == 0, !sources.offline, let sync = sources.firstSync {
            waitingSync = true
            await settled(sync, within: syncWait)
            guard epoch == generation else { return }
            waitingSync = false
            connectedServices = await sources.connectedServices()
            guard epoch == generation else { return }
        }
        decide()
    }

    private func decide() {
        guard !decided else { return }
        decided = true
        // офлайн-режим на выбор шага не влияет: он только прячет поток (`step`), а выйдет человек из него — поток вернётся
        let chosen = OnboardingCore.startStep(input(connected: connected ?? 0, offline: false))
        switch chosen {
        case .service, .tips, .tipsOffer: held = chosen
        case .account, .hidden: break
        }
    }

    /// Дождаться, пока синк закончится или выйдет срок. Выход (`reset`) отменяет таймер и будит ожидание сразу.
    private func settled(_ sync: Task<Void, Never>, within limit: Duration) async {
        let gate = Gate()
        _ = Task { [gate] in
            await sync.value
            gate.open()
        }
        timer?.cancel()
        timer = Task { [gate] in
            try? await Task.sleep(for: limit)
            gate.open()
        }
        await gate.wait()
        timer?.cancel()
        timer = nil
    }

    // MARK: действия человека

    /// «Дальше» на шаге 2: новый аккаунт — подсказки сразу, старый — сначала предложение.
    func finishService() {
        guard held == .service, canContinue else { return }
        FirstArtistsStore.shared.next()
        held = createdHere ? .tips : .tipsOffer
    }

    /// «Позже» на шаге 2 (не новый аккаунт): закрыть поток до следующего запуска, `done` не ставим.
    func postpone() {
        guard held == .service, !createdHere else { return }
        postponed = true
    }

    /// Поток пройден или пропущен: больше не показывать.
    func finish(explicitSkip: Bool = false) {
        if explicitSkip, !replay { skipFirstArtists() }
        settings.set(OnboardingCore.doneKey, OnboardingCore.skipAll())
        replay = false
        held = nil
    }

    // MARK: подсказки (шаг 3)

    /// Подсказки идут прямо сейчас.
    var tipsOn: Bool { step == .tips }

    /// Старому аккаунту показано «Показать, что где?» (ждёт ответа).
    var offerOn: Bool { step == .tipsOffer }

    /// «Показать» на предложении: подсказки начинаются.
    func acceptOffer() {
        if held == .tipsOffer { held = .tips }
    }

    /// «Не надо» на предложении: поток считается пройденным.
    func declineOffer() {
        if held == .tipsOffer { finish() }
    }

    /// Подсказка показана: запомнить (список без дублей, на диск — JSON-строкой).
    func markTipSeen(_ id: String) {
        let list = OnboardingCore.markSeen(seenTips, id)
        let json = (try? JSONEncoder().encode(list)).flatMap { String(data: $0, encoding: .utf8) } ?? "[]"
        settings.set(OnboardingCore.tipsKey, .string(json))
    }

    /// Следующая не показанная подсказка, чей элемент сейчас на экране; nil — показывать нечего.
    func pickTip(visible: (String) -> Bool) -> String? {
        OnboardingCore.nextTip(seen: seenTips, visible: visible)
    }

    /// «Дальше»: подсказка показана. Дальше показывать нечего (остальные скрыты или кончились) — поток пройден.
    func advanceTip(_ id: String, visible: (String) -> Bool) {
        guard held == .tips else { return }
        markTipSeen(id)
        if pickTip(visible: visible) == nil { finish() }
    }

    /// Можно ли запустить подсказки: вошёл и не офлайн-режим (правило ядра `startStep`).
    var canShowTipsAgain: Bool { sources.signedIn && !sources.offline }

    /// «Показать подсказки снова» в «О приложении»: забыть показанные, начать сразу. Повтор держится в памяти
    /// (`replay`, `held`), `done` на диске остаётся: закрыли приложение посреди повтора — следующий запуск не вернёт плашку.
    func showTipsAgain() {
        guard canShowTipsAgain else { return }
        settings.set(OnboardingCore.tipsKey, .string("[]"))
        replay = true
        postponed = false
        decided = true
        held = .tips
    }

    /// Выход из аккаунта, отозванная сессия или бан: следующий вход решает заново.
    func reset() {
        generation += 1
        timer?.cancel()
        timer = nil
        held = nil
        replay = false
        createdHere = false
        postponed = false
        decided = false
        waitingSync = false
        connectedServices = nil
    }
}

/// Одноразовые ворота: `wait` ждёт, пока кто-нибудь (синк или таймер — кто раньше) вызовет `open`.
@MainActor
private final class Gate {
    private var opened = false
    private var continuation: CheckedContinuation<Void, Never>?

    func wait() async {
        guard !opened else { return }
        await withCheckedContinuation { continuation = $0 }
    }

    func open() {
        opened = true
        continuation?.resume()
        continuation = nil
    }
}
