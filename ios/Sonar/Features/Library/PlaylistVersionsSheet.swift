import SwiftUI

/// Изменения считаем по полному сохранённому списку, независимо от поиска,
/// временной сортировки и доступности песни у провайдера.
struct PlaylistVersionsSheet: View {
    struct Request: Identifiable {
        let id: String
        let session: ListeningSession
    }

    let request: Request
    @Environment(\.dismiss) private var dismiss
    @State private var selected: UUID?
    @State private var confirmation: PlaylistRestore?
    @State private var message: String?
    private var store: PlaylistStore { .shared }

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Text(t("Версии плейлиста")).sonarFont(.h2)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityAddTraits(.isHeader)
                Spacer()
                CircleButton(icon: .close, size: 44, iconSize: 20, label: t("Закрыть")) { dismiss() }
            }
            .padding(.vertical, Sp.s3)
            if request.session == .current, let current = store.playlist(request.id),
               current.owner == nil, !current.isCollab {
                let history = store.versions(of: request.id)
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: Sp.s3) {
                        listInfo(t("Сейчас"), current)
                        SecondaryButton(title: t("Сохранить версию")) { save() }
                        if let message {
                            Text(message).sonarFont(.small).foregroundStyle(Theme.textSecondary)
                        }
                        if let active = history.first(where: { $0.id == selected }) ?? history.first {
                            select(active, history: history)
                            comparison(.init(current: current, target: active, session: request.session))
                        } else {
                            Text(t("Сначала сохрани версию плейлиста."))
                                .sonarFont(.body).foregroundStyle(Theme.textSecondary)
                        }
                    }
                    .padding(.bottom, Sp.s5)
                }
            } else {
                Text(t("Плейлист не найден")).sonarFont(.body)
                Spacer()
            }
        }
        .foregroundStyle(Theme.text)
        .padding(.horizontal, Sp.gutter)
        .onChange(of: ListeningSession.current, initial: true) { _, session in
            if request.session != session { confirmation = nil; dismiss() }
        }
        .alert(t("Восстановить версию?"), isPresented: Binding(
            get: { confirmation != nil }, set: { if !$0 { confirmation = nil } }
        ), presenting: confirmation) { plan in
            Button(t("Отмена"), role: .cancel) {}
            Button(t("Восстановить версию"), role: .destructive) { restore(plan) }
        } message: { plan in
            Text(verbatim: title(plan.target) + "\n" + t("Текущая версия останется на этом устройстве."))
        }
    }

    private func save() {
        if store.saveVersion(request.id, session: request.session) {
            selected = nil
            message = t("Сохранённая версия")
        } else {
            message = t("Не удалось сохранить плейлист")
        }
    }

    private func restore(_ plan: PlaylistRestore) {
        guard request.session == .current, store.playlist(request.id) == plan.current,
              store.versions(of: request.id).contains(plan.target) else {
            message = t("Состав изменился. Сравни версии ещё раз.")
            return
        }
        if store.restoreVersion(plan) {
            selected = nil
            message = t("Готово")
        } else {
            message = t("Не удалось сохранить плейлист")
        }
    }

    private func listInfo(_ label: String, _ playlist: SonarPlaylist) -> some View {
        VStack(alignment: .leading, spacing: Sp.s1) {
            Text(label).sonarFont(.small).foregroundStyle(Theme.textSecondary)
            Text(playlist.name).sonarFont(.sub)
            if playlist.hidden {
                Text(t("Плейлист скрыт из «Все»")).sonarFont(.small).foregroundStyle(Theme.textSecondary)
            }
            Text(tracksCount(playlist.tracks.count)).sonarFont(.small, mono: true)
                .foregroundStyle(Theme.textSecondary)
        }
        .accessibilityElement(children: .combine)
    }

    private func title(_ version: PlaylistVersion) -> String {
        let kind = switch version.kind {
        case .manual: t("Сохранённая версия")
        case .beforeSync: t("До синхронизации")
        case .conflict: t("Конфликт синхронизации")
        case .beforeRestore: t("До восстановления")
        }
        let date = Date(timeIntervalSince1970: Double(version.savedAt) / 1000)
        return kind + " · " + date.formatted(date: .abbreviated, time: .standard)
    }

    @ViewBuilder private func select(_ active: PlaylistVersion, history: [PlaylistVersion]) -> some View {
        if history.count > 1 {
            Menu {
                Picker(t("Версии плейлиста"), selection: Binding(get: { active.id }, set: { selected = $0; message = nil })) {
                    ForEach(history) { version in
                        Text(verbatim: title(version) + " · " + version.list.name).tag(version.id)
                    }
                }
            } label: {
                HStack {
                    SonarIcon(.history, size: 20)
                    Text(title(active)).sonarFont(.body, weight: .semibold)
                        .fixedSize(horizontal: false, vertical: true)
                    Spacer()
                    SonarIcon(.chevronDown, size: 18)
                }
                .foregroundStyle(Theme.accent)
                .frame(minHeight: 44)
                .contentShape(Rectangle())
            }
        } else {
            Text(title(active)).sonarFont(.body, weight: .semibold)
        }
    }

    @ViewBuilder private func comparison(_ plan: PlaylistRestore) -> some View {
        let proposed = plan.target.list
        let rows = plan.compare()
        listInfo(t("В выбранной версии"), proposed)
        let summary = summary(rows)
        if !summary.isEmpty {
            Text(summary).sonarFont(.small)
        }
        if PlaylistVersion.same(plan.current, proposed) {
            Text(t("Без изменений")).sonarFont(.body).foregroundStyle(Theme.textSecondary)
        } else if plan.exceedsLimit {
            Text(t("За лимитом этого плейлиста")).sonarFont(.body).foregroundStyle(Theme.textSecondary)
        } else {
            AccentCapsuleButton(icon: .history, title: t("Восстановить версию")) { confirmation = plan }
        }
        ForEach(rows) { row in
            detail(row, previous: plan.current)
        }
    }

    private func summary(_ rows: [PlaylistRestore.Row]) -> String {
        var added = 0, removed = 0, changed = 0, moved = 0
        for row in rows {
            if row.before == nil { added += 1 }
            if row.after == nil { removed += 1 }
            if row.changed { changed += 1 }
            if row.moved { moved += 1 }
        }
        var counts: [String] = []
        if added > 0 { counts.append(t("Добавлено") + " " + String(added)) }
        if removed > 0 { counts.append(t("Убрано") + " " + String(removed)) }
        if changed > 0 { counts.append(t("Изменено") + " " + String(changed)) }
        if moved > 0 { counts.append(t("Перемещено") + " " + String(moved)) }
        return counts.joined(separator: " · ")
    }

    private func detail(_ row: PlaylistRestore.Row, previous: SonarPlaylist) -> some View {
        let unavailable = RemovedTracks.shared.refs.contains(row.track.ref) || !row.track.available
        return VStack(alignment: .leading, spacing: Sp.s1) {
            Text(caption(row)).sonarFont(.small, mono: true)
                .foregroundStyle(row.changed || row.moved || row.before == nil || row.after == nil ? Theme.accent : Theme.textSecondary)
            if row.changed, let index = row.before {
                let old = previous.tracks[index]
                Text(old.title + " · " + old.artist).sonarFont(.small)
                    .foregroundStyle(Theme.textSecondary).strikethrough()
            }
            Text(row.track.title).sonarFont(.body, weight: .medium)
            Text(row.track.artist).sonarFont(.small).foregroundStyle(Theme.textSecondary)
            if unavailable {
                HStack {
                    SonarIcon(.close, size: 14)
                    Text(t("недоступен")).sonarFont(.small)
                }
                .foregroundStyle(Theme.danger)
            }
        }
        .accessibilityElement(children: .combine)
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.vertical, Sp.s1)
    }

    private func caption(_ row: PlaylistRestore.Row) -> String {
        let position = [row.before, row.after].map { $0.map { String($0 + 1) } ?? "—" }.joined(separator: " → ")
        var labels: [String] = []
        if row.before == nil { labels.append(t("Добавлено")) }
        if row.after == nil { labels.append(t("Убрано")) }
        if row.moved { labels.append(t("Перемещено")) }
        if row.changed { labels.append(t("Изменено")) }
        return position + " · " + (labels.isEmpty ? t("Без изменений") : labels.joined(separator: " · "))
    }
}
