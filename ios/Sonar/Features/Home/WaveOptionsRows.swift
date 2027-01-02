import SwiftUI

enum MixOptions {
    static let discovery = "wave.discovery"
    static let language = "wave.track_language"
    static let genre = "wave.genre"
    static let service = "service"
    static let noSourceMatch = "Мало совпадений. Попробуй другой сервис или сбрось фильтры"
    static let noMatch = "Мало совпадений. Попробуй другой язык или жанр"
    static let keys = [discovery, language, genre]

    static func normalize(_ key: String, _ value: String) -> String {
        switch key {
        case discovery: value == "low" || value == "high" ? value : "medium"
        case language: value == "en" || value == "ru" ? value : "any"
        case genre: value == "rap" ? value : "any"
        default: "any"
        }
    }

    @MainActor static func resetFilters(_ store: SettingsStore = .shared) {
        WaveSourceChoice.shared.select(nil)
        store.set(language, .string("any"))
        store.set(genre, .string("any"))
    }
}

// Один язык выбора у настроений и фильтров: спокойный фон и контур только у выбранного.
struct MixChoiceSurface<S: InsettableShape>: ViewModifier {
    let shape: S
    let selected: Bool

    func body(content: Content) -> some View {
        content
            .background(VisualBeta.enabled && selected ? VisualBeta.accent.opacity(0.16) : Theme.raised, in: shape)
            .overlay {
                if selected { shape.strokeBorder(VisualBeta.enabled ? VisualBeta.accent : Theme.text, lineWidth: VisualBeta.enabled ? 1.5 : 2).allowsHitTesting(false) }
            }
            .contentShape(shape)
    }
}

struct WaveOptionsRows: View {
    private let settings = SettingsStore.shared

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(t("Подбор музыки")).font(.headline)
                .fixedSize(horizontal: false, vertical: true)
            row("Сколько нового?", MixOptions.discovery, [("low", "Свой круг"), ("medium", "Вперемешку"), ("high", "Открытия")])
            Text(t(discoveryHint))
                .font(.footnote)
                .foregroundStyle(Theme.textSecondary)
            if PlaybackEngine.shared.isWave, PlaybackEngine.shared.waveShortage {
                Text(t(WaveDiscovery.shortage))
                    .font(.footnote)
                    .foregroundStyle(Theme.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            row("Язык треков", MixOptions.language, [("any", "Любой язык"), ("en", "Английский"), ("ru", "Русский")])
            row("Жанр", MixOptions.genre, [("any", "Любой жанр"), ("rap", "Рэп и хип-хоп")])
            row("Источник", MixOptions.service, [("any", "Любой сервис")] + Service.allCases.map { ($0.rawValue, $0.title) })
            if choice(MixOptions.language) != "any" || choice(MixOptions.genre) != "any" || WaveSourceChoice.shared.service != nil {
                Text(t("Фильтры сработают при следующем подборе."))
                    .font(.footnote)
                    .foregroundStyle(Theme.textSecondary)
                Button(t("Сбросить фильтры")) { MixOptions.resetFilters(settings) }
                    .buttonStyle(PressableStyle(scale: 0.96))
            }
        }
        .padding(.top, 16)
    }

    private func choice(_ key: String) -> String {
        if key == MixOptions.service { return WaveSourceChoice.shared.service?.rawValue ?? "any" }
        return MixOptions.normalize(key, settings.string(key))
    }

    private var discoveryHint: String {
        switch choice(MixOptions.discovery) {
        case "low": "В основном те, кого ты уже слушаешь"
        case "high": "Больше новых имён и смежных жанров"
        default: "Привычные исполнители и немного открытий"
        }
    }

    private func row(_ title: String, _ key: String, _ options: [(String, String)]) -> some View {
        let current = choice(key)
        return VStack(alignment: .leading, spacing: 7) {
            Text(t(title)).font(.subheadline.weight(.semibold))
                .fixedSize(horizontal: false, vertical: true)
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 6) { buttons(key, current, options) }
                    .fixedSize(horizontal: true, vertical: false)
                VStack(alignment: .leading, spacing: 4) { buttons(key, current, options) }
            }
        }
    }

    @ViewBuilder private func buttons(_ key: String, _ current: String, _ options: [(String, String)]) -> some View {
        ForEach(options.indices, id: \.self) { i in
            let (value, label) = options[i]
            let active = current == value
            Button {
                if key == MixOptions.service { WaveSourceChoice.shared.select(Service(rawValue: value)) }
                else { settings.set(key, .string(value)) }
            } label: {
                Text(t(label))
                    .foregroundStyle(Theme.text)
                    .font(.subheadline)
                    .multilineTextAlignment(.leading)
                    // длинный перевод переносится, а не обрезается
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                    .frame(minHeight: 44)
                    .modifier(MixChoiceSurface(shape: Capsule(), selected: active))
            }
            .buttonStyle(PressableStyle(scale: 0.96))
            .accessibilityAddTraits(active ? .isSelected : [])
        }
    }
}
