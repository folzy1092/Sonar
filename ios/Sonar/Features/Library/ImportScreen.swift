import SwiftUI
import UniformTypeIdentifiers

/// Перенос плейлиста по ссылке — экран «Нашлось N из M» (ПК: `pages/ImportPage.svelte`, `lib/import.svelte.ts`;
/// ядро — `Core/Import/PlaylistImport.swift`). Вход: Медиатека → «+» → «Перенести по ссылке» (спрашивает ссылку) и
/// карточка плейлиста / альбома в поиске по вставленной ссылке (ссылка уже есть). Строки оживают по мере поиска,
/// сверху — «Нашлось N из M»; ненайденные — отдельным списком с «Искать вручную»; внизу шапки — «Создать плейлист».
/// Импорт живёт вне экрана (`ImportModel.shared`, как `ImportJob` на ПК): закрытие листа и «Искать вручную» его не
/// бросают, повторный вход показывает тот же импорт — с найденным, без нового чтения источника.
@MainActor
@Observable
final class ImportModel {
    private(set) var accountEpoch = UUID()
    private(set) var runID = UUID()
    private(set) var state = ImportState.empty
    private(set) var report = ImportReport(.empty)
    private(set) var keepRepeats = false
    var selectedTracks: [Track] { keepRepeats ? report.includingRepeats : report.tracks }
    var previewCount: Int {
        SonarDeep.importCap(selectedTracks.count, SonarDeep.mine(), quotas: SonarDeep.myQuotasOn)
    }

    func toggleRepeats() {
        guard !running, savedID == nil, hasLiveImport else { return }
        keepRepeats.toggle()
    }
    private var checked = 0
    private var matched = 0
    var summary: ImportSummary {
        guard running else { return report.summary }
        return ImportSummary(checked: checked, matched: matched, total: state.tracks.count, missing: [],
                             done: state.head != nil && checked == state.tracks.count)
    }
    private(set) var error: String?
    private(set) var running = false
    /// Сохранённый плейлист — кнопка становится «Открыть плейлист».
    private(set) var savedID: String?
    /// Ссылка текущего импорта (пусто — ещё не спросили).
    private(set) var link = ""
    /// Sonar Deep: перенесли не всё (без подписки — до 2000 треков за раз) — текст вместо обычного «готово».
    private(set) var capped: String?

    @ObservationIgnored private var task: Task<Void, Never>?
    @ObservationIgnored private var sourceScope: RemoteLibraryScope?
    @ObservationIgnored private let backend: any ImportBackend

    /// Один импорт на приложение: экран берёт его, а не заводит свой.
    static let shared = ImportModel(checkpoint: {
        ListeningOwner.current.directory(in: ListeningOwner.root).map {
            ImportCheckpoint(folder: $0.appendingPathComponent("import-v1", isDirectory: true))
        }
    })

    /// Есть что показать при входе без ссылки: идёт импорт или готов несохранённый.
    var hasLiveImport: Bool {
        sourceScope?.isCurrent() == true && (running || !fileChoices.isEmpty || (state.head != nil && savedID == nil && error == nil))
    }

    private(set) var pending: ImportState?
    private(set) var sourceChanged = false
    private(set) var fileChoices: [ImportSource] = []
    @ObservationIgnored private let checkpoint: @MainActor () -> ImportCheckpoint?
    @ObservationIgnored private var journal: ImportCheckpoint?
    @ObservationIgnored private var snapshotID = UUID()
    @ObservationIgnored private var committed = 0
    @ObservationIgnored private var updatedPages: Set<Int> = []

    init(backend: any ImportBackend = CoreImportBackend(), checkpoint: @escaping @MainActor () -> ImportCheckpoint? = { nil }) {
        self.backend = backend
        self.checkpoint = checkpoint
    }

    /// Возврат к текущей задаче не перечитывает источник. После перезапуска
    /// предлагаем только снимок этого владельца и явно выбранного списка.
    func prepare(_ requested: String?) async {
        if hasLiveImport {
            if let requested { start(requested) }
            return
        }
        let run = runID
        let owner = accountEpoch
        let file = checkpoint()
        let saved = await file?.load()
        guard !Task.isCancelled, owner == accountEpoch, run == runID,
              file?.folder == checkpoint()?.folder else { return }
        if let saved, let head = saved.head,
           requested == nil || PlaylistImport.sameSource(requested ?? "", head.source),
           let scope = RemoteLibraryScope.capture(soundCloud: head.service == .sc, yandex: true) {
            reset()
            journal = file
            sourceScope = scope
            pending = saved
            link = head.source
        } else if let requested {
            start(requested)
        } else {
            reset()
        }
    }

    func resume(run: UUID) {
        guard run == runID, !running, let saved = pending, let head = saved.head,
              let scope = sourceScope, scope.isCurrent(), !OfflineFlag.isOn else { return }
        running = true
        error = nil
        task = Task { [weak self, backend] in
            do {
                let source: ImportSource
                if ApplePlaylistFile.isSource(head.source) {
                    // A local file was chosen explicitly earlier; restore only its sanitized metadata snapshot.
                    source = ImportSource(head: head, tracks: saved.tracks)
                } else {
                    source = try await PlaylistImport.source(head.source, backend: backend.scoped(to: scope.owner))
                }
                guard !Task.isCancelled, let self, self.runID == run else { return }
                guard scope.isCurrent(), self.journal?.folder == self.checkpoint()?.folder else { self.reset(); return }
                let restored = saved.resuming(source)
                self.pending = nil
                self.sourceChanged = restored.changed
                self.state = restored.state
                if ApplePlaylistFile.isSource(head.source) { self.keepRepeats = true }
                self.beginSnapshot()
                self.finish()
                self.retry(.unchecked, run: run)
            } catch {
                guard !Task.isCancelled, let self, self.runID == run else { return }
                guard scope.isCurrent() else { self.reset(); return }
                self.running = false
                self.error = error.localizedDescription
                self.task = nil
            }
        }
    }

