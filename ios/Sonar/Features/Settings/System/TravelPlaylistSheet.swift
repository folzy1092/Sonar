import SwiftUI

struct TravelRequest: Identifiable {
    let id = UUID()
    let owner: RemoteLibraryScope
    let mix: [Track]?
}

/// Выбор плейлистов не запускает Sonar Mix, поиск текстов и загрузку обложек.
struct TravelPlaylistSheet: View {
    let request: TravelRequest
    @Environment(\.dismiss) private var dismiss
    @Environment(SettingsStore.self) private var settings
    @Environment(Router.self) private var router
    @State private var selected: Set<String> = []
    @State private var preview: TravelPlan?
    @State private var checking: Task<Void, Never>?
    @State private var revision = 0

    private struct Input: Equatable, Sendable {
        let source: TravelPlan.Source
        let quality: String
        let revision: Int
    }

    private var playlists: [SonarPlaylist] { PlaylistStore.shared.playlists }

    private var input: Input {
        Input(source: request.mix.map(TravelPlan.Source.mix) ?? .select(playlists, ids: selected),
              quality: settings.string("audio.quality"), revision: revision)
    }

    var body: some View {
        let current = input
        VStack(alignment: .leading, spacing: 14) {
            HStack {
                Text(request.mix == nil ? t("Выбрать плейлисты") : t("Набор в дорогу"))
                    .sonarFont(.sub, weight: .bold)
                    .foregroundStyle(Theme.text)
                Spacer()
                Button(t("Отмена")) { checking?.cancel(); dismiss() }
                    .foregroundStyle(Theme.accent)
                    .buttonStyle(PressableStyle(scale: 0.98))
                    .frame(minHeight: 44)
            }
            ScrollView {
                if let mix = request.mix {
                    LazyVStack(alignment: .leading, spacing: 12) {
                        ForEach(mix) { track in
                            Text(track.title + " · " + track.artist).sonarFont(.body).foregroundStyle(Theme.text)
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                } else if playlists.isEmpty {
                    Text(t("Пока пусто")).sonarFont(.body).foregroundStyle(Theme.textSecondary)
                } else {
                    LazyVStack(spacing: 0) {
                        ForEach(playlists) { list in
                            if list.id != playlists.first?.id { RowDivider() }
                            SystemToggle(icon: .music, title: list.name,
                                         subtitle: tracksCount(list.tracks.count), isOn: choice(list.id))
                        }
                    }
                    .background(Theme.card, in: RoundedRectangle(cornerRadius: Theme.cardRadius, style: .continuous))
                    .disabled(checking != nil)
                }
            }
            if let preview, current.source == preview.source, current.quality == preview.quality {
                summary(preview)
            } else if request.mix != nil || !selected.isEmpty {
                ProgressView().frame(maxWidth: .infinity, minHeight: 52)
            }
        }
        .padding(.horizontal, Theme.gutter)
        .padding(.vertical, 18)
        .task(id: current) { await estimate(current) }
        .onDisappear { checking?.cancel() }
        .onChange(of: RemoteLibraryScope.ownerKey) { dismiss() }
    }

    private func choice(_ id: String) -> Binding<Bool> {
        Binding(get: { selected.contains(id) }, set: { enabled in
            if enabled { selected.insert(id) } else { selected.remove(id) }
        })
    }

    @ViewBuilder private func summary(_ plan: TravelPlan) -> some View {
        let batch = plan.batch
        if batch.tracks.isEmpty {
            Text(t("Всё подходящее уже скачано")).sonarFont(.small).foregroundStyle(Theme.textSecondary)
        } else {
            let offline = OfflineMode.shared.isOn
            let enabled = !offline && batch.fits && checking == nil
            VStack(alignment: .leading, spacing: 4) {
                Text(t("Оценка загрузки")).sonarFont(.body, weight: .semibold).foregroundStyle(Theme.text)
                Text(batch.fits ? batch.summary : t("Не хватит места: {n}", ["n": batch.summary]))
                    .foregroundStyle(batch.fits ? Theme.textSecondary : Theme.danger)
                Text(t("Не хватает обложек: {covers}. Текстов: {lyrics}",
                       ["covers": String(plan.missingCovers), "lyrics": String(plan.missingLyrics)]))
                    .foregroundStyle(Theme.textSecondary)
                if offline { Text(t("Нет доступа к сети: включён офлайн-режим")).foregroundStyle(Theme.textSecondary) }
            }
            .sonarFont(.small)
            AccentCapsuleButton(icon: .download, title: t("Скачать")) { confirm(plan) }
                .disabled(!enabled)
                .opacity(enabled ? 1 : 0.5)
        }
    }

    private func estimate(_ current: Input) async {
        preview = nil
        guard request.owner.isCurrent() else { dismiss(); return }
        guard request.mix != nil || !selected.isEmpty else { return }
        let files = DownloadStore.shared.fileSnapshot
        let scan = Task.detached(priority: .utility) {
            let cache = LyricsCache()
            let pinned = LyricsCache(directory: files.directory.appendingPathComponent("lyrics", isDirectory: true))
            return try? TravelPlan.estimate(source: current.source, files: files, quality: current.quality) { ref in
                let lyrics = pinned.snapshot(ref) ?? cache.snapshot(ref)
                return lyrics?.lines.contains { !$0.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty } == true
            }
        }
        let result = await withTaskCancellationHandler { await scan.value } onCancel: { scan.cancel() }
        guard !Task.isCancelled, current == input else { return }
        guard request.owner.isCurrent() else { dismiss(); return }
        preview = result
    }

    private func confirm(_ plan: TravelPlan) {
        guard checking == nil, !OfflineFlag.isOn else { return }
        let current = input
        checking = Task {
            defer { checking = nil }
            let downloads = DownloadStore.shared
            let files = downloads.fileSnapshot
            let pending = await Task.detached(priority: .utility) {
                plan.confirmed(source: current.source, quality: current.quality, files: files)
            }.value
            guard !Task.isCancelled, current == input, !OfflineFlag.isOn else { return }
            guard request.owner.isCurrent() else { dismiss(); return }
            guard let pending, !pending.isEmpty else { revision += 1; return }
            for track in pending { downloads.download(track) }
            dismiss()
            Haptics.success()
            router.say(t("Качаю {n}, примерно {h} ч музыки",
                         ["n": tracksCount(pending.count), "h": TravelSet.hoursText(TravelSet.hoursOf(pending))]))
        }
    }
}
