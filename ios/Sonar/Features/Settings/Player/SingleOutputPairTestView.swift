import AVFoundation
import SwiftUI
import UniformTypeIdentifiers

/// Dev-only cold-start laboratory. Both inputs are the user's complete offline downloads.
/// No ordinary queue, account data mutation, provider requests for audio or automatic diagnostic upload.
struct SingleOutputPairTestView: View {
    @Environment(\.scenePhase) private var scenePhase
    @State private var transport = SingleOutputPairTransport()
    @State private var access = InstalledBuildAccess.shared
    @State private var account = AccountStore.shared
    @State private var downloads = DownloadStore.shared
    @State private var first = ""
    @State private var second = ""
    @State private var overlap = 4.0
    @State private var ready = false
    @State private var preparing = false
    @State private var allowed = false
    @State private var finished = false
    @State private var error = false
    @State private var ticket = 0
    @State private var trial = 0
    @State private var pair = 0
    @State private var sessionOwned = false
    @State private var observation: Bool?
    @State private var pauseReason: SingleOutputPairPauseReason?
    @State private var position = 0.0
    @State private var playing = false
    @State private var prepareTask: Task<Void, Never>?
    @State private var journal: SingleOutputLabJournal?
    @State private var exporting = false

    private var admitted: Bool {
        !finished && allowed && scenePhase == .active && access.permitsUse && account.signedIn && account.banned == nil && SonarDeep.amDev
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                Text(t("Тест единого аудиовыхода")).font(.title2.bold())
                Text(t("Лабораторная пара: два локальных файла, один микшер. Простое сведение без EQ и изменения темпа, не штатный DJ."))
                    .foregroundStyle(Theme.textSecondary)
                if finished {
                    Text(t("Тест завершен. Закрой и снова открой Sonar для обычного плеера."))
                    exportButton
                } else if !admitted {
                    Text(t("Для теста необходим подтвержденный доступ Dev и доступ к этой сборке."))
                    if access.checking { ProgressView() }
                    finishButton
                } else {
                    PlayerCard(title: t("Скачанные")) {
                        pick(t("Первый трек"), value: $first)
                        PlayerRowDivider()
                        pick(t("Следующий трек"), value: $second)
                    }
                    if downloads.downloaded.count < 2 { Text(t("Нужны два полностью скачанных трека.")) }
                    Text(t("Длина сведения") + ": \(Int(overlap)) " + t("с"))
                    Slider(value: $overlap, in: 0...6, step: 1).disabled(preparing || ready)
                    Button(t("Подготовить пару")) { preparePair() }
                        .buttonStyle(.borderedProminent)
                        .disabled(first.isEmpty || second.isEmpty || first == second || preparing || ready)
                    if preparing { ProgressView() }
                    if error { Text(t("Не удалось подготовить или запустить тест аудиовыхода.")).foregroundStyle(Theme.danger) }
                    if pauseReason != nil {
                        Text(t("Проход прерван из-за изменения аудиовыхода или аудиосессии. Начни заново."))
                            .foregroundStyle(Theme.textSecondary)
                    }
                    if ready {
                        Text("\(position.formatted(.number.precision(.fractionLength(2)))) / \(transport.duration.formatted(.number.precision(.fractionLength(2)))) s")
                            .monospacedDigit()
                        Button(t("Начать за 5 секунд до перехода")) { playTrial() }
                            .buttonStyle(.borderedProminent)
                            .disabled(playing)
                        if playing { Button(t("Пауза")) { transport.pause(); refresh() } }
                        if trial > 0 {
                            Text(t("Проход") + " \(trial)")
                            HStack {
                                Button(t("Нет звука")) { mark(false) }
                                Button(t("Слышу звук")) { mark(true) }
                            }.buttonStyle(.bordered).disabled(!playing || position < transport.transitionStart)
                            if let observation { Text(observation ? t("Слышу звук") : t("Нет звука")) }
                        }
                        Button(t("Выбрать другую пару")) { resetPair() }
                    }
                    exportButton
                    finishButton
                }
            }
            .padding(Theme.gutter)
        }
        .foregroundStyle(Theme.text)
        .background(Theme.background.ignoresSafeArea())
        .tint(Theme.accent)
        .onAppear {
            SingleOutputLabLaunch.stopTransport = { resetPair() }
        }
        .onDisappear {
            resetPair()
            SingleOutputLabLaunch.stopTransport = nil
        }
        .onChange(of: access.permitsUse) { _, value in if !value { resetPair() } }
        .onChange(of: account.user?.id) { _, _ in resetPair(); allowed = false }
        .onChange(of: account.banned != nil) { _, value in if value { resetPair(); allowed = false } }
        .onChange(of: scenePhase) { _, phase in if phase != .active { resetPair(); allowed = false } }
        .task(id: scenePhase) {
            guard scenePhase == .active, !finished else { return }
            allowed = false
            guard !OfflineFlag.isOn else { return }
            do { try await account.refreshMe() } catch { return }
            guard !Task.isCancelled, account.signedIn, account.banned == nil, SonarDeep.amDev else { return }
            access.refresh()
            let granted = await access.awaitInitialAuthorization(in: access.session)
            guard !Task.isCancelled, scenePhase == .active, !finished else { return }
            allowed = granted
        }
        .task {
            while !Task.isCancelled {
                refresh()
                if (ready || preparing), !admitted { resetPair() }
                if ready, transport.duration == 0 { resetPair() }
                do { try await Task.sleep(for: .milliseconds(150)) } catch { return }
            }
        }
        .fileExporter(isPresented: $exporting, document: journal, contentType: .plainText,
                      defaultFilename: "Sonar-output-lab") { _ in journal = nil }
    }

    private func pick(_ title: String, value: Binding<String>) -> some View {
        Picker(title, selection: value) {
            Text(t("Выбрать")).tag("")
            ForEach(downloads.downloaded) { track in
                Text(verbatim: "\(track.title) · \(track.artist)").tag(track.ref)
            }
        }
        .padding(12)
        .disabled(ready || preparing)
    }

    private var exportButton: some View {
        Button(t("Сохранить журнал в Файлы")) {
            journal = SingleOutputLabJournal(CrashLog.sessionText())
            exporting = true
        }
    }

    private var finishButton: some View {
        Button(t("Завершить тест")) { resetPair(); finished = true }
            .buttonStyle(.bordered)
    }

    private func preparePair() {
        guard admitted, first != second,
              let a = downloads.localURL(first), let b = downloads.localURL(second) else { error = true; return }
        resetPair()
        let current = ticket
        preparing = true
        error = false; pauseReason = nil
        let requestedOverlap = overlap
        prepareTask = Task { @MainActor in
            // A cancelled or superseded Task may still enter its body. Do not touch the new pair.
            guard !Task.isCancelled, ticket == current, admitted else { return }
            do {
                try await transport.prepare(first: a, second: b, overlap: requestedOverlap)
                guard ticket == current else { return }
                guard !Task.isCancelled, admitted else { resetPair(); return }
                ready = true
                pair += 1
                CrashLog.note("OUTPUT_LAB pair=\(pair) prepared overlap=\(requestedOverlap) duration_ms=\(Int(transport.duration * 1000)) transition_ms=\(Int(transport.transitionStart * 1000))")
            } catch {
                guard ticket == current, !Task.isCancelled else { return }
                resetPair()
                self.error = true
            }
            if ticket == current { preparing = false; prepareTask = nil }
        }
    }

    private func playTrial() {
        guard ready, admitted else { return }
        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.playback, mode: .default)
            try session.setActive(true)
            sessionOwned = true
            try transport.seek(to: max(0, transport.transitionStart - 5))
            try transport.play()
            pauseReason = nil
            trial += 1
            observation = nil
            let ports = session.currentRoute.outputs.map { $0.portType.rawValue }.joined(separator: ",")
            CrashLog.note("OUTPUT_LAB pair=\(pair) trial=\(trial) start route=\(ports) channels=\(session.outputNumberOfChannels) volume=\(Int(session.outputVolume * 100))")
            refresh()
        } catch { refresh(); resetPair(); self.error = true }
    }

    private func mark(_ heard: Bool) {
        let at = transport.position
        guard ready, admitted, trial > 0, transport.isPlaying, at.isFinite, at >= transport.transitionStart else { return }
        observation = heard
        CrashLog.note("OUTPUT_LAB pair=\(pair) trial=\(trial) heard=\(heard ? 1 : 0) playing=1 position_ms=\(Int(at * 1000))")
    }

    private func refresh() {
        position = transport.position
        playing = transport.isPlaying
        if let reason = transport.pauseReason, reason != pauseReason {
            pauseReason = reason
            observation = nil
            CrashLog.note("OUTPUT_LAB pair=\(pair) trial=\(trial) interrupted=\(reason.rawValue) position_ms=\(Int(position * 1000))")
        }
    }

    private func resetPair() {
        ticket += 1
        prepareTask?.cancel(); prepareTask = nil
        transport.stop()
        ready = false; preparing = false; observation = nil; trial = 0
        refresh()
        if sessionOwned {
            sessionOwned = false
            try? AVAudioSession.sharedInstance().setActive(false, options: [.notifyOthersOnDeactivation])
        }
    }
}

private struct SingleOutputLabJournal: FileDocument {
    static let readableContentTypes: [UTType] = [.plainText]
    let bytes: Data
    init(_ text: String) { bytes = Data(text.utf8) }
    init(configuration: ReadConfiguration) throws {
        guard let value = configuration.file.regularFileContents else { throw CocoaError(.fileReadCorruptFile) }
        bytes = value
    }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper { FileWrapper(regularFileWithContents: bytes) }
}
