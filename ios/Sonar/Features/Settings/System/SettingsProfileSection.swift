import SwiftUI
import UniformTypeIdentifiers
import UIKit

private struct SettingsProfileDocument: FileDocument {
    static let type = UTType(exportedAs: SettingsProfile.typeIdentifier, conformingTo: .plainText)
    static var readableContentTypes: [UTType] { [type] }

    let data: Data

    @MainActor init(_ store: SettingsStore, portable: Bool = false) throws {
        data = try portable ? SettingsFileV3.export(store) : SettingsFileV2.export(store)
    }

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
        SystemSection(title: t("Профиль настроек"), footer: t("Ссылка переносит только несколько настроек, не полный профиль.") + " " + t("Профиль не содержит паролей, аккаунтов или музыки.")) {
            SystemButtonRow(icon: .link, title: t("Скопировать ссылку на настройки")) {
                UIPasteboard.general.string = SettingsProfile.snapshot(settings).link
                router.say(t("Ссылка скопирована"))
            }
            RowDivider()
            SystemButtonRow(icon: .arrowUp, title: t("Сохранить профиль в файл")) {
                guard let saved = try? SettingsProfileDocument(settings) else { router.say(t("Не удалось сохранить настройки")); return }
                document = saved
                exporting = true
            }
            RowDivider()
            SystemButtonRow(icon: .transfer, title: t("На другие устройства")) {
                guard let saved = try? SettingsProfileDocument(settings, portable: true) else {
                    router.say(t("Не удалось сохранить настройки"))
                    return
                }
                document = saved
                exporting = true
            }
            RowDivider()
            SystemButtonRow(icon: .arrowDown, title: t("Открыть файл настроек")) {
                fileIntent = SettingsProfileInbox.shared.begin()
                pickedFile = nil
                importing = true
            }
            if settings.canUndoPortable {
                RowDivider()
                SystemButtonRow(icon: .back, title: t("Отменить применение профиля")) {
                    settings.undoPortable()
                    PlaybackEngine.shared.refreshProfileMode()
                }
            }
            if settings.hasLocalProfile {
                RowDivider()
                SystemButtonRow(icon: .refresh, title: t("Использовать настройки аккаунта")) {
                    settings.clearProfile()
                    PlaybackEngine.shared.refreshProfileMode()
                }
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

    private static let titles = [
        "appearance.custom_styles": "Свои стили", "appearance.font": "Шрифт",
        "appearance.font_display": "Шрифт заголовков", "appearance.title_style": "Стиль заголовков",
        "appearance.icon_stroke": "Толщина иконок", "appearance.anim_track": "Смена трека",
        "appearance.anim_like": "Анимация лайка", "appearance.anim_nav": "Анимация вкладок",
        "appearance.progress_look": "Индикатор прогресса", "appearance.loading": "Загрузка",
        "appearance.animations": "Анимации",
        "appearance.background": "Фон приложения",
        "appearance.bg_blur": "Размытие",
        "appearance.bg_dim": "Затемнение",
        "appearance.corner_radius": "Скругления",
        "appearance.cover_shape": "Форма обложки",
        "appearance.cover_strength": "Сила цвета обложки",
        "appearance.cover_theme": "Под трек",
        "appearance.glass": "player-surface::Материал интерфейса и плеера",
        "appearance.glass_type": "Тип стекла",
        "appearance.mini_background": "Фон мини-плеера",
        "appearance.mode": "Тема",
        "appearance.opacity": "Непрозрачность",
        "appearance.preset": "Цветовая тема",
        "appearance.progress_indicator": "Индикатор прогресса",
        "appearance.style": "Стиль",
        "appearance.surface": "Поверхности",
        "appearance.tab_style": "Стиль вкладок",
        "appearance.tint": "Подкраска интерфейса",
        "audio.blend": "Сведение",
        "audio.blend_cut": "Можно срезать",
        "audio.blend_key": "Подгонять тональность",
        "audio.blend_length": "Длина перехода",
        "audio.blend_start_before": "До конца трека",
        "audio.blend_tempo": "Допуск темпа",
        "audio.blend_timing": "Момент перехода",
        "audio.blend_type": "Вид сведения",
        "audio.crossfade": "Кроссфейд",
        "audio.eq": "Эквалайзер",
        "audio.eq_enabled": "Эквалайзер включён",
        "audio.eq_presets": "Свои пресеты эквалайзера",
        "audio.gapless": "Бесшовное воспроизведение",
        "audio.normalize": "Нормализация громкости",
        "audio.on_interruption": "При прерывании",
        "audio.quality": "Качество звука",
        "audio.space": "Пространственный звук",
        "audio.yt_quality": "Качество YouTube Music",
        "general.add_position": "Добавление",
        "general.haptics": "Тактильный отклик",
        "general.restore": "Продолжить с прошлого раза",
        "general.similar_autoplay": "Продолжать очередь",
        "lyrics.animation": "Анимация текста",
        "lyrics.mode": "Текст по строкам или словам",
        "lyrics.reupload_display": "Названия перезаливов",
        "lyrics.size": "Размер текста",
        "lyrics.style": "Стиль текста",
        "player.artist_avatars": "Фото артистов",
        "player.background": "Фон плеера",
        "player.pitch": "Тон",
        "player.pitch_linked": "Связь тона со скоростью",
        "player.play_button": "Кнопка воспроизведения",
        "player.reverb": "Реверберация",
        "player.sleep_button": "Кнопка таймера",
        "player.slider": "Вид ползунка",
        "player.style": "Вид плеера",
        "player.surface_material": "Материал плеера",
        "player.surface_opacity": "Непрозрачность",
        "player.title_align": "Заголовок",
        "player.wave_why": "Почему этот трек",
        "queue.add_following": "Добавлять следующие",
        "queue.preview": "Предпросмотр очереди",
        "queue.view": "Вид очереди",
        "tabs.adapt": "Подстраивать вкладки",
        "tabs.collapse": "Сворачивать вкладки",
        "wave.discovery": "Новые исполнители",
        "wave.genre": "Жанр",
        "wave.mode": "Настроение Mix",
        "wave.track_language": "Язык треков",
    ]

    private func label(_ key: String) -> String {
        if let title = Self.titles[key] { return t(title) }
        for context in GestureContext.allCases {
            for direction in SwipeDirection.allCases where key == Gestures.key(context, direction) {
                return t(context.title) + " · " + t(direction.title)
            }
        }
        for tap in CoverTap.allCases where key == Gestures.key(tap) { return t(tap.title) }
        return key
    }

    private func display(_ key: String, _ value: SettingValue) -> String {
        if request.profile.portable?.retained[key] != nil {
            switch value {
            case let .string(raw): return raw
            case let .int(number): return String(number)
            case let .bool(on): return t(on ? "Включено" : "Выключено")
            case .double: return "—"
            }
        }
        switch value {
        case .bool(let on):
            if key == LookKey.glass { return t(on ? "player-surface::Стекло" : "player-surface::Матовый") }
            return t(on ? "Включено" : "Выключено")
        case .int(let n): return key == LookKey.opacity ? "\(PlayerSurfacePreferences.clampOpacity(Double(n)))%" : key.hasSuffix("opacity") ? "\(n)%" : String(n)
        case .double(let n): return key == LookKey.opacity ? "\(PlayerSurfacePreferences.clampOpacity(n))%" : n.formatted()
        case .string(let raw):
            if key == CustomStyles.key {
                let names = CustomStyles.decode(raw).map(\.name)
                return names.isEmpty ? "—" : names.joined(separator: ", ")
            }
            if key == LookKey.style, let preset = StylePreset.named(raw) { return t(preset.title) }
            if key == LookKey.surface, let surface = Surface(rawValue: raw) { return t(surface.title) }
            if key == LookKey.style, case let .string(styles) = request.profile.local?[CustomStyles.key],
               let selected = CustomStyles.named(raw, in: CustomStyles.decode(styles)) { return selected.name }
            if key == EqualizerUserPresets.key {
                let names = EqualizerUserPresets.parse(raw).map(\.name)
                return names.isEmpty ? "—" : names.joined(separator: ", ")
            }
            if key.hasPrefix("gestures."), let action = GestureAction(rawValue: raw) { return t(action.title) }
            if let field = SettingsProfile.Field.allCases.first(where: { $0.key == key }) { return t(field.display(raw)) }
            switch raw {
            case "glass": return t("Стекло")
            case "matte": return t("Матовый")
            case "light": return t("Светлая")
            case "dark": return t("Тёмная")
            default: return raw.isEmpty ? "—" : raw
            }
        }
    }

    var body: some View {
        NavigationStack {
            List {
                if !request.profile.updates.isEmpty {
                    Section {
                        if let local = request.profile.local {
                            ForEach(SettingsFileV2.previewKeys(local), id: \.self) { key in
                                if let value = local[key] {
                                    LabeledContent(label(key), value: display(key, value))
                                        .fixedSize(horizontal: false, vertical: true)
                                }
                            }
                        }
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
                }
                if let extra = request.profile.portable?.retained, !extra.isEmpty {
                    Section {
                        ForEach(extra.keys.sorted(), id: \.self) { key in
                            if let value = extra[key] {
                                LabeledContent(key, value: display(key, value))
                                    .fixedSize(horizontal: false, vertical: true)
                            }
                        }
                    } header: {
                        Text(t("Сохранится для других устройств"))
                    }
                }
                Section {
                    if request.profile.local == nil && AccountStore.shared.signedIn {
                        Text(t("Общие настройки могут измениться и на других устройствах, если включена синхронизация."))
                            .font(.footnote)
                    }
                    Button(t("Сохранить профиль в файл")) {
                        guard let saved = try? SettingsProfileDocument(settings) else { exportFailed = true; return }
                        document = saved
                        exporting = true
                    }
                    Button(t("Применить настройки"), role: .destructive) {
                        if SettingsProfileInbox.shared.apply(request, to: settings) {
                            router.say(t("Настройки применены"))
                        } else { router.say(t("Профиль повреждён или предназначен для другой платформы")) }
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
