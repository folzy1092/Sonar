import SwiftUI

/// Своя подписка и места в ней на экране «Подписка» (как ПК `pages/settings/DeepStatus.svelte`, **менять в обоих местах**):
/// владельцу — занятые места с «Забрать» и «Пригласить в подписку» (друзья без Deep) с «Отдать место»; кому отдали место —
/// «Место в подписке @{u}» и «Уйти с места». Состояние и запросы — `DeepSeatsStore`, правила — `DeepSeatsCore`.
struct DeepSeatsSection: View {
    let state: DeepSubscriptionState
    @Environment(Router.self) private var router
    @State private var store = DeepSeatsStore.shared
    @State private var friends = FriendsStore.shared

    var body: some View {
        VStack(alignment: .leading, spacing: 22) {
            header
            if let seats = state.seats, seats.total > 0 {
                seatsBlock(seats)
            }
        }
    }

    // MARK: Шапка

    private var planName: String {
        SonarDeep.plans.first { $0.id == state.plan }?.name ?? ""
    }

    private var timeline: DeepSeatsCore.Timeline { DeepSeatsCore.timeline(state) }

    private func dateText(_ date: Int64) -> String {
        Date(timeIntervalSince1970: Double(date) / 1000).formatted(date: .long, time: .omitted)
    }

    @ViewBuilder private var timelineCaption: some View {
        if let end = timeline.planEndsAt {
            caption([t("Текущий тариф до {date}", ["date": dateText(end)])])
        }
        if let plan = timeline.nextPlan, let start = timeline.nextStartsAt,
           let name = SonarDeep.plans.first(where: { $0.id == plan })?.name {
            caption([t("Затем {plan} с {date}", ["plan": name, "date": dateText(start)])])
        }
        if let total = timeline.totalEndsAt, total != timeline.planEndsAt {
            caption([t("Общий срок подписки до {date}", ["date": dateText(total)])])
        }
    }

    private var header: some View {
        HStack(alignment: .center, spacing: 12) {
            SystemBadgeIcon(icon: .waveLine, size: 40)
            VStack(alignment: .leading, spacing: 4) {
                if state.isSeat, let owner = state.owner {
                    Text(t("Место в подписке @{u}", ["u": owner.username]))
                        .sonarFont(.body, weight: .semibold)
                        .foregroundStyle(Theme.text)
                    caption(["\(SonarDeep.name) \(planName)"])
                    timelineCaption
                } else {
                    Text(verbatim: "\(SonarDeep.name) \(planName)")
                        .sonarFont(.body, weight: .semibold)
                        .foregroundStyle(Theme.text)
                    timelineCaption
                    caption([t("продлишь раньше, дни прибавятся")])
                }
            }
            Spacer(minLength: 0)
            if state.isSeat {
                chip(t("Уйти с места")) {
                    run({ try await store.leave() }, done: t("Ты ушёл с места"))
                }
            }
        }
        .padding(16)
        .background(Theme.card, in: RoundedRectangle(cornerRadius: Theme.cardRadius, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: Theme.cardRadius, style: .continuous).strokeBorder(Theme.accent.opacity(0.4)))
    }

    private func caption(_ parts: [String?]) -> some View {
        Text(verbatim: parts.compactMap { $0 }.joined(separator: " · "))
            .sonarFont(.meta)
            .foregroundStyle(Theme.textSecondary)
            .fixedSize(horizontal: false, vertical: true)
    }

    // MARK: Места

    private func seatsBlock(_ seats: DeepSeats) -> some View {
        VStack(alignment: .leading, spacing: 22) {
            VStack(alignment: .leading, spacing: 8) {
                label(t("Места: занято {n} из {total}", ["n": "\(seats.members.count)", "total": "\(seats.total)"]))
                if !seats.members.isEmpty {
                    card {
                        ForEach(Array(seats.members.enumerated()), id: \.element.id) { index, member in
                            if index > 0 { RowDivider() }
                            memberRow(member)
                        }
                    }
                }
            }
            if seats.free > 0 {
                invite(seats)
            }
        }
    }

