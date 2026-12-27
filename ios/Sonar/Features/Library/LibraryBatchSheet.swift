import SwiftUI

struct LibraryBatchSheet: View {
    struct Request: Identifiable {
        let id = UUID()
        let owner: ListeningSession
        let tracks: [Track]
        let excluded: Int
        var repair = false
        let current: @MainActor () -> Bool
    }

    enum Mode: String, CaseIterable {
        case add = "Добавить тег", remove = "Снять тег", source = "Играть из"
        case save = "Скачать", drop = "Удалить скачанное"
    }

    let request: Request
    @Environment(\.dismiss) private var dismiss
    @Environment(LibraryStore.self) private var library
    @Environment(OfflineMode.self) private var offline
    @State private var mode = Mode.add
    @State private var tag = TrackMoods.keys[0]
    @State private var service: ServiceID?
    @State private var plan: LibraryBatch?
    @State private var work: Task<Void, Never>?
    @State private var progress = 0
    @State private var confirmRemoval = false
    @State private var stale = false
    private var downloads: DownloadStore { .shared }

    private var action: LibraryBatch.Action {
        if request.repair { return .repair }
        return switch mode {
        case .add, .remove: .tag(tag, add: mode == .add)
        case .source: .source(service)
        case .save: .save
        case .drop: .drop
        }
    }

    private var needsNetwork: Bool {
        request.repair || mode == .save || (mode == .source && service != nil)
    }

    private var title: String {
        switch action {
        case .repair: t("Подобрать другой источник")
        case .tag: t(mode.rawValue) + " · " + TrackMoods.label(tag)
        case .source: t("Играть из: {service}", ["service": name(service)])
        default: t(mode.rawValue)
        }
    }

