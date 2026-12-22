import SwiftUI
import UniformTypeIdentifiers
import UIKit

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
    @State private var fileIntent: SettingsProfileInbox.Intent?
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
            SystemButtonRow(icon: .arrowDown, title: t("Открыть файл настроек")) {
                fileIntent = SettingsProfileInbox.shared.begin()
                pickedFile = nil
                importing = true
            }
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
        defer { pickedFile = nil; fileIntent = nil }
        guard let url = pickedFile, let fileIntent else { return }
        SettingsProfileInbox.shared.read(url, for: fileIntent, router: router)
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
        let pending = enabled ? inbox.review.flatMap { inbox.current($0.intent) ? $0 : nil } : nil
        return content.sheet(item: Binding(get: { pending }, set: { request in
            // A delayed dismissal must not discard a newer link.
            if let pending, inbox.review?.id == pending.id { inbox.review = request }
        })) { request in
            SettingsProfileReviewSheet(request: request)
        }
        .onChange(of: inbox.owner) { _, _ in inbox.clearIfStale() }
    }
}

extension View {
    /// Keep a link pending while another Sonar sheet owns this presenter.
    @MainActor
    func settingsProfileReview(enabled: Bool) -> some View {
        modifier(SettingsProfileReview(enabled: enabled))
    }
}