    func discard() {
        if sourceScope?.isCurrent() == true { journal?.remove() }
        reset()
    }

    private func beginSnapshot() {
        guard let journal else { return }
        snapshotID = UUID()
        committed = 0
        journal.begin(state, id: snapshotID)
        journal.saveDecisions(state, id: snapshotID)
        saveCompletePages()
    }

    private func saveCompletePages() {
        guard let journal else { return }
        while committed < state.steps.count {
            let range = ImportReport.page(total: state.steps.count, offset: committed)
            guard state.steps[range].allSatisfy({ $0 != nil }) else { return }
            journal.save(state.steps[range].compactMap { $0 }, id: snapshotID)
            committed = range.upperBound
        }
    }

    /// Начать импорт `raw`; прежний останавливается (оставшиеся его треки не ищутся). Та же ссылка, что уже открыта,
    /// без ошибки и с идущим или готовым несохранённым импортом — ничего не меняется (на ПК `start(link, force=false)`).
    func start(_ raw: String) {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed == link, hasLiveImport { return }
        reset()
        link = trimmed
        let soundCloud: Bool
        switch PlaylistImport.target(link) {
        case .soundCloud: soundCloud = true
        case let .collection(ref): soundCloud = ServiceRegistry.service(of: ref) == .sc
        default: soundCloud = false
        }
        guard let scope = RemoteLibraryScope.capture(soundCloud: soundCloud, yandex: true) else { return }
        sourceScope = scope
        journal = checkpoint()
        consume(PlaylistImport.events(link, backend: backend.scoped(to: scope.owner)), scope: scope)
    }

    /// The system picker grants access to one file. Read only on a background task and
    /// retain a memory-only preview; never put the original file or its path in the journal.
    func readFile(_ url: URL, scope: RemoteLibraryScope, run: UUID) {
        guard run == runID, scope.isCurrent(), !OfflineFlag.isOn else { return }
        reset()
        sourceScope = scope
        link = ApplePlaylistFile.sourceMarker
        let readingRun = runID
        running = true
        task = Task { [weak self] in
            let reader = Task.detached(priority: .userInitiated) { try ApplePlaylistFile.read(url) }
            do {
                let sources = try await withTaskCancellationHandler {
                    try await reader.value
                } onCancel: { reader.cancel() }
                guard !Task.isCancelled, let self, self.runID == readingRun else { return }
                guard scope.isCurrent(), !OfflineFlag.isOn else { self.reset(); return }
                self.fileChoices = sources
                self.running = false
                self.task = nil
            } catch {
                guard !Task.isCancelled, let self, self.runID == readingRun else { return }
                guard scope.isCurrent() else { self.reset(); return }
                self.error = error.localizedDescription
                self.running = false
                self.task = nil
            }
        }
    }

    /// Search only after a deliberate choice of playlist. Matched rows use the normal importer.
    func matchFile(_ index: Int, run: UUID) {
        guard run == runID, !running, !OfflineFlag.isOn, fileChoices.indices.contains(index),
              let selectedScope = sourceScope, selectedScope.isCurrent(),
              let scope = RemoteLibraryScope.capture(soundCloud: false, yandex: true),
              scope.owner == selectedScope.owner else { return }
        let source = fileChoices[index]
        reset()
        sourceScope = scope
        link = source.head.source
        keepRepeats = true
        journal = checkpoint() // only the normalized rows, never raw XML, private attributes or paths
        consume(PlaylistImport.events(source, backend: backend.scoped(to: scope.owner)), scope: scope)
    }

    func retry(_ mode: ImportRetry, run: UUID) {
        guard run == runID, !running, hasLiveImport, !OfflineFlag.isOn, let scope = sourceScope,
              let events = PlaylistImport.retry(mode, state: state, backend: backend.scoped(to: scope.owner)) else { return }
        runID = UUID()
        consume(events, scope: scope)
    }

    private func consume(_ events: AsyncStream<ImportEvent>, scope: RemoteLibraryScope) {
        let run = runID
        checked = report.summary.checked
        matched = report.summary.matched
        running = true
        task = Task { [weak self] in
            for await event in events {
                guard !Task.isCancelled, let self, run == self.runID else { return }
                guard scope.isCurrent() else {
                    self.reset()
                    return
                }
                self.apply(event)
            }
            guard !Task.isCancelled, let self, run == self.runID else { return }
            self.finish()
        }
    }

    /// «Остановить»: поток закрывается, остальные треки не ищутся (закрытие экрана импорт не останавливает).
    func stop(run: UUID) {
        guard run == runID, running else { return }
        guard state.head != nil else { reset(); return }
        task?.cancel()
        finish()
    }

    private func finish() {
        task = nil
        for start in updatedPages {
            let range = ImportReport.page(total: state.steps.count, offset: start)
            journal?.save(state.steps[range].compactMap { $0 }, id: snapshotID)
        }
        updatedPages.removeAll()
        report = ImportReport(state)
        running = false
    }

    /// Назад к вводу ссылки: импорт останавливается, найденное забывается.
    func reset() {
        task?.cancel()
        task = nil
        running = false
        runID = UUID()
        sourceScope = nil
        journal = nil
        pending = nil
        sourceChanged = false
        fileChoices = []
        committed = 0
        updatedPages.removeAll()
        link = ""
        state = .empty
        report = ImportReport(.empty)
        keepRepeats = false
        error = nil
        savedID = nil
        capped = nil
    }

    func providerChanged() {
        if let sourceScope, !sourceScope.isCurrent() { reset() }
    }

    func accountChanged() {
        accountEpoch = UUID()
        reset()
    }

    /// Отложенное нажатие из предыдущего импорта не меняет новую строку с тем же номером.
    func chooseVersion(_ ref: String?, at index: Int, run: UUID) {
        guard run == runID, !running, hasLiveImport else { return }
        state = state.choosing(ref, at: index)
        journal?.saveDecisions(state, id: snapshotID)
        report = ImportReport(state)
    }

