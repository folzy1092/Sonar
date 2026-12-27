import SwiftUI

/// Трек группы дублей вместе с местом в списке: убирать надо одну копию, а не все с тем же ref.
struct DupeItem: Sendable, Equatable, Identifiable {
    let index: Int
    let track: Track
    var id: Int { index }
}

/// Группа дублей с местами. Первым — кого оставить по умолчанию (`DupeFinder`), остальные — по порядку списка.
struct DupeSpotGroup: Sendable, Equatable, Identifiable {
    let items: [DupeItem]
    var id: Int { items.first?.index ?? -1 }
    var keeper: DupeItem? { items.first }
}

/// Почему трек считается дублем (как `DupeReason` на ПК, `lib/dupes.ts`).
enum DupeReason: Sendable, Equatable { case same, service, similar }

/// Почему по умолчанию остаётся первый трек группы (как `KeepReason` на ПК).
enum DupeKeepReason: Sendable, Equatable { case available, quality, earlier }

/// Отметки «Найти дубли» без интерфейса — порт `windows/src/lib/dupes.ts` (менять во всех местах; Android — `DupePick` в
/// `android/.../core/library/DupeFinder.kt`). Отмечены
/// места в списке (`DupeItem.index`) — то, что уберётся. Сами группы и кого оставить решает `DupeFinder`.
enum DupePick {
    /// Группы дублей с местами. Порядок и состав — как у `DupeFinder.groups`; место каждого трека — то, на котором
    /// его нашёл `DupeFinder` (при одинаковом ref оставляется верхняя копия, а в Любимых, `newestFirst`, — нижняя,
    /// добавленная раньше).
    nonisolated static func groups(_ tracks: [Track], newestFirst: Bool = false) -> [DupeSpotGroup] {
        DupeFinder.groups(tracks, newestFirst: newestFirst).map { group in
            DupeSpotGroup(items: zip(group.indices, group.tracks).map { DupeItem(index: $0, track: $1) })
        }
        .filter { $0.items.count > 1 }
    }

    /// По умолчанию отмечены все, кроме первого трека каждой группы.
    nonisolated static func initialMarks(_ groups: [DupeSpotGroup]) -> Set<Int> {
        Set(groups.flatMap { $0.items.dropFirst().map(\.index) })
    }

    /// Сколько треков группы остаётся.
    nonisolated static func kept(in group: DupeSpotGroup, _ marks: Set<Int>) -> Int {
        group.items.filter { !marks.contains($0.index) }.count
    }

    /// Переключить отметку. Последний оставленный трек группы отметить нельзя — набор не меняется.
    nonisolated static func toggled(_ marks: Set<Int>, in group: DupeSpotGroup, at index: Int) -> Set<Int> {
        guard group.items.contains(where: { $0.index == index }) else { return marks }
        var next = marks
        if next.remove(index) != nil { return next }
        guard kept(in: group, marks) > 1 else { return marks }
        next.insert(index)
        return next
    }

    /// Оставить в группе только этот трек, остальные — к удалению.
    nonisolated static func keepingOnly(_ marks: Set<Int>, in group: DupeSpotGroup, at index: Int) -> Set<Int> {
        guard group.items.contains(where: { $0.index == index }) else { return marks }
        var next = marks
        for item in group.items {
            if item.index == index { next.remove(item.index) } else { next.insert(item.index) }
        }
        return next
    }

    /// Что убрать: отмеченные места по возрастанию, только те, что есть в группах.
    nonisolated static func spots(_ groups: [DupeSpotGroup], _ marks: Set<Int>) -> [PlaylistSpot] {
        groups.flatMap(\.items)
            .filter { marks.contains($0.index) }
            .sorted { $0.index < $1.index }
            .map { PlaylistSpot(index: $0.index, track: $0.track) }
    }

    /// Сколько треков лишние во всех группах.
    nonisolated static func extraCount(_ groups: [DupeSpotGroup]) -> Int {
        groups.reduce(0) { $0 + max(0, $1.items.count - 1) }
    }

