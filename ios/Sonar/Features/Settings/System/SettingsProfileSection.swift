import SwiftUI
import UniformTypeIdentifiers
import UIKit

@MainActor
@Observable
final class SettingsProfileInbox {
    struct Review: Identifiable {
        let id = UUID()
        let profile: SettingsProfile
        let owner: String?
    }

    static let shared = SettingsProfileInbox()
    var review: Review?
    private var generation = UUID()

    private var owner: String? { AccountStore.shared.user?.id }

    func clear() {
        generation = UUID()
        review = nil
    }

    /// Only the settings route is consumed here; other Sonar intents keep their own routing.
    func handle(_ url: URL, router: Router) -> Bool {
        if url.isFileURL, url.pathExtension.lowercased() == SettingsProfile.fileExtension {
            read(url, router: router)
            return true
        }
        guard url.scheme?.lowercased() == "sonar", url.host()?.lowercased() == "settings" else { return false }
        clear()
        if let profile = SettingsProfile(appURL: url) {
            review = Review(profile: profile, owner: owner)
        } else {
            router.say(t("Профиль повреждён или предназначен для другой платформы"))
        }
        return true
    }

    func read(_ url: URL, router: Router) {
        clear()
        let id = generation, account = owner
        Task {
            let profile = await Task.detached(priority: .userInitiated) {
                try? SettingsProfile.readLocal(from: url)
            }.value
            guard id == generation, owner == account else { return }
            if let profile {
                review = Review(profile: profile, owner: account)
            } else {
                router.say(t("Профиль повреждён или предназначен для другой платформы"))
            }
        }
    }

    func apply(_ request: Review, to settings: SettingsStore) -> Bool {
        guard review?.id == request.id, request.owner == owner else { return false }
        settings.apply(request.profile)
        // The player keeps its own current mood; use the normal mood change path after saving all filters.
        if let raw = request.profile.values[.mode] { PlaybackEngine.shared.setWaveMode(WaveMode.stored(raw)) }
        clear()
        return true
    }
}

private struct SettingsProfileDocument: FileDocument {
    static let type = UTType(exportedAs: SettingsProfile.typeIdentifier, conformingTo: .plainText)
    static var readableContentTypes: [UTType] { [type] }

    let data: Data

    init(_ profile: SettingsProfile) { self.data = profile.fileData }

    init(configuration: ReadConfiguration) throws {
        guard let data = configuration.file.regularFileContents, SettingsProfile(file: data) != nil else {
            throw CocoaError(.fileReadCorruptFile)
        }
        self.data = data
    }

    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: data)
    }
}

@MainActor
struct SettingsProfileSection: View {
    @Environment(SettingsStore.self) private var settings
    @Environment(Router.self) private var router
    @State private var importing = false
    @State private var pickedFile: URL?
    @State private var exporting = false
    @State private var document: SettingsProfileDocument?

    var body: some View {
        SystemSection(title: t("Профиль настроек"), footer: t("Профиль не содержит паролей, аккаунтов или музыки.")) {
            SystemButtonRow(icon: .link, title: t("Скопировать ссылку на настройки")) {
                UIPasteboard.general.string = SettingsProfile.snapshot(settings).link
                router.say(t("Ссылка скопирована"))
            }
            RowDivider()
            SystemButtonRow(icon: .arrowUp, title: t("Сохранить профиль в файл")) {
                document = SettingsProfileDocument(.snapshot(settings))
                exporting = true
            }
            RowDivider()
            SystemButtonRow(icon: .arrowDown, title: t("Открыть файл настроек")) { importing = true }
        }
        .fileExporter(isPresented: $exporting, document: document, contentType: SettingsProfileDocument.type,
                      defaultFilename: "Sonar-iPhone") { result in
            if case .failure = result { router.say(t("Не удалось сохранить настройки")) }
        }
        .sheet(isPresented: $importing, onDismiss: readPickedFile) {
            DocumentPicker(types: [SettingsProfileDocument.type]) { result in
                if case let .success(url)? = result { pickedFile = url }
                importing = false
            }
            .ignoresSafeArea()
        }
    }

