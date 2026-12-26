import SwiftUI
import UIKit
import UniformTypeIdentifiers

/// System Files export: no service URL, account or network is needed.
private struct PlaybackJournalDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.plainText] }
    let bytes: Data
    init(_ text: String) { bytes = Data(text.utf8) }
    init(configuration: ReadConfiguration) throws {
        guard let data = configuration.file.regularFileContents else { throw CocoaError(.fileReadCorruptFile) }
        bytes = data
    }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper { FileWrapper(regularFileWithContents: bytes) }
}


/// Низ «Общего» — «О приложении» (как Windows `AboutBlock.svelte`): знак Sonar, название и версия,
/// ссылки (Сайт, Телеграм, Соглашение, Конфиденциальность), «Сбросить настройки» с подтверждением.
/// Двойной тап по знаку — проверка обновлений: знак раскручивается; нового нет — на его месте галочка и
/// «Новых обновлений не найдено»; есть — открывается «Обновление».
/// «Отправить журнал» — конец журнала на сервер, в ответ код `SN-XXXXX`: показываем крупно и кладём в буфер
/// (менять в обоих местах: ПК — `About.svelte`, `crashlog.rs` `send_now`).
struct AboutSection: View {
    enum Mark { case idle, spin, done }

    /// idle → sending → sent(код) | failed
    enum LogSend: Equatable { case idle, sending, sent(String), failed }

    static let site = LocalProfile.siteURL
    static let links: [(title: String, icon: IconName, url: String)] = [
        ("Сайт", .globe, site),
        ("Телеграм", .telegram, "https://t.me/SonarUpdates"),
        ("Соглашение", .document, "\(site)/terms"),
        ("Конфиденциальность", .shield, "\(site)/privacy"),
    ]

    @Environment(UpdateChecker.self) private var checker
    @Environment(SettingsStore.self) private var settings
    @Environment(Router.self) private var router
    @Environment(ChromeState.self) private var chrome
    @Environment(OfflineMode.self) private var offline
    @Environment(\.openURL) private var openURL
    @State private var mark: Mark = .idle
    @State private var turns = 0.0
    @State private var confirmReset = false
    @State private var showUpdate = false
    @State private var logSend: LogSend = .idle
    @State private var exportingJournal = false
    @State private var journalDocument: PlaybackJournalDocument?


    var body: some View {
        VStack(spacing: 18) {
            Rectangle().fill(Theme.line).frame(height: 1)
                .padding(.bottom, 8)

            ZStack {
                LogoMark(size: 64)
                    .foregroundStyle(Theme.text)
                    .rotationEffect(.degrees(turns * 360))
                    .scaleEffect(mark == .done ? 0.4 : 1)
                    .opacity(mark == .done ? 0 : 1)
                SonarIcon(.check, size: 40)
                    .foregroundStyle(Theme.success)
                    .scaleEffect(mark == .done ? 1 : 0.4)
                    .opacity(mark == .done ? 1 : 0)
            }
            .frame(width: 84, height: 84)
            .background(Theme.raised.opacity(0.6), in: RoundedRectangle(cornerRadius: 26, style: .continuous))
            .contentShape(Rectangle())
            .onTapGesture(count: 2) { check() }
            .accessibilityElement()
            .accessibilityAddTraits(.isButton)
            .accessibilityLabel(t("Проверить обновления"))
            .accessibilityHint(t("Дважды нажми, чтобы проверить обновления"))
            .accessibilityAction { check() }

            VStack(spacing: 4) {
                Text(verbatim: "Sonar")
                    .font(.system(size: 22, weight: .heavy))
                    .foregroundStyle(Theme.text)
                Text(t("Версия {version}", ["version": UpdateChecker.installedLabel]))
                    .font(.system(size: 14, weight: .medium).monospacedDigit())
                    .foregroundStyle(Theme.textSecondary)
                    .textSelection(.enabled)
                Text(t("Дважды нажми на знак, чтобы проверить обновления"))
                    .sonarFont(.meta)
                    .foregroundStyle(Theme.textTertiary)
                    .padding(.top, 2)
            }

            LazyVGrid(columns: [GridItem(.flexible(), spacing: 10), GridItem(.flexible(), spacing: 10)], spacing: 10) {
                ForEach(Self.links, id: \.title) { link in
                    Button {
                        if let url = URL(string: link.url) { openURL(url) }
                    } label: {
                        HStack(spacing: 8) {
                            SonarIcon(link.icon, size: 18)
                            Text(t(link.title))
                                .sonarFont(.small, weight: .semibold)
                                .lineLimit(1)
                                .minimumScaleFactor(0.8)
                        }
                        .foregroundStyle(Theme.text)
                        .frame(maxWidth: .infinity, minHeight: 46)
                        .background(Theme.card, in: Capsule())
                        .overlay(Capsule().strokeBorder(Theme.line))
                    }
                    .buttonStyle(PressableStyle(scale: 0.96))
                }
            }

            tipsAgainBlock

            journalBlock
            outputMarkerBlock
            Button(t("Сохранить журнал в Файлы")) {
                journalDocument = PlaybackJournalDocument(CrashLog.sessionText())
                exportingJournal = true
            }
            .font(.subheadline)
            .fileExporter(isPresented: $exportingJournal, document: journalDocument, contentType: .plainText,
                          defaultFilename: "Sonar-playback") { result in
                journalDocument = nil
                if case .failure = result { router.say(t("Не удалось сохранить файл")) }
            }

            Button(role: .destructive) {
                confirmReset = true
            } label: {
                HStack(spacing: 8) {
                    SonarIcon(.refresh, size: 18)
                    Text(t("Сбросить настройки"))
                        .sonarFont(.small, weight: .semibold)
                }
                .foregroundStyle(Theme.danger)
                .frame(maxWidth: .infinity, minHeight: 46)
                .background(Theme.danger.opacity(0.1), in: Capsule())
            }
            .buttonStyle(PressableStyle(scale: 0.97))
            .confirmationDialog(t("Сбросить все настройки? Лайки, плейлисты и сервисы останутся."),
                                isPresented: $confirmReset, titleVisibility: .visible) {
                Button(t("Сбросить"), role: .destructive) { reset() }
                Button(t("Отмена"), role: .cancel) {}
            }
        }
        .frame(maxWidth: .infinity)
        .padding(.top, 10)
        .navigationDestination(isPresented: $showUpdate) { UpdateView() }
    }

