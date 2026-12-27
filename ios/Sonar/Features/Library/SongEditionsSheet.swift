import SwiftUI

struct SongEditionsSheet: View {
    struct Request: Identifiable {
        let id = UUID()
        let source: DupesSource
        let owner: ListeningSession
    }

    private struct Scan: Equatable {
        let key: DupesSource.Snapshot
        let revision: Int
    }

    let request: Request
    @Environment(\.dismiss) private var dismiss
    @Environment(PlaybackEngine.self) private var engine
    @Environment(OfflineMode.self) private var offline
    @State private var revision = 0
    @State private var result: (Scan, SongEditions)?
    @State private var failed = false

    private var playlist: SonarPlaylist? {
        guard case let .playlist(id) = request.source else { return nil }
        return PlaylistStore.shared.playlist(id)
    }

    private func storage(_ scan: Scan) -> SongEditions.Storage? {
        guard scan.key.session == request.owner,
              let owner = request.owner.owner.directory(in: ListeningOwner.root)?.lastPathComponent else { return nil }
        return SongEditions.Storage(owner: owner, playlist: playlist?.id, createdAt: scan.key.createdAt)
    }

    var body: some View {
        let scan = Scan(key: request.source.scanKey, revision: revision)
        VStack(spacing: 12) {
            HStack {
                Text(t("Версии песен")).font(.title2.weight(.semibold))
                Spacer()
                CircleButton(icon: .close, size: 44, iconSize: 20, label: t("Закрыть")) { dismiss() }
            }
            .padding(.top, 14)
            if request.owner == .current {
                if let rows = scan.key.tracks, storage(scan) != nil {
                    if let (key, data) = result, key == scan {
                        content(data, rows: rows, scan: scan)
                    } else {
                        ProgressView()
                        Spacer()
                    }
                } else {
                    Text(t("Объект больше недоступен"))
                    Spacer()
                }
            }
        }
        .padding(.horizontal, Theme.gutter)
        .foregroundStyle(Theme.text)
        .task(id: scan) {
            guard request.owner == .current else { dismiss(); return }
            guard let rows = scan.key.tracks, let pairs = storage(scan)?.pairs else { return }
            let task = Task.detached(priority: .userInitiated) { SongEditions(rows, apart: pairs) }
            let data = await withTaskCancellationHandler { await task.value } onCancel: { task.cancel() }
            if !Task.isCancelled, request.owner == .current { result = (scan, data) }
        }
    }

    private func content(_ data: SongEditions, rows: [Track], scan: Scan) -> some View {
        let allowed = playlist?.allowedIndices(limit: SonarDeep.myPlaylistLimit)
        let filter = offline.filter
        return ScrollView {
            LazyVStack(alignment: .leading, spacing: 14) {
                Text(t("Учитываем разные записи одной песни. Лайки и история остаются у каждой записи."))
                    .font(.subheadline).foregroundStyle(Theme.textSecondary)
                if failed {
                    Text(t("Не удалось сохранить изменения на этом устройстве")).foregroundStyle(Theme.danger)
                }
                if !data.exceptions.isEmpty {
                    Text(t("Разъединённые версии")).font(.headline)
                    ForEach(data.exceptions) { pair in
                        VStack(alignment: .leading, spacing: 4) {
                            Text(label(rows[pair.first]) + " / " + label(rows[pair.second]))
                            Button(t("Вернуть в группу")) { edit(pair.id, separate: false, scan: scan) }
                                .frame(minHeight: 44).foregroundStyle(Theme.accent)
                        }
                    }
                }
                if data.groups.isEmpty { Text(t("Версий пока нет")) }
                ForEach(data.groups) { group in
                    Text(group.title + " · " + rows[group.id].artist).font(.headline).padding(.top, 4)
                    ForEach(group.indices, id: \.self) { index in
                        let track = rows[index]
                        let locked = allowed?.contains(index) == false
                        let available = track.available && filter.isAvailable(track.ref)
                        VStack(alignment: .leading, spacing: 4) {
                            row(track, locked: locked, available: available) { play(index: index, scan: scan) }
                            if index != group.id {
                                let anchor = rows[group.id]
                                Button(t("Это разные песни")) {
                                    edit(.init(anchor.ref, track.ref), separate: true, scan: scan)
                                }
                                .accessibilityHint(label(anchor) + " / " + label(track))
                                .frame(minHeight: 44).foregroundStyle(Theme.accent)
                            }
                        }
                    }
                }
            }
            .padding(.bottom, 20)
        }
    }

    private func label(_ track: Track) -> String {
        let service = ServiceRegistry.service(of: track.ref).map { t(ServiceRegistry.info($0).name) }
        return [track.title, service, TrackRow.time(track.durationMs)].compactMap { $0 }.joined(separator: " · ")
    }

    private func row(_ track: Track, locked: Bool, available: Bool, play: @escaping @MainActor () -> Void) -> some View {
        HStack(spacing: 10) {
            CoverImage(url: track.coverURL).frame(width: 38, height: 38).clipShape(RoundedRectangle(cornerRadius: 8))
            VStack(alignment: .leading, spacing: 2) {
                Text(label(track))
                if locked {
                    Text(t("За лимитом этого плейлиста")).font(.subheadline).foregroundStyle(Theme.textSecondary)
                } else if !available {
                    Text(t("недоступен")).font(.subheadline).foregroundStyle(Theme.textSecondary)
                }
            }
            Spacer(minLength: 0)
            CircleButton(icon: locked ? .lock : .play, size: 44, iconSize: 18,
                         label: t("Слушать") + " · " + track.title, action: play)
                .disabled(locked || !available).opacity(locked || !available ? 0.45 : 1)
        }
    }

    private func edit(_ pair: SongEditions.Pair, separate: Bool, scan: Scan) {
        guard revision == scan.revision, request.source.scanKey == scan.key, let store = storage(scan) else { return }
        failed = !store.change(pair, separate: separate)
        if !failed { revision += 1 }
    }

    private func play(index: Int, scan: Scan) {
        guard revision == scan.revision, request.owner == .current, request.source.scanKey == scan.key,
              let rows = scan.key.tracks, rows.indices.contains(index),
              rows[index].available, offline.filter.isAvailable(rows[index].ref) else { return }
        let list = playlist
        guard list?.allowedIndices(limit: SonarDeep.myPlaylistLimit)?.contains(index) != false else { return }
        let item = PlaylistSpot(index: index, track: rows[index], itemID: scan.key.keys?[index])
        let origin = PlaylistQueue(list, visible: [item], selected: [item], limited: SonarDeep.myQuotasOn)
        engine.play([item.track], at: 0, context: list?.name ?? t("Любимые"), tapped: true, playlist: origin)
    }
}