    private func readPickedFile() {
        guard let url = pickedFile else { return }
        pickedFile = nil
        SettingsProfileInbox.shared.read(url, router: router)
    }
}

@MainActor
struct SettingsProfileReviewSheet: View {
    let request: SettingsProfileInbox.Review
    @Environment(SettingsStore.self) private var settings
    @Environment(Router.self) private var router
    @Environment(\.dismiss) private var dismiss
    @State private var exporting = false
    @State private var document: SettingsProfileDocument?
    @State private var exportFailed = false

    var body: some View {
        NavigationStack {
            List {
                Section {
                    ForEach(SettingsProfile.Field.allCases, id: \.self) { field in
                        if let value = request.profile.values[field] {
                            LabeledContent(t(field.title), value: t(field.display(value)))
                        }
                    }
                } header: {
                    Text("iPhone")
                } footer: {
                    Text(t("Заменятся только перечисленные настройки. Если понадобится вернуть прежние, сначала сохрани свой профиль в файл."))
                }
                Section {
                    if AccountStore.shared.signedIn {
                        Text(t("Общие настройки могут измениться и на других устройствах, если включена синхронизация."))
                            .font(.footnote)
                    }
                    Button(t("Сохранить профиль в файл")) {
                        document = SettingsProfileDocument(.snapshot(settings))
                        exporting = true
                    }
                    Button(t("Применить настройки"), role: .destructive) {
                        if SettingsProfileInbox.shared.apply(request, to: settings) {
                            router.say(t("Настройки применены"))
                        }
                        dismiss()
                    }
                }
            }
            .navigationTitle(t("Применить этот профиль?"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button(t("Отмена")) { dismiss() } } }
        }
        .fileExporter(isPresented: $exporting, document: document, contentType: SettingsProfileDocument.type,
                      defaultFilename: "Sonar-iPhone") { result in
            if case .failure = result { exportFailed = true }
        }
        .alert(t("Не удалось сохранить настройки"), isPresented: $exportFailed) {
            Button(t("Готово"), role: .cancel) {}
        }
    }
}

private extension SettingsProfile.Field {
    var title: String {
        switch self {
        case .mode: "Настроение Mix"
        case .discovery: "Новые исполнители"
        case .language: "Язык треков"
        case .genre: "Жанр"
        case .lyricsSize: "Размер текста"
        case .lyricsMode: "Подсветка текста"
        case .lyricsStyle: "Стиль текста"
        case .animations: "Анимации"
        }
    }

    func display(_ value: String) -> String {
        switch self {
        case .mode: WaveMode.stored(value).title
        case .discovery: value == "low" ? "Свой круг" : value == "high" ? "Открытия" : "Вперемешку"
        case .language: value == "en" ? "Английский" : value == "ru" ? "Русский" : "Любой язык"
        case .genre: value == "rap" ? "Рэп и хип-хоп" : "Любой жанр"
        case .lyricsSize: value
        case .lyricsMode: LyricsMode(rawValue: value)?.title ?? value
        case .lyricsStyle: LyricsTextStyle(rawValue: value)?.title ?? value
        case .animations: value == "on" ? "Включены" : "Выключены"
        }
    }
}

@MainActor
private struct SettingsProfileReview: ViewModifier {
    let enabled: Bool
    @State private var inbox = SettingsProfileInbox.shared

    func body(content: Content) -> some View {
        let pending = enabled ? inbox.review : nil
        return content.sheet(item: Binding(get: { pending }, set: { request in
            // A delayed dismissal must not discard a newer link.
            if let pending, inbox.review?.id == pending.id { inbox.review = request }
        })) { request in
            SettingsProfileReviewSheet(request: request)
        }
    }
}

extension View {
    /// Keep a link pending while another Sonar sheet owns this presenter.
    @MainActor
    func settingsProfileReview(enabled: Bool) -> some View {
        modifier(SettingsProfileReview(enabled: enabled))
    }
}