    private func apply(_ event: ImportEvent) {
        switch event {
        case let .failed(message):
            error = message
        case let .step(step):
            guard state.steps.indices.contains(step.index), state.manual[step.index] == nil else { return }
            if let old = state.steps[step.index] {
                guard old.status == .missing else { return }
            } else {
                checked += 1
            }
            if step.status != .missing { matched += 1 }
        case .head, .finished:
            break
        }
        state.apply(event)
        switch event {
        case .head:
            beginSnapshot()
        case let .step(step):
            if step.index < committed {
                updatedPages.insert(step.index / ImportReport.pageSize * ImportReport.pageSize)
            } else if step.index < committed + ImportReport.pageSize {
                saveCompletePages()
            }
        default: break
        }
    }

    /// Сохранить найденное смешанным плейлистом (источник — `sourceRef`, как на ПК). Нечего сохранять — nil.
    @discardableResult
    func create(name: String, in store: PlaylistStore = .shared) -> String? {
        guard let scope = sourceScope, scope.isCurrent() else { return nil }
        let epoch = accountEpoch
        if let savedID { return savedID }
        guard !running, let head = state.head else { return nil }
        let all = selectedTracks
        guard !all.isEmpty else { return nil }
        let sub = SonarDeep.mine()
        let tracks = Array(all.prefix(SonarDeep.importCap(all.count, sub, quotas: SonarDeep.myQuotasOn)))
        let typed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let title = typed.isEmpty ? head.title : typed
        let id = store.create(name: title.isEmpty ? t("Плейлист") : title, tracks: tracks, sourceRef: head.source, preserveOccurrences: keepRepeats, importRun: runID) {
            epoch == accountEpoch && scope == sourceScope && scope.isCurrent()
        }
        guard epoch == accountEpoch, scope == sourceScope, scope.isCurrent() else { return nil }
        savedID = id
        if id != nil { journal?.remove() }
        if savedID != nil, tracks.count < all.count {
            let text = t("Перенесено {n} из {total}: без Sonar Deep — до {n} треков за раз",
                         ["n": String(tracks.count), "total": String(all.count)])
            capped = SonarDeep.testFreeOn ? t("Режим тестирования Free") + ". " + text + " " + SonarDeep.quotaTestNote : text
        }
        return savedID
    }
}

/// Запрос на экран импорта: `link` — готовая ссылка (поиск) или nil (Медиатека: спросить).
@MainActor
struct ImportRequest: Identifiable {
    let id = UUID()
    let accountEpoch = ImportModel.shared.accountEpoch
    let link: String?
}

extension View {
    /// Лист «Перенести по ссылке» — один для Медиатеки и поиска.
    func importSheet(_ request: Binding<ImportRequest?>) -> some View {
        sheet(item: request) { item in
            Group {
                if item.accountEpoch == ImportModel.shared.accountEpoch {
                    ImportScreen(link: item.link, accountEpoch: item.accountEpoch)
                }
            }
                .onChange(of: ImportModel.shared.accountEpoch, initial: true) { _, epoch in
                    if item.accountEpoch != epoch, request.wrappedValue?.id == item.id { request.wrappedValue = nil }
                }
                .presentationDetents([.large])
                .presentationDragIndicator(.visible)
                .presentationCornerRadius(30)
                .presentationBackground(Theme.background)
        }
    }
}

struct ImportScreen: View {
    let link: String?
    let accountEpoch: UUID
    @Environment(PlaybackEngine.self) private var engine
    @Environment(Router.self) private var router
    @Environment(ChromeState.self) private var chrome
    @Environment(\.dismiss) private var dismiss
    private let model = ImportModel.shared
    @State private var input = ""
    @State private var name = ""
    @State private var sourceOffset = 0
    @State private var missingOffset = 0
    @State private var undo: ImportUndo?
    @State private var exporting = false
    @State private var document: ImportCSV?
    @State private var choosingFile = false
    @State private var pickerRun: UUID?
    @State private var pickerScope: RemoteLibraryScope?
    @FocusState private var inputFocused: Bool

