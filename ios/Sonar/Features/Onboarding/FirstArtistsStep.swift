import SwiftUI

struct FirstArtistsStep: View {
    let source: ServiceID
    let generation: Int
    private var store: FirstArtistsStore { .shared }
    @State private var liked: [StarterArtistOption] = []
    @State private var results: [StarterArtistOption] = []
    @State private var chosen: [StarterArtistOption] = []
    @State private var query = ""
    @State private var searching = false
    @State private var searchFailed = false

    private var trimmed: String { String(query.trimmingCharacters(in: .whitespacesAndNewlines).prefix(100)) }
    private var rows: [StarterArtistOption] {
        let ids = Set(chosen.map(\.id))
        return (trimmed.isEmpty ? liked : results).filter { !ids.contains($0.id) }
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                VStack(spacing: 8) {
                    Text(t("Кого ты слушаешь?")).sonarFont(.h2, weight: .semibold).accessibilityAddTraits(.isHeader)
                    Text(t("Выбери одного или двух исполнителей. С них начнутся твои рекомендации в Sonar Mix."))
                        .sonarFont(.body).foregroundStyle(Theme.textSecondary)
                }
                .multilineTextAlignment(.center)
                .frame(maxWidth: .infinity)

                TextField(t("Поиск исполнителя"), text: $query)
                    .padding(12)
                    .background(Theme.raised, in: RoundedRectangle(cornerRadius: 12))
                    .textInputAutocapitalization(.never).autocorrectionDisabled()

                ForEach(chosen) { item in artist(item, selected: true) }
                if chosen.count == 2 {
                    note("Чтобы выбрать другого, сними одну отметку.")
                }
                if !rows.isEmpty {
                    let title = trimmed.isEmpty ? t("Из твоих лайков в {service}", ["service": t(ServiceRegistry.info(source).name)])
                        : t("Результаты поиска")
                    Text(title).sonarFont(.body, weight: .semibold).accessibilityAddTraits(.isHeader)
                    VStack(spacing: 4) {
                        ForEach(rows) { item in artist(item, selected: false) }
                    }
                } else if !trimmed.isEmpty {
                    note(searching ? "Поиск…" : searchFailed ? "Не получилось найти исполнителей. Попробуй ещё раз." : "Исполнителей не нашли.")
                }
                if store.failed { note("Не удалось сохранить выбор. Попробуй ещё раз.") }
            }
            .padding(.horizontal, 22)
            .padding(.vertical, 16)
            .frame(maxWidth: 560)
            .frame(maxWidth: .infinity)
        }
        .scrollDismissesKeyboard(.interactively)
        .safeAreaInset(edge: .bottom, spacing: 0) {
            HStack(spacing: 10) {
                Button {
                    Task { await store.submit(chosen, expected: generation) }
                } label: {
                    Text(t("Продолжить")).sonarFont(.body, weight: .semibold).frame(maxWidth: .infinity, minHeight: 46)
                }
                .buttonStyle(.borderedProminent).tint(Theme.accent)
                .disabled(chosen.isEmpty || store.saving)
                Button {
                    Task { await store.submit([]) }
                } label: {
                    Text(t("Пропустить")).sonarFont(.body).frame(maxWidth: .infinity, minHeight: 46)
                }
                .buttonStyle(.plain)
                .disabled(store.saving)
            }
            .padding(.horizontal, 24)
            .padding(.vertical, 8)
            .frame(maxWidth: 560)
            .frame(maxWidth: .infinity)
            .background(Theme.background)
        }
        .task(id: source) {
            let input = (try? await MusicCore.shared.starterLikes(source)) ?? []
            if !Task.isCancelled { liked = StarterArtistCatalog.liked(input, source: source) }
        }
        .task(id: trimmed) {
            let text = trimmed
            results = []
            searchFailed = false
            searching = !text.isEmpty
            guard !text.isEmpty else { return }
            do {
                try await Task.sleep(for: .milliseconds(250))
                let matches = try await StarterArtistCatalog.search(text, source: source)
                guard !Task.isCancelled, text == trimmed else { return }
                results = matches
                searching = false
            } catch {
                guard !Task.isCancelled, text == trimmed else { return }
                searchFailed = true
                searching = false
            }
        }
    }

    private func note(_ text: String) -> some View {
        Text(t(text)).sonarFont(.small).foregroundStyle(Theme.textSecondary)
    }

    private func artist(_ option: StarterArtistOption, selected: Bool) -> some View {
        Button {
            if let index = chosen.firstIndex(where: { $0.id == option.id }) { chosen.remove(at: index) }
            else if chosen.count < 2 { chosen.append(option) }
        } label: {
            HStack(spacing: 12) {
                CoverImage(url: option.avatar, cornerRadius: 18).frame(width: 36, height: 36)
                VStack(alignment: .leading, spacing: 3) {
                    Text(option.artist.name).sonarFont(.body, weight: .medium).lineLimit(1)
                    if !option.example.isEmpty {
                        Text(option.example).sonarFont(.meta).foregroundStyle(Theme.textSecondary).lineLimit(1)
                    }
                }
                Spacer()
                if selected { Image(systemName: "checkmark").foregroundStyle(Theme.accent) }
            }
            .padding(8)
            .foregroundStyle(Theme.text)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(selected ? .isSelected : [])
        .disabled(store.saving)
    }
}