    /// «Показать подсказки снова» (docs/ONBOARDING.md §3): повтор шага 3 с Главной. Без входа и в офлайн-режиме выключена,
    /// под кнопкой — почему (как на ПК, `About.svelte`).
    private var tipsAgainBlock: some View {
        let store = OnboardingStore.shared
        let allowed = store.canShowTipsAgain
        let note = allowed ? "Коротко покажу, что где в приложении"
            : offline.isOn ? "В офлайн-режиме подсказки не показываются" : "Подсказки покажутся после входа"
        return VStack(spacing: 6) {
            Button {
                // подсказки стоят на настоящем интерфейсе: на Главную, панель развёрнута, корень прокручен к началу
                store.showTipsAgain()
                chrome.select(.home)
                router.goToTop(.home)
            } label: {
                HStack(spacing: 8) {
                    SonarIcon(.refresh, size: 18)
                    Text(t("Показать подсказки снова")).sonarFont(.small, weight: .semibold)
                }
                .foregroundStyle(Theme.text)
                .frame(maxWidth: .infinity, minHeight: 46)
                .background(Theme.card, in: Capsule())
                .overlay(Capsule().strokeBorder(Theme.line))
                .opacity(allowed ? 1 : 0.45)
            }
            .buttonStyle(PressableStyle(scale: 0.96))
            .disabled(!allowed)
            Text(t(note))
                .sonarFont(.meta)
                .foregroundStyle(Theme.textTertiary)
                .multilineTextAlignment(.center)
        }
    }

    @ViewBuilder
    private var outputMarkerBlock: some View {
        let engine = PlaybackEngine.shared
        if engine.soundMarker != nil {
            VStack(spacing: 10) {
                Text(t("Метка сохранена в журнале. Изменился звук?")).sonarFont(.meta)
                if engine.canRetryMarkedOutput {
                    Button(t("Повторить с текущего места")) { engine.retryMarkedOutput() }
                }
                HStack {
                    Button(t("Звук вернулся")) { engine.reportMarkedOutput(heard: true) }
                    Button(t("Все еще тихо")) { engine.reportMarkedOutput(heard: false) }
                }
                Button(t("Закрыть")) { engine.reportMarkedOutput(heard: nil) }
            }
            .font(.subheadline)
        } else {
            Button(t("Нет звука")) {
                if !engine.markMissingSound() { router.say(t("Сначала выбери трек")) }
            }
            .font(.subheadline)
            .accessibilityHint(t("Отметить момент в журнале, не меняя воспроизведение"))
        }
    }