    private var summary: ImportSummary { model.summary }

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 0) {
                topBar
                if let saved = model.pending, let head = saved.head {
                    restorePanel(head)
                } else if model.link.isEmpty {
                    ask
                } else if let error = model.error {
                    failed(error)
                } else if !model.fileChoices.isEmpty {
                    fileSelection
                } else if let head = model.state.head {
                    header(head)
                    if head.partial == true {
                        if head.total > model.state.tracks.count {
                            HintCard(icon: .info, text: t("Каталог вернул неполный список. Доступно треков: {n} из {total}.", ["n": String(model.state.tracks.count), "total": String(head.total)]))
                        } else {
                            HintCard(icon: .info, text: t("Список неполный. Получено треков: {n}; всего неизвестно.", ["n": String(model.state.tracks.count)]))
                        }
                    }
                    summaryBlock
                    if model.sourceChanged {
                        Text(t("Источник изменился. Проверь список перед импортом."))
                            .sonarFont(.small, weight: .semibold)
                            .foregroundStyle(Theme.text)
                            .padding(.top, Sp.s3)
                    }
                    saveForm(head)
                    if !model.running, summary.total > 0 { reportActions }
                    if !summary.missing.isEmpty, !model.running { missingBlock }
                    tracksBlock(head)
                } else {
                    reading
                }
            }
            .padding(.horizontal, Theme.gutter)
            .padding(.top, 20)
            .padding(.bottom, 40)
        }
        .scrollIndicators(.hidden)
        .scrollDismissesKeyboard(.interactively)
        .background(Theme.background)
        .statusBarBackdrop()
        .animation(Motion.spring, value: model.state.head == nil)
        .animation(Motion.spring, value: model.running)
        .onReceive(NotificationCenter.default.publisher(for: .servicesChanged)) { _ in
            Task { @MainActor in
                guard accountEpoch == model.accountEpoch else { return }
                model.providerChanged()
            }
        }
        .onChange(of: model.link) { _, _ in
            sourceOffset = 0
            missingOffset = 0
        }
        .confirmImportUndo($undo) { plan in
            if model.savedID == plan.playlist.id, model.runID == plan.receipt.run { anotherLink() }
        }
        .fileExporter(isPresented: $exporting, document: document, contentType: .commaSeparatedText,
                      defaultFilename: "sonar-import") { result in
            document = nil
            if case .failure = result { router.say(t("Не удалось сохранить файл")) }
        }
        .fileImporter(isPresented: $choosingFile, allowedContentTypes: [.xml, .propertyList, .json], allowsMultipleSelection: false) { result in
            guard accountEpoch == model.accountEpoch, let run = pickerRun, let scope = pickerScope,
                  run == model.runID, scope.isCurrent() else { return }
            pickerRun = nil
            pickerScope = nil
            if case let .success(urls) = result, let url = urls.first {
                model.readFile(url, scope: scope, run: run)
            }
        }
        .task {
            guard accountEpoch == model.accountEpoch else { return }
            await model.prepare(link)
            inputFocused = model.link.isEmpty
        }
    }

    private func restorePanel(_ head: ImportHead) -> some View {
        let run = model.runID
        return VStack(alignment: .leading, spacing: Sp.s3) {
            Text(head.title).sonarFont(.sub).foregroundStyle(Theme.text)
            Text(t("Сохранён предыдущий список. Продолжить с места остановки?"))
                .sonarFont(.body).foregroundStyle(Theme.textSecondary)
            if model.running {
                reading
            } else if OfflineMode.shared.isOn {
                Text(t("Выйди из офлайна, чтобы продолжить поиск."))
                    .sonarFont(.small).foregroundStyle(Theme.textSecondary)
            } else {
                if let error = model.error {
                    Text(t(error)).sonarFont(.small).foregroundStyle(Theme.textSecondary)
                }
                AccentCapsuleButton(icon: .transfer, title: t("Продолжить импорт")) { model.resume(run: run) }
                SecondaryButton(title: t("Начать заново")) {
                    guard accountEpoch == model.accountEpoch, run == model.runID else { return }
                    if ApplePlaylistFile.isSource(head.source) {
                        model.discard()
                        pickFile()
                    } else {
                        model.start(head.source)
                    }
                }
            }
        }
        .padding(.top, Sp.s5)
    }

    // MARK: - Верх и ввод

    private var topBar: some View {
        HStack {
            Text(t("Перенести по ссылке"))
                .sonarFont(.display, weight: .semibold)
                .foregroundStyle(Theme.text)
                .lineLimit(1)
                .minimumScaleFactor(0.75)
                .layoutPriority(1)
            Spacer(minLength: Sp.s3)
            if !model.link.isEmpty {
                Button(t("Другая ссылка")) { anotherLink() }
                    .sonarFont(.small, weight: .semibold)
                    .foregroundStyle(Theme.textSecondary)
                    .lineLimit(1)
                    .buttonStyle(PressableStyle())
            }
            CircleButton(icon: .close, size: Ctl.l, iconSize: 20, label: t("Закрыть")) { dismiss() }
        }
    }

    /// «Другая ссылка»: прежний импорт останавливается, снова поле ввода.
    private func anotherLink() {
        model.discard()
        input = ""
        name = ""
    }

    private var inputOK: Bool { ServiceLink.looksLikeLink(input) }

    private var ask: some View {
        VStack(alignment: .leading, spacing: Sp.s3) {
            Text(t("Каждому треку — пара в подключённых сервисах"))
                .sonarFont(.small)
                .foregroundStyle(Theme.textSecondary)
            TextField("https://…", text: $input)
                .focused($inputFocused)
                // поле есть только без ссылки: «Другая ссылка» возвращает его — фокус сразу в него
                .onAppear { inputFocused = true }
                .keyboardType(.URL)
                .autocorrectionDisabled()
                .textInputAutocapitalization(.never)
                .submitLabel(.go)
                .onSubmit { go() }
                .foregroundStyle(Theme.text)
                .padding(.horizontal, 18)
                .frame(height: 48)
                .background(Theme.raised.opacity(0.92), in: Capsule())
            AccentCapsuleButton(icon: .transfer, title: t("Перенести")) { go() }
                .disabled(!inputOK)
                .opacity(inputOK ? 1 : 0.5)
            SecondaryButton(title: t("Выбрать файл плейлиста")) { pickFile() }
                .disabled(OfflineMode.shared.isOn)
            Text(t("Файл остается на устройстве. После выбора плейлиста названия и исполнители используются для поиска в доступных сервисах."))
                .sonarFont(.small)
                .foregroundStyle(Theme.textSecondary)
        }
        .padding(.top, Sp.s5)
    }

    private func pickFile() {
        guard accountEpoch == model.accountEpoch, !OfflineMode.shared.isOn,
              let scope = RemoteLibraryScope.capture(soundCloud: false) else { return }
        inputFocused = false
        pickerRun = model.runID
        pickerScope = scope
        choosingFile = true
    }

    private var fileSelection: some View {
        let run = model.runID
        return VStack(alignment: .leading, spacing: Sp.s3) {
            Text(t("Выбери плейлист для переноса")).sonarFont(.sub)
                .foregroundStyle(Theme.text)
            ForEach(Array(model.fileChoices.enumerated()), id: \.offset) { index, source in
                Button {
                    model.matchFile(index, run: run)
                } label: {
                    HStack {
                        VStack(alignment: .leading, spacing: 4) {
                            Text(source.head.title).sonarFont(.body, weight: .semibold)
                                .foregroundStyle(Theme.text)
                            Text(tracksCount(source.head.total)).sonarFont(.meta)
                                .foregroundStyle(Theme.textSecondary)
                        }
                        Spacer()
                        SonarIcon(.transfer, size: 22).foregroundStyle(Theme.textSecondary)
                    }
                    .padding(Sp.s3)
                    .frame(maxWidth: .infinity, alignment: .leading)
                }.buttonStyle(PressableStyle()).disabled(OfflineMode.shared.isOn)
            }
        }
        .padding(.top, Sp.s4)
    }

    private func go() {
        guard inputOK else { return }
        inputFocused = false
        model.start(input)
    }

    private var reading: some View {
        VStack(spacing: Sp.s3) {
            ProgressView().tint(Theme.textSecondary)
            Text(t("Читаю список треков…"))
                .sonarFont(.small)
                .foregroundStyle(Theme.textSecondary)
        }
        .frame(maxWidth: .infinity)
        .padding(.top, 60)
    }

    private func failed(_ message: String) -> some View {
        VStack(alignment: .leading, spacing: Sp.s4) {
            Text(t("Не открылось"))
                .sonarFont(.sub, weight: .semibold)
                .foregroundStyle(Theme.text)
            HintCard(icon: .info, text: t(message))
            if let link = ExternalCatalogLink.parse(model.link),
               let url = URL(string: link.url) {
                if link.collectionKey != nil {
                    AccentCapsuleButton(icon: .refresh, title: t("Повторить")) { model.start(model.link) }
                    SecondaryButton(title: t("Выбрать файл плейлиста")) { pickFile() }
                        .disabled(OfflineMode.shared.isOn)
                    Text(t("Файл остается на устройстве. После выбора плейлиста названия и исполнители используются для поиска в доступных сервисах."))
                        .sonarFont(.small).foregroundStyle(Theme.textSecondary)
                }
                Link(t("Открыть в {service}", ["service": t(link.provider.name)]), destination: url)
                    .foregroundStyle(Theme.text)
            } else if ApplePlaylistFile.isSource(model.link) {
                AccentCapsuleButton(icon: .transfer, title: t("Выбрать файл плейлиста")) { pickFile() }
            } else {
                AccentCapsuleButton(icon: .refresh, title: t("Повторить")) { model.start(model.link) }
            }
        }
        .padding(.top, Sp.s5)
    }

    // MARK: - Шапка и итог

    private func header(_ head: ImportHead) -> some View {
        HStack(spacing: Sp.s4) {
            CoverImage(url: head.coverURL, cornerRadius: 16).frame(width: 96, height: 96)
            VStack(alignment: .leading, spacing: Sp.s1) {
                HStack(spacing: 6) {
                    if let service = head.service { ServiceBadge(id: service, size: 20) }
                    Text((head.service.map { t(ServiceRegistry.info($0).name) } ?? head.catalog.map { t($0.name) } ?? t("Каталог")) + " · " + (head.album ? t("Альбом") : t("Плейлист")))
                        .sonarFont(.meta)
                        .foregroundStyle(Theme.textSecondary)
                        .lineLimit(1)
                }
                Text(head.title)
                    .sonarFont(.sub, weight: .semibold)
                    .foregroundStyle(Theme.text)
                    .lineLimit(2)
                Text((head.owner.isEmpty ? "" : head.owner + " · ") + tracksCount(head.total) + (head.partial == true && head.total == model.state.tracks.count ? " · " + t("неполный список") : ""))
                    .sonarFont(.small)
                    .foregroundStyle(Theme.textSecondary)
                    .lineLimit(1)
            }
            Spacer(minLength: 0)
        }
        .padding(.top, Sp.s5)
    }

    private var foundText: String {
        if model.state.head?.partial == true {
            return t("Нашлось {n} в полученной части списка", ["n": String(summary.matched)])
        }
        return tn(summary.matched, "Нашёлся {n} из {total}", "Нашлось {n} из {total}", "Нашлось {n} из {total}")
            .replacingOccurrences(of: "{n}", with: String(summary.matched))
            .replacingOccurrences(of: "{total}", with: String(summary.total))
    }

    private var summaryBlock: some View {
        VStack(alignment: .leading, spacing: Sp.s2) {
            HStack(spacing: Sp.s3) {
                Text(foundText)
                    .sonarFont(.sub, weight: .bold)
                    .foregroundStyle(Theme.text)
                Spacer(minLength: 0)
                if model.running {
                    let run = model.runID
                    Button(t("Остановить")) { model.stop(run: run) }
                        .sonarFont(.small, weight: .semibold)
                        .foregroundStyle(Theme.textSecondary)
                        .buttonStyle(PressableStyle())
                }
            }
            if model.running {
                Text(t("Ищу пары в подключённых сервисах…"))
                    .sonarFont(.small)
                    .foregroundStyle(Theme.textSecondary)
            } else if !summary.missing.isEmpty {
                let n = summary.missing.count
                Text("\(n) " + tn(n, "трек не нашёлся", "трека не нашлись", "треков не нашлись"))
                    .sonarFont(.small)
                    .foregroundStyle(Theme.textSecondary)
            }
            if !model.running, model.report.tracks.count < summary.matched {
                Text(t("Уникальных треков — {n}.", ["n": String(model.report.tracks.count)]))
                    .sonarFont(.small)
                    .foregroundStyle(Theme.textSecondary)
            }
            progressBar
        }
        .padding(.top, Sp.s5)
        .accessibilityElement(children: .contain)
    }

    private var progressBar: some View {
        GeometryReader { geo in
            ZStack(alignment: .leading) {
                Capsule().fill(Theme.raised)
                Capsule()
                    .fill(model.running ? Theme.accent : Theme.success)
                    .frame(width: geo.size.width * PlaylistImport.progressShare(summary))
            }
        }
        .frame(height: 4)
        .animation(Motion.spring, value: summary.checked)
        .padding(.top, Sp.s1)
    }

    private func saveForm(_ head: ImportHead) -> some View {
        let revision = model.report.revision
        let keep = model.keepRepeats
        let count = model.previewCount
        let limit = SonarDeep.myPlaylistLimit
        let fits = PlaylistAccess.fits(count, limit: limit)
        return VStack(spacing: Sp.s3) {
            if head.catalog != nil, count > 0, !model.running, model.savedID == nil {
                SecondaryButton(title: t("Слушать")) {
                    guard model.accountEpoch == accountEpoch, model.report.revision == revision,
                          count == model.previewCount, !OfflineFlag.isOn else { return }
                    let tracks = Array(model.selectedTracks.prefix(count))
                    guard !tracks.isEmpty else { return }
                    engine.play(tracks, at: 0, context: head.title, tapped: true)
                }
                .disabled(OfflineFlag.isOn)
            }

            TextField(head.title, text: $name)
                .autocorrectionDisabled()
                .foregroundStyle(Theme.text)
                .disabled(model.savedID != nil)
                .padding(.horizontal, 18)
                .frame(height: 48)
                .background(Theme.raised.opacity(0.92), in: Capsule())
                .accessibilityLabel(t("Название"))
            if let id = model.savedID {
                AccentCapsuleButton(icon: .check, title: t("Открыть плейлист")) { openSaved() }
                if let plan = PlaylistStore.shared.importUndo(id), plan.receipt.run == model.runID {
                    SecondaryButton(title: t("Отменить импорт")) { undo = plan }
                }
            } else {
                if !model.running {
                    if !model.report.ambiguous.isEmpty {
                        Text(t("Проверь совпадения — {n}", ["n": String(model.report.ambiguous.count)]))
                            .sonarFont(.small).foregroundStyle(Theme.textSecondary)
                    }
                    if model.report.includingRepeats.count > model.report.tracks.count {
                        SecondaryButton(title: keep ? t("Убрать повторы из источника") : t("Оставить повторы из источника")) {
                            model.toggleRepeats()
                        }
                    }
                    if !fits, let limit {
                        Text(t("В плейлисте поместится до {n} треков", ["n": String(limit)]))
                            .sonarFont(.small).foregroundStyle(Theme.textSecondary)
                    } else {
                        Text(t("Будет добавлено треков — {n}", ["n": String(count)]))
                            .sonarFont(.small).foregroundStyle(Theme.textSecondary)
                    }
                }
                AccentCapsuleButton(icon: .transfer, title: t("Создать плейлист")) {
                    guard revision == model.report.revision, keep == model.keepRepeats, count == model.previewCount,
                          limit == SonarDeep.myPlaylistLimit, fits else {
                        router.say(t("Источник изменился. Проверь список перед импортом."))
                        return
                    }
                    save()
                }
                    .disabled(model.running || summary.matched == 0 || !fits)
                    .opacity(model.running || summary.matched == 0 || !fits ? 0.5 : 1)
            }
        }
        .padding(.top, Sp.s4)
    }

    private func save() {
        guard model.create(name: name) != nil else {
            // отказ Sonar Deep (предел плейлистов) уже показан тостом `DeepAccess.notice`
            if DeepAccess.shared.notice == nil {
                router.say(summary.matched == 0 ? t("Переносить нечего: ни один трек не нашёлся") : t("Не удалось сохранить плейлист"))
            }
            return
        }
        let title = name.trimmingCharacters(in: .whitespaces).isEmpty ? (model.state.head?.title ?? "") : name
        router.say(model.capped ?? t("Плейлист «{name}» теперь в медиатеке", ["name": title]))
    }

    private func openSaved() {
        guard let id = model.savedID else { return }
        dismiss()
        chrome.select(.library)
        router.push(.sonarPlaylist(id: id), on: .library, chrome: chrome)
    }

    // MARK: - Списки

    private var reportActions: some View {
        let run = model.runID
        return VStack(alignment: .leading, spacing: Sp.s2) {
            if model.savedID == nil, !summary.done || !summary.missing.isEmpty {
                if !summary.done {
                    Text(t("Поиск остановлен. Проверено {checked} из {total}.",
                           ["checked": String(summary.checked), "total": String(summary.total)]))
                        .sonarFont(.small)
                        .foregroundStyle(Theme.textSecondary)
                }
                if OfflineMode.shared.isOn {
                    Text(t("Выйди из офлайна, чтобы продолжить поиск."))
                        .sonarFont(.small)
                        .foregroundStyle(Theme.textSecondary)
                } else {
                    if !summary.done {
                        SecondaryButton(title: t("Продолжить")) { model.retry(.unchecked, run: run) }
                    }
                    if !summary.missing.isEmpty {
                        SecondaryButton(title: t("Повторить для ненайденных")) { model.retry(.missing, run: run) }
                    }
                }
            }
            Button {
                guard model.runID == run, !model.running, model.accountEpoch == accountEpoch else { return }
                document = ImportCSV(ImportReport.csv(model.state))
                exporting = true
            } label: {
                Text(t("Отчёт без личных данных (CSV)"))
                    .sonarFont(.small, weight: .medium)
                    .foregroundStyle(Theme.textSecondary)
                    .frame(maxWidth: .infinity, minHeight: Ctl.l)
                    .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle())
        }
        .padding(.top, Sp.s2)
    }

    @ViewBuilder
    private func pager(_ page: Range<Int>, total: Int, offset: Binding<Int>) -> some View {
        if total > ImportReport.pageSize {
            HStack(spacing: Sp.s3) {
                CircleButton(icon: .arrowLeft, size: Ctl.l, label: t("Назад")) {
                    offset.wrappedValue = max(0, page.lowerBound - ImportReport.pageSize)
                }
                .disabled(page.lowerBound == 0)
                .opacity(page.lowerBound == 0 ? 0.4 : 1)
                Text(t("{first}–{last} из {total}", ["first": String(page.lowerBound + 1),
                                                    "last": String(page.upperBound), "total": String(total)]))
                    .sonarFont(.small, mono: true)
                    .foregroundStyle(Theme.textSecondary)
                    .frame(maxWidth: .infinity)
                CircleButton(icon: .arrowRight, size: Ctl.l, label: t("Дальше")) {
                    offset.wrappedValue = page.upperBound
                }
                .disabled(page.upperBound == total)
                .opacity(page.upperBound == total ? 0.4 : 1)
            }
        }
    }

    private func number(_ index: Int) -> some View {
        Text(String(index + 1))
            .sonarFont(.meta, mono: true)
            .foregroundStyle(Theme.textSecondary)
            .fixedSize()
    }

    private var missingBlock: some View {
        let run = model.runID
        let tracks = model.state.tracks
        let missing = summary.missing
        let page = ImportReport.page(total: missing.count, offset: missingOffset)
        return LazyVStack(alignment: .leading, spacing: Sp.s2) {
            Text(t("Не нашлись"))
                .sonarFont(.sub, weight: .semibold)
                .foregroundStyle(Theme.text)
            pager(page, total: missing.count, offset: $missingOffset)
            ForEach(missing[page], id: \.self) { index in
                let track = tracks[index]
                HStack(spacing: Sp.s3) {
                    number(index)
                    CoverImage(url: track.coverURL, cornerRadius: 8).frame(width: 40, height: 40)
                    names(track)
                    if !OfflineMode.shared.isOn {
                        CircleButton(icon: .search, size: Ctl.l, label: t("Искать вручную")) {
                            guard run == model.runID else { return }
                            searchManually(track)
                        }
                    }
                }
                if run == model.runID { versionChoice(index) }
            }
        }
        .padding(.top, Sp.s6)
    }

    /// «Искать вручную»: запрос «исполнитель название» — в поиск, лист закрывается.
    private func searchManually(_ track: Track) {
        guard model.hasLiveImport, !OfflineMode.shared.isOn else { return }
        router.requestSearch(PlaylistImport.manualQuery(track))
        dismiss()
        chrome.select(.search)
    }

    private func names(_ track: Track) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(track.title).sonarFont(.small).foregroundStyle(Theme.text).lineLimit(1)
            Text(track.artist).sonarFont(.meta).foregroundStyle(Theme.textSecondary).lineLimit(1)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private func tracksBlock(_ head: ImportHead) -> some View {
        // LazyVStack может запросить строку уже после сброса модели при отмене импорта.
        let run = model.runID
        let tracks = model.state.tracks
        let total = tracks.count
        let page = ImportReport.page(total: total, offset: sourceOffset)
        return LazyVStack(alignment: .leading, spacing: Sp.s2) {
            Text(head.album ? t("Треки альбома") : t("Треки плейлиста"))
                .sonarFont(.sub, weight: .semibold)
                .foregroundStyle(Theme.text)
            pager(page, total: total, offset: $sourceOffset)
            ForEach(page, id: \.self) { index in
                if run == model.runID { row(index, tracks[index]) }
            }
        }
        .padding(.top, Sp.s6)
    }

    private func row(_ index: Int, _ track: Track) -> some View {
        let step = model.state.resolvedStep(at: index)
        return VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: Sp.s3) {
                number(index)
                CoverImage(url: track.coverURL, cornerRadius: 8).frame(width: 40, height: 40)
                VStack(alignment: .leading, spacing: 2) {
                    names(track)
                    status(step, track)
                    if model.state.manual[index] != nil {
                        Text(t("Выбрано вручную")).sonarFont(.meta, weight: .semibold).foregroundStyle(Theme.text)
                    }
                    if !model.running, model.report.ambiguous.contains(index) {
                        Text(t("Для разных треков выбрана одна версия. Проверь совпадение."))
                            .sonarFont(.meta).foregroundStyle(Theme.textSecondary)
                    } else if !model.running, let first = model.report.repeats[index] {
                        Text(t("Повтор строки {n}", ["n": String(first + 1)]))
                            .sonarFont(.meta).foregroundStyle(Theme.textSecondary)
                    }
                }
            }
            .opacity(step?.status == .missing ? 0.6 : 1)
            .accessibilityElement(children: .combine)
            versionChoice(index)
        }
    }

    @ViewBuilder
    private func versionChoice(_ index: Int) -> some View {
        if !model.running, model.savedID == nil, model.state.steps.indices.contains(index),
           let step = model.state.steps[index], !step.alternatives.isEmpty {
            let run = model.runID
            ImportVersionChoice(step: step, manual: model.state.manual[index]) { ref in
                model.chooseVersion(ref, at: index, run: run)
            }
            .id("\(run)-\(index)")
        }
    }

    @ViewBuilder
    private func status(_ step: ImportStep?, _ track: Track) -> some View {
        if let step {
            if step.status == .missing {
                HStack(spacing: 4) {
                    SonarIcon(.close, size: 12)
                    Text(t("Не нашёлся"))
                }
                .sonarFont(.meta)
                .foregroundStyle(Theme.textTertiary)
            } else if let pair = PlaylistImport.pair(step, for: track) {
                HStack(spacing: 4) {
                    if let id = ServiceRegistry.service(of: pair.ref) { ServiceBadge(id: id, size: 16) }
                    Text("\(pair.artist) — \(pair.title)").lineLimit(2)
                }
                .sonarFont(.meta)
                .foregroundStyle(Theme.textSecondary)
                if pair.explicit {
                    Text(t("Нецензурная лексика")).sonarFont(.meta).foregroundStyle(Theme.textSecondary)
                }
            } else {
                HStack(spacing: 4) {
                    SonarIcon(.check, size: 12)
                    Text(t("Как есть"))
                }
                .sonarFont(.meta)
                .foregroundStyle(Theme.textTertiary)
            }
        } else {
            HStack(spacing: 6) {
                if model.running { ProgressView().controlSize(.mini).tint(Theme.textTertiary) }
                Text(model.running ? t("Ищу…") : t("Не проверено"))
            }
            .sonarFont(.meta)
            .foregroundStyle(Theme.textTertiary)
            .opacity(model.running ? 1 : 0.4)
        }
    }
}

