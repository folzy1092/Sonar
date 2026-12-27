import SwiftUI

struct MissedReleasesSheet: View {
    let open: (ReleaseGroup) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var groups: [ReleaseGroup] = []
    @State private var seen: Set<String> = []
    @State private var loading = true
    @State private var onlyNew = true
    @State private var tracks = false
    @State private var owner = AccountStore.shared.sessionStamp

    private func unread(_ group: ReleaseGroup) -> Bool {
        !ReleaseMath.groupKnown(group, known: seen)
    }

    private func mark(_ rows: [ReleaseGroup]) {
        guard AccountStore.shared.sessionStamp == owner else { return }
        ReleaseNotifier.shared.markViewed(rows)
        seen = ReleaseNotifier.shared.viewed
    }

    var body: some View {
        let rows = groups.filter { (!onlyNew || unread($0)) && (!tracks || $0.kind != .album) }
        ScrollView {
            LazyVStack(alignment: .leading, spacing: Sp.s3) {
                HStack {
                    Text(t("Пропущенные релизы")).sonarFont(.h2, weight: .bold)
                    Spacer()
                    Button(t("Готово")) { dismiss() }
                }
                Toggle(t("Непросмотренные"), isOn: $onlyNew)
                Toggle(t("Только треки"), isOn: $tracks)
                if loading {
                    ProgressView().frame(maxWidth: .infinity)
                } else if rows.isEmpty {
                    Text(t("Нет совпадений с фильтрами")).foregroundStyle(Theme.textSecondary)
                } else {
                    ForEach(rows, id: \.key) { group in
                        HStack {
                            Button {
                                guard owner == AccountStore.shared.sessionStamp else { return }
                                mark([group])
                                open(group)
                            } label: {
                                HStack {
                                    CoverImage(url: group.coverURL, cornerRadius: 10).frame(width: 48, height: 48)
                                    VStack(alignment: .leading) {
                                        Text(group.title).sonarFont(.body, weight: .semibold)
                                        Text(group.artist + " · " + group.released)
                                            .sonarFont(.small).foregroundStyle(Theme.textSecondary)
                                    }
                                    Spacer()
                                }.contentShape(Rectangle())
                            }.buttonStyle(.plain)
                            if unread(group) {
                                CircleButton(icon: .check, label: t("Отметить просмотренным") + " · " + group.title) {
                                    mark([group])
                                }
                            }
                        }
                    }
                    if rows.contains(where: unread) {
                        Button(t("Отметить все просмотренными")) { mark(rows) }.frame(minHeight: 44)
                    }
                }
            }
            .padding(Sp.s4)
        }
        .tint(Theme.accent)
        .foregroundStyle(Theme.text)
        .task {
            let fresh = await ReleaseNotifier.shared.missed()
            guard !Task.isCancelled, owner == AccountStore.shared.sessionStamp else { return }
            seen = ReleaseNotifier.shared.viewed
            groups = fresh
            loading = false
        }
    }
}
