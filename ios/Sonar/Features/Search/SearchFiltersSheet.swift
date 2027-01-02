import SwiftUI

extension SearchView.Kind {
    var stored: String {
        switch self {
        case .all: "all"
        case .tracks: "tracks"
        case .albums: "albums"
        case .artists: "artists"
        case .playlists: "playlists"
        }
    }
}

extension SearchFilters.Tone {
    @MainActor var label: String {
        switch self {
        case .any: t("Любая тональность")
        case .unanalyzed: t("Без анализа")
        case let .key(key): BlendCamelot.name(key)
        }
    }
}

extension SavedSearch {
    @MainActor var detail: String {
        var parts = [SearchView.Source(rawValue: source)?.title ?? t("Любой сервис")]
        if let kind = SearchView.Kind.allCases.first(where: { $0.stored == self.kind }) { parts.append(t(kind.rawValue)) }
        if filters.offline || localOnly { parts.append(t("Доступно офлайн")) }
        if let year = filters.year { parts.append(String(year)) }
        for (bounds, title) in [(filters.duration, t("Длительность, с")), (filters.bpm, "BPM")] where bounds.active {
            let low = bounds.lower.map(String.init) ?? "…"
            let high = bounds.upper.map(String.init) ?? "…"
            parts.append("\(title) \(low)–\(high)")
        }
        if filters.tone != .any { parts.append(filters.tone.label) }
        return parts.joined(separator: " · ")
    }
}

/// Панель работает с копией. Жест закрытия и «Назад» не меняют выдачу.
struct SearchFiltersSheet: View {
    @State var filters: SearchFilters
    @State var source: String
    let localOnly: Bool
    let canSave: Bool
    var allowedSources: [String]? = nil
    let apply: @MainActor (SearchFilters, String, Bool) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var spotify = false

    private var choices: [String] {
        if let allowedSources { return allowedSources }
        var options = Service.allCases.map(\.rawValue)
        if localOnly || spotify || source == "spotify" { options.append("spotify") }
        return localOnly ? ["any"] + options : options
    }

    var body: some View {
        SystemScreen(title: t("Фильтры поиска")) {
            SystemSection(footer: t("Фильтры применяются к найденным трекам.")) {
                if allowedSources != nil && choices.count <= 1 && (choices.isEmpty || choices.first == source) {
                    SystemRow(title: t("Источник"), value: SearchView.Source(rawValue: source)?.title ?? t("Любой сервис"))
                } else {
                    Menu {
                        ForEach(choices, id: \.self) { value in
                            Button(SearchView.Source(rawValue: value)?.title ?? t("Любой сервис")) { source = value }
                        }
                    } label: {
                        SystemRow(title: t("Источник"), value: SearchView.Source(rawValue: source)?.title ?? t("Любой сервис"), chevron: true)
                    }
                }
                if !localOnly {
                    RowDivider()
                    SystemToggle(icon: .download, title: t("Доступно офлайн"), isOn: $filters.offline)
                }
                RowDivider()
                number(t("Год выпуска"), $filters.year, length: 4)
                if let year = filters.year, year < 1000 {
                    Text("1000–9999").sonarFont(.meta).foregroundStyle(Theme.textSecondary).padding(.bottom, 8)
                }
            }
            range(t("Длительность, с"), $filters.duration)
            range("BPM", $filters.bpm)
                .disabled(filters.tone == .unanalyzed)
                .opacity(filters.tone == .unanalyzed ? 0.5 : 1)
            SystemSection {
                Menu {
                    Button(t("Любая тональность")) { filters.tone = .any }
                    Button(t("Без анализа")) { filters.tone = .unanalyzed; filters.bpm = .init() }
                    ForEach(0..<24, id: \.self) { key in
                        Button(BlendCamelot.name(key)) { filters.tone = .key(key) }
                    }
                } label: {
                    SystemRow(title: t("Тональность"), value: filters.tone.label, chevron: true)
                }
            }
            SystemSection {
                if canSave {
                    SystemButtonRow(icon: .search, title: t("Сохранить поиск"), enabled: filters.valid) { commit(save: true) }
                    RowDivider()
                }
                SystemButtonRow(icon: .close, title: t("Сбросить фильтры")) {
                    filters = SearchFilters()
                    if localOnly { source = "any" }
                }
            }
            if !VisualBeta.enabled { applyButton }
        }
        .safeAreaInset(edge: .bottom, spacing: 0) {
            if VisualBeta.enabled {
                applyButton
                    .padding(.horizontal, Sp.gutter)
                    .padding(.vertical, Sp.s2)
                    .background(.regularMaterial)
            }
        }
        .task {
            if !localOnly { spotify = await SpotifyCore.shared.account != nil }
        }
    }

    private var applyButton: some View {
        AccentCapsuleButton(icon: .check, title: t("Готово")) { commit(save: false) }
            .disabled(!filters.valid)
            .opacity(filters.valid ? 1 : 0.5)
    }

    private func commit(save: Bool) {
        guard filters.valid else { return }
        apply(filters, source, save)
        dismiss()
    }

    private func range(_ title: String, _ value: Binding<SearchFilters.Bounds>) -> some View {
        SystemSection(title: title, footer: value.wrappedValue.valid ? nil : t("Начало диапазона больше конца")) {
            number(t("От"), value.lower)
            RowDivider()
            number(t("До"), value.upper)
        }
    }

    private func number(_ label: String, _ value: Binding<Int?>, length: Int = 6) -> some View {
        HStack(spacing: 12) {
            Text(label).sonarFont(.body).foregroundStyle(Theme.text)
            Spacer(minLength: 4)
            TextField("—", text: Binding(
                get: { value.wrappedValue.map(String.init) ?? "" },
                set: { value.wrappedValue = Int($0.filter { $0.isASCII && $0.isNumber }.prefix(length)) }
            ))
            .keyboardType(.numberPad)
            .sonarFont(.body, mono: true)
            .multilineTextAlignment(.trailing)
            .foregroundStyle(Theme.text)
            .frame(minWidth: 84, minHeight: 48)
            .accessibilityLabel(label)
        }
        .padding(.horizontal, 14)
    }
}