private struct ImportCSV: FileDocument {
    static var readableContentTypes: [UTType] { [.commaSeparatedText] }
    let bytes: Data
    init(_ text: String) { bytes = Data(text.utf8) }
    init(configuration: ReadConfiguration) throws {
        guard let data = configuration.file.regularFileContents else { throw CocoaError(.fileReadCorruptFile) }
        bytes = data
    }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper { FileWrapper(regularFileWithContents: bytes) }
}

/// Один возможный вариант показываем сразу. Для нескольких раскрываем только уже полученную выдачу.
private struct ImportVersionChoice: View {
    let step: ImportStep
    let manual: Track?
    let choose: @MainActor (String?) -> Void
    @State private var expanded = false

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            if step.track == nil, step.alternatives.count == 1, let only = step.alternatives.first {
                if manual == nil {
                    option(only, caption: t("Выбрать версию"), selected: false)
                } else {
                    undoMissing
                }
            } else {
                Button { expanded.toggle() } label: {
                    HStack(spacing: Sp.s2) {
                        Text(t("Выбрать версию")).sonarFont(.small, weight: .medium)
                        SonarIcon(.chevronDown, size: 14).rotationEffect(.degrees(expanded ? 180 : 0))
                    }
                    .foregroundStyle(Theme.textSecondary)
                    .frame(minHeight: Ctl.l)
                    .contentShape(Rectangle())
                }
                .buttonStyle(PressableStyle())
                if expanded {
                    if let automatic = step.track {
                        option(automatic, caption: manual == nil ? t("Автовыбор") : t("Вернуть автовыбор"),
                               selected: manual == nil)
                    } else if manual != nil {
                        undoMissing
                    }
                    ForEach(step.alternatives) { track in
                        option(track, caption: nil, selected: track.ref == manual?.ref)
                    }
                }
            }
        }
        .padding(.leading, 40 + Sp.s3)
    }

    private var undoMissing: some View {
        Button {
            expanded = false
            choose(nil)
        } label: {
            Text(t("Вернуть автовыбор") + " · " + t("Не нашёлся"))
                .sonarFont(.small, weight: .medium)
                .foregroundStyle(Theme.textSecondary)
                .multilineTextAlignment(.leading)
                .frame(minHeight: Ctl.l)
                .contentShape(Rectangle())
        }
        .buttonStyle(PressableStyle())
    }

    private func option(_ track: Track, caption: String?, selected: Bool) -> some View {
        Button {
            expanded = false
            choose(track.ref == step.track?.ref ? nil : track.ref)
        } label: {
            HStack(spacing: Sp.s2) {
                if let id = ServiceRegistry.service(of: track.ref) { ServiceBadge(id: id, size: 18) }
                VStack(alignment: .leading, spacing: 2) {
                    if let caption { Text(caption).sonarFont(.meta, weight: .semibold).foregroundStyle(Theme.textSecondary) }
                    Text(track.title).sonarFont(.small, weight: .medium).foregroundStyle(Theme.text)
                    Text(track.artist).sonarFont(.meta).foregroundStyle(Theme.textSecondary)
                    if track.explicit {
                        Text(t("Нецензурная лексика")).sonarFont(.meta).foregroundStyle(Theme.textSecondary)
                    }
                }
                .multilineTextAlignment(.leading)
                .frame(maxWidth: .infinity, alignment: .leading)
                DurationPill(ms: track.durationMs)
                if selected { SonarIcon(.check, size: 16).foregroundStyle(Theme.text) }
            }
            .padding(.vertical, Sp.s2)
            .frame(minHeight: Ctl.l)
            .contentShape(Rectangle())
        }
        .buttonStyle(PressableStyle())
        .accessibilityAddTraits(selected ? .isSelected : [])
    }
}

