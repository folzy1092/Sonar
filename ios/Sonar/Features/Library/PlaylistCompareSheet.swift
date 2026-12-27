import SwiftUI

/// Из меню своих списков и Любимых. Не редактирует исходники и не использует экранный фильтр.
struct PlaylistCompareSheet: View {
    struct Request: Identifiable {
        let id = UUID()
        let first: DupesSource
        let owner: ListeningSession
    }

    private typealias Input = PlaylistCompare.Input
    private typealias Group = PlaylistCompare.Group
    private struct Option: Identifiable {
        let id: String
        let source: DupesSource
        let title: String
    }

    let request: Request
    @Environment(\.dismiss) private var dismiss
    @Environment(Router.self) private var router
    @State private var chosen: DupesSource?
    @State private var group = Group.common
    @State private var repeats = false
    @State private var name = ""
    @State private var error: String?
    @State private var saved = false
    private var store: PlaylistStore { .shared }

    private var options: [Option] {
        var items = store.playlists.filter { !$0.hidden }.map {
            Option(id: $0.id, source: .playlist($0.id), title: $0.name)
        }
        items.append(Option(id: "favorites", source: .liked, title: t("Любимые")))
        return items.filter { $0.source != request.first }
    }

    private func input(_ source: DupesSource) -> Input? {
        switch source {
        case .liked: return Input(name: t("Любимые"), tracks: LibraryStore.shared.liked, limited: false)
        case let .playlist(id):
            guard let list = store.playlist(id) else { return nil }
            return Input(name: list.name, tracks: list.tracks, limited: list.personalLimit(SonarDeep.myPlaylistLimit) == PlaylistCompare.freeRows)
        }
    }

    var body: some View {
        VStack(spacing: 12) {
            HStack {
                Text(t("Сравнить плейлисты")).font(.title2.weight(.semibold))
                Spacer()
                CircleButton(icon: .close, size: 44, iconSize: 20, label: t("Закрыть")) { dismiss() }
            }
            .padding(.top, 14)
            if request.owner == .current {
                let choices = options
                if let left = input(request.first) {
                    if let second = chosen ?? choices.first?.source {
                        if let right = input(second) {
                            comparison(left: left, right: right, second: second, choices: choices)
                        } else {
                            Text(t("Плейлист не найден"))
                            sourceMenu(choices, selected: second)
                            Spacer()
                        }
                    } else {
                        Text(t("Для сравнения с Любимыми нужен ещё один плейлист"))
                        Spacer()
                    }
                } else {
                    Text(t("Плейлист не найден"))
                    Spacer()
                }
            }
        }
        .foregroundStyle(Theme.text)
        .padding(.horizontal, Theme.gutter)
        .onChange(of: ListeningSession.current, initial: true) { _, owner in
            if request.owner != owner { dismiss() }
        }
    }

    @ViewBuilder private func sourceMenu(_ choices: [Option], selected: DupesSource) -> some View {
        let selectedTitle = choices.first { $0.source == selected }?.title
        if choices.count > 1 || selectedTitle == nil {
            Menu {
                ForEach(choices) { option in
                    Button(option.title) {
                        chosen = option.source
                        group = .common
                        name = ""
                        error = nil
                    }
                }
            } label: {
                SmartChip(text: selectedTitle ?? t("Плейлист не найден"), wide: true)
            }
        } else {
            Text(selectedTitle ?? "")
        }
    }