    var body: some View {
        VStack(spacing: 12) {
            HStack {
                Text(request.repair ? t("Недоступные ссылки: {n}", ["n": String(Set(request.tracks.map(\.ref)).count)])
                                    : t("Изменить выбранные треки")).font(.title2.weight(.semibold))
                Spacer()
                CircleButton(icon: .close, size: 44, iconSize: 20, label: t("Закрыть")) {
                    work?.cancel()
                    dismiss()
                }
            }
            .padding(.top, 14)
            if request.owner == .current {
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 14) {
                        caption(tracksCount(request.tracks.count) + " · " + t("Повторы одной записи изменятся вместе."))
                        if request.excluded > 0 {
                            caption(t("За лимитом этого плейлиста") + " · " + tracksCount(request.excluded))
                        }
                        if stale { caption(t("Данные изменились. Проверь список ещё раз.")) }
                        if offline.isOn && needsNetwork { caption(t("Офлайн")) }
                        if request.repair { caption(t("Ссылка останется прежней. Проверим новый источник при воспроизведении.")) }
                        if let plan {
                            Text(title).font(.headline)
                            ForEach(plan.rows) { row in
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(row.track.title + (row.count > 1 ? " × \(row.count)" : ""))
                                    caption(row.track.artist + " · " + status(row))
                                }
                            }
                        } else if !request.repair { options.disabled(work != nil) }
                    }
                }
                controls
            }
        }
        .foregroundStyle(Theme.text).padding(.horizontal, Theme.gutter)
        .onChange(of: ListeningSession.current, initial: true) { _, session in
            if session != request.owner { work?.cancel(); dismiss() }
        }
        .onChange(of: Set(downloads.progress.keys)) { _, _ in refresh() }
        .onDisappear { work?.cancel() }
        .confirmationDialog(t("Удалить скачанное"), isPresented: $confirmRemoval, titleVisibility: .visible) {
            Button(t("Удалить"), role: .destructive) { run(applying: true) }
            Button(t("Отмена"), role: .cancel) {}
        } message: { Text(t("Без сети эти треки могут стать недоступны.")) }
    }

    private func caption(_ text: String) -> some View {
        Text(text).font(.subheadline).foregroundStyle(Theme.textSecondary)
    }

    private func name(_ service: ServiceID?) -> String {
        service.map { t(ServiceRegistry.info($0).name) } ?? t("Авто")
    }

    @ViewBuilder private var options: some View {
        Text(t("Изменить")).font(.headline)
        Menu {
            ForEach(Mode.allCases, id: \.self) { option in Button(t(option.rawValue)) { mode = option } }
        } label: { SmartChip(text: t(mode.rawValue), wide: true) }
        if mode == .add || mode == .remove {
            Text(t("Настроение трека")).font(.headline)
            Menu {
                ForEach(TrackMoods.keys, id: \.self) { key in Button(TrackMoods.label(key)) { tag = key } }
            } label: { SmartChip(text: TrackMoods.label(tag), wide: true) }
        } else if mode == .source {
            Text(t("Источник")).font(.headline)
            Menu {
                Button(t("Авто")) { service = nil }
                ForEach(FallbackPlan.defaultOrder, id: \.self) { id in Button(name(id)) { service = id } }
            } label: { SmartChip(text: name(service), wide: true) }
        }
    }

    @ViewBuilder private var controls: some View {
        if work != nil {
            ProgressView()
            Text(t("Проверяю…") + (progress > 0 ? " \(progress)" : ""))
        } else if stale {
            SecondaryButton(title: t("Закрыть")) { dismiss() }
        } else if let plan {
            let ready = plan.rows.filter { $0.state == .ready }.count
            let done = plan.rows.filter { $0.state == .done }.count
            let failed = plan.rows.filter { $0.state.retryable }.count
            if done + failed > 0 {
                caption(t("Готово: {done} · Ошибок: {failed}", ["done": String(done), "failed": String(failed)]))
            }
            if !request.repair {
                Button(t("Изменить")) { self.plan = nil }.frame(minHeight: 44).foregroundStyle(Theme.accent)
            }
            if ready > 0 {
                caption(t("К изменению: {n}", ["n": String(ready)]))
                PrimaryButton(title: mode == .drop ? t("Удалить скачанное") : t("Сохранить"), enabled: !(needsNetwork && offline.isOn)) {
                    if mode == .drop { confirmRemoval = true } else { run(applying: true) }
                }
            } else if failed > 0 {
                PrimaryButton(title: t("Повторить ошибки"), enabled: !(needsNetwork && offline.isOn)) { run(retry: true) }
            }
        } else {
            PrimaryButton(title: request.repair ? title : t("Проверить"), enabled: !(needsNetwork && offline.isOn)) { run() }
        }
    }

    private func status(_ row: LibraryBatch.Row) -> String {
        if case let .pin(old) = row.before, case let .pin(new) = row.after, row.state == .ready || row.state == .done {
            return name(old) + " → " + name(new) + (row.state == .done ? " · " + t("Готово") : "")
        }
        return switch row.state {
        case .pending: t("Проверяю…")
        case .ready: title
        case .same: t("Без изменений")
        case .done: t("Готово")
        case .queued: t("В очереди")
        case .missing: t("Нет подходящей записи")
        case .changed: t("Данные изменились. Проверь список ещё раз.")
        case .failed: t("Не удалось сохранить изменения на этом устройстве")
        }
    }

    private func facts(_ track: Track) -> LibraryBatch.Facts {
        let url = mode == .save || mode == .drop ? downloads.localURL(track.ref) : nil
        return .init(moods: library.moods(for: track.ref), pinned: library.source(for: track.ref),
              downloaded: url != nil, stamp: url.flatMap { AudioFileStamp(path: $0.path) },
              queued: downloads.isQueued(track.ref), online: !offline.isOn)
    }

    private func refresh() {
        guard request.owner == .current, plan?.rows.contains(where: { $0.state == .queued }) == true else { return }
        plan?.refreshQueued { ref in
            if downloads.localURL(ref) != nil { return .done }
            return downloads.isQueued(ref) ? .queued : .failed
        }
    }

    private func save(_ row: LibraryBatch.Row, _ adding: Bool) -> LibraryBatch.State {
        if adding {
            downloads.download(row.track)
            if downloads.isQueued(row.id) { return .queued }
            return downloads.localURL(row.id) != nil ? .done : .failed
        }
        guard let stamp = row.stamp, let file = downloads.localURL(row.id),
              AudioFileStamp(path: file.path) == stamp else { return .changed }
        return downloads.removeVerified(row.id, stamp: stamp) ? .done : .failed
    }

    private func run(applying: Bool = false, retry: Bool = false) {
        guard work == nil, !stale, request.owner == .current else { return }
        let base = plan ?? LibraryBatch(request.tracks)
        let action = action
        progress = 0
        work = Task { @MainActor in
            defer { work = nil }
            let current = { request.owner == ListeningSession.current && request.current() }
            guard var result = await base.checked(action, applying: applying, retry: retry, current: current,
                                                   facts: facts, lookup: { await MusicCore.shared.playSources(for: $0) },
                                                   progress: { progress = $0 }),
                  !Task.isCancelled, current() else {
                if !Task.isCancelled { stale = true }
                return
            }
            if applying { result.commit(current: current, preferences: library.applyBatch, downloads: save) }
            plan = result
            refresh()
        }
    }
}