    private func memberRow(_ m: DeepSeatMember) -> some View {
        HStack(spacing: Sp.s3) {
            VStack(alignment: .leading, spacing: 2) {
                Text(verbatim: "@\(m.username)")
                    .sonarFont(.body, weight: .medium)
                    .foregroundStyle(Theme.text)
                    .lineLimit(1)
                if m.active == false {
                    Text(t("не действует: мест в тарифе меньше"))
                        .sonarFont(.meta)
                        .foregroundStyle(Theme.textSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            .opacity(m.active == false ? 0.6 : 1)
            Spacer(minLength: 0)
            Button {
                run({ try await store.take(m.username) }, done: t("Место освобождено"))
            } label: {
                SonarIcon(.close, size: 14)
                    .foregroundStyle(Theme.textSecondary)
                    .frame(width: Ctl.m, height: Ctl.m)
                    .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle(scale: 0.9))
            .disabled(store.busy)
            .accessibilityLabel(t("Забрать место у @{u}", ["u": m.username]))
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 6)
        .frame(minHeight: 54)
    }

    /// «Пригласить в подписку»: друзья без Deep. Список приходит с сервера; пустая подпись — по списку друзей.
    private func invite(_ seats: DeepSeats) -> some View {
        let list = DeepSeatsCore.candidates(seats)
        return VStack(alignment: .leading, spacing: 8) {
            label(t("Пригласить в подписку"))
            if list.isEmpty {
                Text(emptyText)
                    .sonarFont(.small)
                    .foregroundStyle(Theme.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, 4)
            } else {
                card {
                    ForEach(Array(list.enumerated()), id: \.element.id) { index, candidate in
                        if index > 0 { RowDivider() }
                        candidateRow(candidate)
                    }
                }
            }
        }
    }

    private var emptyText: String {
        switch DeepSeatsCore.emptyNote(friendsCount: friends.list?.count) {
        case .noFriends: t("Места можно отдать только друзьям. Добавь друзей в «Сообществе»")
        case .allDeep: t("У всех друзей уже есть Sonar Deep")
        case .unknown: t("Здесь появятся друзья без Sonar Deep")
        }
    }

    private func candidateRow(_ c: DeepSeatMember) -> some View {
        HStack(spacing: Sp.s3) {
            FriendAvatar(member: c.friend, size: 36)
            VStack(alignment: .leading, spacing: 2) {
                Text(verbatim: "@\(c.username)")
                    .sonarFont(.body, weight: .medium)
                    .foregroundStyle(Theme.text)
                    .lineLimit(1)
                if !c.displayName.isEmpty, c.displayName != c.username {
                    Text(verbatim: c.displayName)
                        .sonarFont(.meta)
                        .foregroundStyle(Theme.textSecondary)
                        .lineLimit(1)
                }
            }
            Spacer(minLength: 0)
            chip(t("Отдать место")) {
                run({ try await store.give(c.username) }, done: t("Место отдано @{u}", ["u": c.username]))
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 8)
        .frame(minHeight: 54)
    }

    // MARK: Кирпичики

    private func label(_ text: String) -> some View {
        Text(text)
            .sonarFont(.small, weight: .medium)
            .foregroundStyle(Theme.textSecondary)
            .padding(.leading, 4)
    }

    private func card<Content: View>(@ViewBuilder _ content: () -> Content) -> some View {
        VStack(spacing: 0) {
            content()
        }
        .background(Theme.card, in: RoundedRectangle(cornerRadius: Theme.cardRadius, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: Theme.cardRadius, style: .continuous).strokeBorder(Theme.line))
    }

    private func chip(_ title: String, _ action: @escaping @MainActor () -> Void) -> some View {
        Button(action: action) {
            Text(title)
                .sonarFont(.small, weight: .semibold)
                .foregroundStyle(Theme.text)
                .lineLimit(1)
                .padding(.horizontal, Sp.s3)
                .frame(height: Ctl.s)
                .background(Theme.raised, in: Capsule())
        }
        .buttonStyle(PressableStyle(scale: 0.95))
        .disabled(store.busy)
        .opacity(store.busy ? 0.5 : 1)
    }

    /// Действие с местом: сервер ответил — тост «готово», нет — его же текст («Место можно отдать только другу» и т. д.).
    @MainActor
    private func run(_ work: @escaping @MainActor () async throws -> Void, done: String) {
        Task {
            do {
                try await work()
                router.say(done)
            } catch {
                router.say(error.localizedDescription)
            }
        }
    }
}