    nonisolated static func reason(_ item: Track, keeper: Track) -> DupeReason {
        if item.ref == keeper.ref { return .same }
        return ServiceRegistry.service(of: item.ref) != ServiceRegistry.service(of: keeper.ref) ? .service : .similar
    }

    nonisolated static func keeperReason(_ group: DupeSpotGroup) -> DupeKeepReason {
        guard let keeper = group.items.first?.track else { return .earlier }
        let rest = group.items.dropFirst().map(\.track)
        if keeper.available && rest.contains(where: { !$0.available }) { return .available }
        let service = ServiceRegistry.service(of: keeper.ref)
        return rest.allSatisfy { ServiceRegistry.service(of: $0.ref) == service } ? .earlier : .quality
    }
}

/// Где ищем дубли: свой плейлист или Любимые.
enum DupesSource: Sendable, Equatable {
    case playlist(String)
    case liked
}

extension DupesSource {
    /// Треки списка; плейлиста уже нет — nil.
    @MainActor
    var tracks: [Track]? {
        switch self {
        case let .playlist(id): PlaylistStore.shared.playlist(id)?.tracks
        case .liked: LibraryStore.shared.liked
        }
    }

    struct Snapshot: Equatable {
        let session: ListeningSession
        let createdAt: Int?
        let keys: [String]?
        let tracks: [Track]?
    }

    /// Перестановка одинаковых карточек возможна даже при прежнем updatedAt.
    @MainActor var scanKey: Snapshot {
        switch self {
        case let .playlist(id):
            let list = PlaylistStore.shared.playlist(id)
            return Snapshot(session: .current, createdAt: list?.createdAt, keys: list.map(PlaylistVersion.keys), tracks: list?.tracks)
        case .liked:
            return Snapshot(session: .current, createdAt: nil, keys: nil, tracks: LibraryStore.shared.liked)
        }
    }

    /// Любимые идут от новых к старым: «добавлен раньше» — копия ниже в списке. В плейлисте — выше.
    var newestFirst: Bool {
        switch self {
        case .playlist: false
        case .liked: true
        }
    }

    /// Убрать по местам; возвращает убранное для `restore`.
    @MainActor
    func remove(_ spots: [PlaylistSpot]) -> [PlaylistSpot] {
        switch self {
        case let .playlist(id): return PlaylistStore.shared.removeAt(spots, from: id)
        case .liked:
            // явное массовое действие: защита от массового удаления лайков на 10 минут снимается (до самого удаления),
            // но только если есть что убирать: считаем места, которые ещё совпадают со списком (как `removeLikedAt`)
            let real = PlaylistMath.removing(spots, from: LibraryStore.shared.liked).removed
            guard !real.isEmpty else { return [] }
            SyncService.shared.allowMassDelete(removing: real.count)
            return LibraryStore.shared.removeLikedAt(spots)
        }
    }

    /// Вернуть убранное на те же места; сколько вернулось.
    @MainActor
    func restore(_ spots: [PlaylistSpot]) -> Int {
        switch self {
        case let .playlist(id): PlaylistStore.shared.restore(spots, to: id)
        case .liked: LibraryStore.shared.restoreLiked(spots)
        }
    }
}

/// «Найти дубли» своего плейлиста или Любимых (как `DupesPage.svelte` на ПК): группы, в каждой отмечены все копии
/// кроме первой; тап по строке снимает / ставит отметку, «Только этот» оставляет одну; «Убрать отмеченные» убирает по
/// местам, а в тосте «Отменить» возвращает на те же места. Ищет без сети, по сохранённым данным (`DupeFinder`).
struct DupesSheet: View {
    let source: DupesSource
    let title: String
    @Environment(Router.self) private var router
    @Environment(\.dismiss) private var dismiss
    @State private var groups: [DupeSpotGroup] = []
    @State private var marks: Set<Int> = []
    @State private var loading = true
    @State private var scanned: DupesSource.Snapshot?

    private var toRemove: Int { DupePick.spots(groups, marks).count }