    private func comparison(left: Input, right: Input, second: DupesSource, choices: [Option]) -> some View {
        let result = PlaylistCompare(left, right, repeats: repeats)
        let rows = result[group]
        let reason = blocked(rows.count)
        let suggested = PlaylistCopy.freeName(String(left.name.prefix(42)) + " + " + String(right.name.prefix(42)),
                                              taken: store.playlists.map(\.name))
        return VStack(spacing: 12) {
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 12) {
                    VStack(alignment: .leading) {
                        caption(t("Первый плейлист"))
                        Text(left.name)
                    }
                    VStack(alignment: .leading) {
                        caption(t("Второй плейлист"))
                        sourceMenu(choices, selected: second)
                    }
                    VStack(alignment: .leading, spacing: 6) {
                        Text(t("Что сохранить")).font(.headline)
                        caption(t("Совпадают только одинаковые записи в одном сервисе. Разные версии остаются отдельно."))
                        Menu {
                            ForEach(Group.allCases, id: \.self) { key in
                                Button(t(key.rawValue) + " · " + String(result[key].count)) {
                                    group = key
                                    error = nil
                                }
                            }
                        } label: {
                            SmartChip(text: t(group.rawValue) + " · " + String(rows.count), wide: true)
                        }
                    }
                    Toggle(isOn: $repeats) {
                        VStack(alignment: .leading) {
                            Text(t("Сохранить повторы")).font(.headline)
                            caption(repeatHint)
                        }
                    }
                    .tint(Theme.accent)
                    .onChange(of: repeats) { _, _ in error = nil }
                    if result.excluded > 0 {
                        caption(t("За лимитом этого плейлиста") + " · " + tracksCount(result.excluded))
                    }
                    VStack(alignment: .leading, spacing: 6) {
                        caption(t("Название плейлиста"))
                        TextField(suggested, text: $name)
                            .autocorrectionDisabled()
                            .padding(.horizontal, 14)
                            .frame(minHeight: 44)
                            .background(Theme.surface, in: Capsule())
                            .accessibilityLabel(t("Название плейлиста"))
                            .onChange(of: name) { _, value in name = String(value.prefix(PlaylistMath.maxName)) }
                    }
                    ForEach(rows.indices, id: \.self) { index in
                        track(rows[index], number: index + 1)
                    }
                }
            }
            .scrollDismissesKeyboard(.interactively)
            if let hint = reason ?? error { caption(hint) }
            Button {
                save(left: left, right: right, second: second, rows: rows, suggested: suggested)
            } label: {
                Text(t("Создать плейлист")).font(.headline)
                    .foregroundStyle(Theme.background)
                    .frame(maxWidth: .infinity, minHeight: 50)
                    .background(Theme.text, in: Capsule())
            }
            .buttonStyle(PressableStyle(scale: 0.98))
            .disabled(reason != nil || saved)
            .opacity(reason == nil ? 1 : 0.45)
            .padding(.bottom, 12)
        }
    }

    private var repeatHint: String {
        if !repeats { return t("Оставляем первое вхождение каждой версии.") }
        return group == .common ? t("Берём все вхождения из первого плейлиста.") : t("Каждое вхождение останется на своём месте.")
    }

    private func caption(_ text: String) -> some View {
        Text(text).font(.subheadline).foregroundStyle(Theme.textSecondary)
    }

    private func track(_ track: Track, number: Int) -> some View {
        HStack(spacing: 10) {
            caption(String(number))
            CoverImage(url: track.coverURL)
                .frame(width: 38, height: 38)
                .clipShape(RoundedRectangle(cornerRadius: 8))
            VStack(alignment: .leading, spacing: 2) {
                Text(track.title).font(.body.weight(.medium))
                let service = ServiceRegistry.service(of: track.ref).map { t(ServiceRegistry.info($0).name) }
                caption([track.artist, service, track.available ? nil : t("Этот трек недоступен")].compactMap { $0 }.joined(separator: " · "))
            }
            Spacer(minLength: 0)
            caption(TrackRow.time(track.durationMs))
        }
    }

    private func blocked(_ count: Int) -> String? {
        if count == 0 { return t("В этой группе нет треков") }
        if !SonarDeep.canCreatePlaylist(count: store.playlists.count, SonarDeep.mine(), quotas: SonarDeep.myQuotasOn) {
            return t("Без Sonar Deep до {n} своих плейлистов", ["n": String(SonarDeep.freePlaylists)])
        }
        if let limit = SonarDeep.myPlaylistLimit, count > limit {
            return t("В новый плейлист помещается до {n} треков", ["n": String(limit)])
        }
        return nil
    }

    private func save(left: Input, right: Input, second: DupesSource, rows: [Track], suggested: String) {
        guard !saved, request.owner == .current, blocked(rows.count) == nil else { return }
        guard input(request.first) == left, input(second) == right else {
            error = t("Состав изменился. Проверь обновлённый список перед созданием.")
            return
        }
        let title = PlaylistMath.cleanName(name) ?? suggested
        guard store.create(name: title, tracks: rows, preserveOccurrences: true,
                           canCommit: { request.owner == .current }) != nil else {
            error = t("Не удалось сохранить плейлист")
            return
        }
        saved = true
        dismiss()
        router.say(t("Сохранено в мои плейлисты"))
    }
}