private struct ConfirmImportUndo: ViewModifier {
    @Binding var plan: ImportUndo?
    let applied: @MainActor (ImportUndo) -> Void
    @Environment(Router.self) private var router

    func body(content: Content) -> some View {
        content
            .onChange(of: ImportModel.shared.accountEpoch) { _, _ in plan = nil }
            .alert(t("Отменить импорт?"), isPresented: Binding(
                get: { plan != nil }, set: { if !$0 { plan = nil } }
            ), presenting: plan) { request in
                Button(t("Отмена"), role: .cancel) {}
                Button(t("Отменить импорт"), role: .destructive) {
                    if PlaylistStore.shared.undoImport(request) {
                        applied(request)
                        router.say(request.conflicts.isEmpty ? t("Импорт отменён")
                                   : t("Проверь изменённые песни. Мы оставили их в плейлисте."))
                    } else {
                        router.say(t("Не удалось отменить импорт"))
                    }
                }
            } message: { request in
                Text(verbatim: message(request))
            }
    }

    private func message(_ request: ImportUndo) -> String {
        var lines = [request.playlist.name]
        if request.deletePlaylist {
            lines.append(t("Треки останутся в Любимых и сервисах — удалится только список"))
        } else {
            lines.append(t("Из плейлиста исчезнут только песни из этого импорта."))
            let conflicts = request.conflicts
            if !conflicts.isEmpty {
                lines.append(t("В плейлисте есть ручные правки"))
                lines += conflicts.prefix(3).map { "«\($0.title)»" }
                if conflicts.count > 3 { lines.append(t("и ещё {count}", ["count": String(conflicts.count - 3)])) }
            }
        }
        return lines.joined(separator: "\n")
    }
}

extension View {
    func confirmImportUndo(_ plan: Binding<ImportUndo?>, applied: @escaping @MainActor (ImportUndo) -> Void) -> some View {
        modifier(ConfirmImportUndo(plan: plan, applied: applied))
    }
}