    @ViewBuilder
    private var journalBlock: some View {
        if case let .sent(code) = logSend {
            VStack(spacing: 8) {
                Text(verbatim: code)
                    .font(.system(size: 28, weight: .bold, design: .monospaced))
                    .foregroundStyle(Theme.text)
                    .textSelection(.enabled)
                Text(t("Код {code} скопирован — вставь его в обращение", ["code": code]))
                    .sonarFont(.meta)
                    .foregroundStyle(Theme.textTertiary)
                    .multilineTextAlignment(.center)
                Button {
                    UIPasteboard.general.string = code
                    Haptics.tap()
                } label: {
                    HStack(spacing: 8) {
                        SonarIcon(.copy, size: 16)
                        Text(t("Скопировать ещё раз")).sonarFont(.small, weight: .semibold)
                    }
                    .foregroundStyle(Theme.text)
                    .frame(maxWidth: .infinity, minHeight: 46)
                    .background(Theme.card, in: Capsule())
                    .overlay(Capsule().strokeBorder(Theme.line))
                }
                .buttonStyle(PressableStyle(scale: 0.96))
            }
            .frame(maxWidth: .infinity)
        } else {
            VStack(spacing: 6) {
                Button {
                    sendLog()
                } label: {
                    HStack(spacing: 8) {
                        SonarIcon(.document, size: 18)
                        Text(logSend == .sending ? t("Отправляю…") : logSend == .failed ? t("Ещё раз") : t("Отправить журнал"))
                            .sonarFont(.small, weight: .semibold)
                    }
                    .foregroundStyle(Theme.text)
                    .frame(maxWidth: .infinity, minHeight: 46)
                    .background(Theme.card, in: Capsule())
                    .overlay(Capsule().strokeBorder(Theme.line))
                }
                .buttonStyle(PressableStyle(scale: 0.96))
                .disabled(logSend == .sending)
                Text(t("В журнал войдут последние действия и сведения об ошибках."))
                    .sonarFont(.meta)
                    .foregroundStyle(Theme.textSecondary)
                if logSend == .failed {
                    Text(t("Не получилось отправить журнал. Проверь интернет и попробуй ещё раз"))
                        .sonarFont(.meta)
                        .foregroundStyle(Theme.danger)
                        .multilineTextAlignment(.center)
                }
            }
        }
    }

    /// Журнал этого запуска — на сервер; код — в буфер и на экран. Сеть — в `Task`, результат — в `@State` на главном акторе.
    private func sendLog() {
        guard logSend != .sending else { return }
        guard !offline.isOn, let server = ReportServer.live else {
            logSend = .failed
            return
        }
        logSend = .sending
        let deviceId = AccountStore.shared.deviceDescriptor.id
        let build = DeviceInfo.build.map(String.init) ?? "?"
        let stamp = Int(Date().timeIntervalSince1970)
        Task {
            do {
                let code = try await server.sendJournal(text: CrashLog.sessionText(), deviceId: deviceId, build: build, stamp: stamp)
                Journal.shared.clearActions()
                UIPasteboard.general.string = code
                Haptics.success()
                withAnimation(Motion.spring) { logSend = .sent(code) }
            } catch {
                let why = PlaybackTrace.failure(error, http: (error as? APIError)?.status).map(\.text).joined(separator: " ")
                CrashLog.warn("журнал из «О приложении» не отправился: \(why)")
                logSend = .failed
            }
        }
    }

    private func check() {
        guard mark == .idle else { return }
        Haptics.hold()
        mark = .spin
        withAnimation(.easeInOut(duration: 1.0)) { turns += 2 }
        Task {
            let started = Date()
            await checker.check()
            // крутится не меньше секунды, даже если ответ пришёл мгновенно
            let left = 1 - Date().timeIntervalSince(started)
            if left > 0 { try? await Task.sleep(for: .seconds(left)) }
            switch checker.status {
            case let .available(release)?:
                router.say(t("Доступна версия {version}", ["version": release.label]))
                mark = .idle
                showUpdate = true
            case let .failed(message)?:
                router.say(message.isEmpty ? t("Не удалось проверить обновления") : message)
                mark = .idle
            default:
                Haptics.success()
                withAnimation(Motion.spring) { mark = .done }
                router.say(t("Новых обновлений не найдено. У тебя последняя версия"))
                try? await Task.sleep(for: .seconds(1.8))
                withAnimation(Motion.spring) { mark = .idle }
            }
        }
    }

    private func reset() {
        settings.resetToDefaults()
        Haptics.success()
        router.say(t("Настройки сброшены"))
    }
}

extension SettingsStore {
    /// «Сбросить настройки»: все ключи с умолчанием — к умолчанию, язык — как в системе. Лайки, плейлисты,
    /// сервисы и пара для подписи хранятся не здесь и остаются.
    func resetToDefaults() {
        reset()
    }
}