    var body: some View {
        VStack(spacing: 0) {
            header
                .padding(.horizontal, Theme.gutter)
                .padding(.top, 26)
            if loading {
                ProgressView()
                    .tint(Theme.textSecondary)
                    .frame(maxWidth: .infinity)
                    .padding(.top, 40)
                Spacer(minLength: 0)
            } else if groups.isEmpty {
                VStack(spacing: 6) {
                    Text(t("Дублей нет"))
                        .font(.system(size: 18, weight: .semibold))
                        .foregroundStyle(Theme.text)
                    Text(t("Каждый трек здесь — один раз."))
                        .font(.system(size: 15))
                        .foregroundStyle(Theme.textSecondary)
                }
                .frame(maxWidth: .infinity)
                .padding(.top, 60)
                Spacer(minLength: 0)
            } else {
                ScrollView {
                    LazyVStack(spacing: 12) {
                        ForEach(groups) { group in
                            groupView(group)
                        }
                    }
                    .padding(.horizontal, Theme.gutter)
                    .padding(.top, 14)
                    .padding(.bottom, 16)
                }
                removeBar
            }
        }
        // правка плейлиста (в том числе «Отменить» или синк) — сверка заново
        .task(id: source.scanKey) { await scan() }
    }

    private var header: some View {
        HStack(alignment: .top, spacing: 12) {
            VStack(alignment: .leading, spacing: 4) {
                Text(t("Дубли"))
                    .font(.system(size: 30, weight: .semibold))
                    .foregroundStyle(Theme.text)
                Text(t("В «{title}»", ["title": title]) + " · " + t("Без сети, по названию, исполнителю и длительности"))
                    .font(.system(size: 14))
                    .foregroundStyle(Theme.textSecondary)
                    .lineLimit(2)
                if !groups.isEmpty {
                    Text(t("Групп: {groups} · лишних: {tracks}",
                           ["groups": String(groups.count), "tracks": tracksCount(DupePick.extraCount(groups))]))
                        .font(.system(size: 14))
                        .foregroundStyle(Theme.textSecondary)
                }
            }
            Spacer(minLength: 0)
            CircleButton(icon: .close, size: 44, iconSize: 20, label: t("Закрыть")) { dismiss() }
        }
    }

    private func groupView(_ group: DupeSpotGroup) -> some View {
        VStack(spacing: 0) {
            ForEach(group.items) { item in
                row(item, in: group)
            }
        }
        .padding(6)
        .background(Theme.raised, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
    }

    private func row(_ item: DupeItem, in group: DupeSpotGroup) -> some View {
        let marked = marks.contains(item.index)
        let last = !marked && DupePick.kept(in: group, marks) <= 1
        return HStack(spacing: 8) {
            Button {
                marks = DupePick.toggled(marks, in: group, at: item.index)
            } label: {
                HStack(spacing: 12) {
                    checkbox(on: !marked)
                    CoverImage(url: item.track.coverURL)
                        .frame(width: 44, height: 44)
                        .opacity(marked ? 0.5 : 1)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(item.track.title)
                            .font(.system(size: 15, weight: .medium))
                            .foregroundStyle(Theme.text)
                            .strikethrough(marked)
                            .lineLimit(1)
                        Text(item.track.artist)
                            .font(.system(size: 13))
                            .foregroundStyle(Theme.textSecondary)
                            .lineLimit(1)
                        Text(caption(item, in: group))
                            .font(.system(size: 12))
                            .foregroundStyle(marked ? Theme.danger : Theme.textSecondary)
                            .lineLimit(1)
                    }
                    .opacity(marked ? 0.6 : 1)
                    Spacer(minLength: 0)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle(scale: 0.99))
            .disabled(last)
            .accessibilityLabel(item.track.title + ", " + (marked ? t("Уберётся") : t("Остаётся")))
            if group.items.count > 2 || marked {
                Button(t("Только этот")) {
                    marks = DupePick.keepingOnly(marks, in: group, at: item.index)
                }
                .font(.system(size: 13, weight: .semibold))
                .foregroundStyle(Theme.textSecondary)
                .buttonStyle(PressableStyle(scale: 0.96))
            }
        }
        .padding(.vertical, 5)
        .padding(.horizontal, 4)
    }

    private func checkbox(on: Bool) -> some View {
        RoundedRectangle(cornerRadius: 6, style: .continuous)
            .strokeBorder(on ? Theme.text : Theme.textSecondary, lineWidth: 1.5)
            .background(RoundedRectangle(cornerRadius: 6, style: .continuous).fill(on ? Theme.text : Color.clear))
            .frame(width: 22, height: 22)
            .overlay {
                if on { SonarIcon(.check, size: 13).foregroundStyle(Theme.background) }
            }
    }

    /// «Остаётся · Лучший звук · 3:21» / «Уберётся · Тот же трек ещё раз · 3:21».
    private func caption(_ item: DupeItem, in group: DupeSpotGroup) -> String {
        var parts = [marks.contains(item.index) ? t("Уберётся") : t("Остаётся")]
        if let keeper = group.keeper {
            parts.append(item.index == keeper.index ? keeperText(group) : reasonText(item.track, keeper: keeper.track))
        }
        if !item.track.available { parts.append(t("недоступен")) }
        if item.track.durationMs > 0 { parts.append(TrackRow.time(item.track.durationMs)) }
        return parts.joined(separator: " · ")
    }

    private func reasonText(_ item: Track, keeper: Track) -> String {
        switch DupePick.reason(item, keeper: keeper) {
        case .same: return t("Тот же трек ещё раз")
        case .similar: return t("Почти то же название")
        case .service:
            let name = ServiceRegistry.service(of: item.ref).map { t(ServiceRegistry.info($0).name) } ?? ""
            return t("Из сервиса «{service}»", ["service": name])
        }
    }

    private func keeperText(_ group: DupeSpotGroup) -> String {
        switch DupePick.keeperReason(group) {
        case .available: t("Доступен, остальные — нет")
        case .quality: t("Лучший звук")
        case .earlier: t("Добавлен раньше")
        }
    }

    private var removeBar: some View {
        Button {
            removeMarked()
        } label: {
            HStack(spacing: 8) {
                SonarIcon(.trash, size: 18)
                Text(t("Убрать отмеченные ({count})", ["count": String(toRemove)]))
                    .font(.system(size: 16, weight: .bold))
            }
            .foregroundStyle(Theme.background)
            .frame(maxWidth: .infinity)
            .frame(height: 50)
            .background(Theme.text, in: Capsule())
        }
        .buttonStyle(PressableStyle(scale: 0.98))
        .disabled(toRemove == 0)
        .opacity(toRemove == 0 ? 0.45 : 1)
        .padding(.horizontal, Theme.gutter)
        .padding(.bottom, 20)
    }

    // MARK: - Действия

    private func scan() async {
        let snapshot = source.scanKey
        scanned = nil
        loading = true
        guard let tracks = snapshot.tracks else {
            groups = []
            marks = []
            loading = false
            return
        }
        // тысячи треков считаются заметно — не на главном потоке
        let newestFirst = source.newestFirst
        let found = await Task.detached(priority: .userInitiated) { DupePick.groups(tracks, newestFirst: newestFirst) }.value
        guard !Task.isCancelled, source.scanKey == snapshot else { return }
        scanned = snapshot
        groups = found
        marks = DupePick.initialMarks(found)
        loading = false
    }

    /// Убрать отмеченные по местам; тост «Отменить» возвращает их на те же места. Лист закрывается — тост лежит
    /// под ним, а так он виден сразу.
    private func removeMarked() {
        let removed = scanned == source.scanKey ? source.remove(DupePick.spots(groups, marks)) : []
        let after = source.scanKey
        let origin = source
        if removed.isEmpty {
            router.say(t("Нечего убирать — список уже поменялся"))
        } else {
            router.say(t("Убрано {tracks}", ["tracks": tracksCount(removed.count)]), seconds: 8, actions: [
                Router.ToastAction(label: t("Отменить")) { [router] in
                    guard after.session == .current else { return }
                    let back = origin == .liked || origin.scanKey == after ? origin.restore(removed) : 0
                    router.say(back > 0 ? t("Вернул {tracks}", ["tracks": tracksCount(back)]) : t("Нечего возвращать"))
                },
            ])
        }
        dismiss()
    }
}
