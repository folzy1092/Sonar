import SwiftUI

/// «Комнаты» — совместное прослушивание (ПК `pages/SocialPage.svelte` + `pages/social/RoomView.svelte`).
/// Экран только рисует и отдаёт операции в `RoomLive` (предсказание сразу, правда — от сервера); кнопки видны всем,
/// работают по правам роли зрителя (`RoomCore.canControl` и т. д.). Имя типа осталось от предпросмотра: на него
/// ссылается экран приватности. Без входа и в офлайне — только подсказка.
struct SocialPreviewView: View {
    @Environment(PlaybackEngine.self) private var engine
    @State private var live = RoomLive.shared
    @State private var friends = FriendsStore.shared

    private var me: String { live.me }

    private var roomTitle: String {
        guard let room = live.room else { return t("Моя комната") }
        let name = live.nameOf(room.host)
        return t("Комната {name}", ["name": name])
    }

    private func capacity(_ room: Room) -> Int {
        RoomLive.roomCapacity(live.limit, memberCount: room.members.count,
                              hostIsMeAndDeep: room.host == me && SonarDeep.mine().deep)
    }

    /// Друзья, которых ещё нет в комнате.
    private func invitable(_ room: Room) -> [FriendMember] {
        (friends.list ?? []).filter { friend in !room.members.contains { $0.username == friend.username } }
    }

    var body: some View {
        SystemScreen(title: t("Комнаты")) {
            if !live.usable {
                unavailable.cascade(0)
            } else {
                invitesCard.cascade(0)
                roomContent.cascade(1)
            }
        }
        .animation(Motion.spring, value: live.room?.closed)
        .animation(Motion.quick, value: live.invites.count)
        .task { await friends.refresh() }
        .task { await live.watch() }
    }

    // MARK: — без входа и офлайн

    private var unavailable: some View {
        SystemSection(footer: OfflineFlag.isOn
            ? t("Выключи офлайн-режим, чтобы слушать вместе и переписываться.")
            : t("Войди в аккаунт Sonar: комнаты и сообщения живут на сервере.")) {
            SystemRow(icon: OfflineFlag.isOn ? .cloudOff : .lock,
                      title: OfflineFlag.isOn ? t("Офлайн: сообщество недоступно") : t("Нужен вход в аккаунт"))
        }
    }

    // MARK: — приглашения

    @ViewBuilder private var invitesCard: some View {
        ForEach(live.invites, id: \.roomId) { invite in
            SystemSection(footer: t("Войдёшь — у вас будет общая очередь, играет у всех одновременно.")) {
                SystemRow(icon: .userHeart, title: t("{name} зовёт тебя в комнату", ["name": invite.from]))
                RowDivider()
                HStack(spacing: 10) {
                    chip(t("Не сейчас"), on: false) { live.decline(invite.roomId) }
                    chip(t("Войти"), on: true) { Task { await live.accept(invite.roomId) } }
                    Spacer(minLength: 0)
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 10)
            }
        }
    }

    // MARK: — комната

    @ViewBuilder private var roomContent: some View {
        if let room = live.room, !room.closed {
            nowPlaying(room)
            membersCard(room)
            inviteCard(room)
            queueCard(room)
            // замер точности до сетевой части комнат (ROOMS §4.1) — нужен ПК с пультом
            if RemoteControl.shared.state != nil { RoomMeasureCard() }
        } else if live.room?.closed == true {
            SystemSection {
                SystemRow(icon: .close, title: t("Комната закрыта"))
                RowDivider()
                SystemButtonRow(icon: .plus, title: t("Создать комнату"), enabled: !live.busy) { createRoom() }
            }
        } else if !live.loaded {
            Text(live.listLoad.failed ? t("Нет связи с сервером Sonar") : t("Загружаю…"))
                .font(.system(size: 14)).foregroundStyle(Theme.textTertiary)
                .frame(maxWidth: .infinity).padding(.vertical, 24)
        } else {
            SystemSection(title: t("Своей комнаты пока нет"),
                          footer: t("Создай комнату и позови друзей: очередь общая, играет у всех в одно время.")) {
                SystemButtonRow(icon: .plus, title: t("Создать комнату"), enabled: !live.busy) { createRoom() }
            }
        }
    }

    private func createRoom() {
        live.dismissClosed()
        Task { _ = await live.create() }
    }

    private func nowPlaying(_ room: Room) -> some View {
        let current = room.queue.indices.contains(room.pos) ? live.tracks[room.queue[room.pos].ref] : nil
        let control = RoomCore.canControl(room, me)
        return SystemSection(title: roomTitle, footer: room.host == me
            ? t("Пульт у тебя: пауза и перемотка — у всех сразу")
            : t("Пультом управляет {name}", ["name": live.nameOf(room.host)])) {
            VStack(alignment: .leading, spacing: 12) {
                HStack(spacing: 14) {
                    CoverImage(url: current?.coverURL, cornerRadius: 12).frame(width: 72, height: 72)
                    VStack(alignment: .leading, spacing: 3) {
                        Text(current?.title ?? "—").font(.system(size: 17, weight: .semibold)).foregroundStyle(Theme.text).lineLimit(1)
                        Text(current?.artist ?? "").font(.system(size: 14)).foregroundStyle(Theme.textSecondary).lineLimit(1)
                    }
                    Spacer(minLength: 0)
                }
                TimelineView(.periodic(from: .now, by: 0.5)) { _ in
                    let duration = current?.durationMs ?? 0
                    let position = min(duration, RoomCore.anchorPosition(room, serverNow: live.now()))
                    VStack(spacing: 6) {
                        ProgressView(value: Double(position), total: Double(max(1, duration))).tint(Theme.accent)
                        HStack {
                            Text("\(Self.clock(position)) / \(Self.clock(duration))")
                                .font(.system(size: 12).monospacedDigit()).foregroundStyle(Theme.textTertiary)
                            Spacer()
                            HStack(spacing: 8) {
                                CircleButton(icon: .prev, size: 38, iconSize: 18, label: t("Предыдущий трек")) { act(.prev) }
                                CircleButton(icon: room.playing ? .pause : .play, size: 44, iconSize: 20, filled: true,
                                             label: room.playing ? t("Пауза") : t("Играть")) {
                                    // паузу ставим на позиции по часам сервера в момент нажатия, а не на последней отрисованной
                                    let now = min(duration > 0 ? duration : .max, RoomCore.anchorPosition(room, serverNow: live.now()))
                                    act(room.playing ? .pause(position: now) : .play(position: nil))
                                }
                                .disabled(room.host != me)
                                .opacity(control && room.host != me ? 0.4 : 1)
                                CircleButton(icon: .next, size: 38, iconSize: 18, label: t("Следующий трек")) { act(.next) }
                            }
                            .disabled(!control)
                            .opacity(control ? 1 : 0.4)
                        }
                    }
                }
                if RoomPlan.canResync(room, me: me) {
                    // слушатель уехал от ведущего (пауза, звонок, плохая сеть) — встать на его позицию сейчас, не ждать подстройки
                    chip(t("Синхронизировать"), on: false) { live.resyncNow() }
                }
            }
            .padding(16)
        }
    }

    private func membersCard(_ room: Room) -> some View {
        let manage = RoomCore.canManageRoles(room, me)
        return SystemSection(title: "\(t("Участники")) · \(room.members.count) / \(capacity(room))",
                             footer: t("Звук у каждого свой: эквалайзер и эффекты не синхронизируются, скорость в комнате — всегда 1×.")) {
            ForEach(Array(room.members.enumerated()), id: \.element.username) { index, member in
                if index > 0 { RowDivider() }
                memberRow(room, member, manage: manage)
            }
            RowDivider()
            if me == room.host {
                SystemButtonRow(icon: .close, title: t("Закрыть комнату"), tint: Theme.danger) { act(.close) }
            } else {
                SystemButtonRow(icon: .close, title: t("Выйти из комнаты"), tint: Theme.danger) { live.leave() }
            }
        }
    }

    private func memberRow(_ room: Room, _ member: RoomMember, manage: Bool) -> some View {
        let name = live.nameOf(member.username)
        let role = RoomCore.mainRole(room, member.username).map { t($0.title) } ?? ""
        let handedOver = room.host == member.username && room.leader != member.username
        return VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 12) {
                Text(String(name.prefix(1)).uppercased())
                    .font(.system(size: 15, weight: .bold))
                    .foregroundStyle(Theme.textSecondary)
                    .frame(width: 36, height: 36)
                    .background(Theme.raisedHigh, in: Circle())
                VStack(alignment: .leading, spacing: 2) {
                    Text(name).font(.system(size: 16, weight: .medium)).foregroundStyle(Theme.text)
                    Text(handedOver ? "\(role) · \(t("пульт отдан"))" : role)
                        .font(.system(size: 13)).foregroundStyle(Theme.textTertiary)
                }
                Spacer(minLength: 0)
            }
            if manage && member.username != room.leader {
                HStack(spacing: 8) {
                    chip(t("Отдать пульт"), on: false) { act(.leaderSet(username: member.username)) }
                    if member.username != room.host {
                        let dj = room.djs.contains(member.username)
                        chip(t("Диджей"), on: dj) { act(.djSet(username: member.username, on: !dj)) }
                    }
                }
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 10)
        .background(member.username == me ? Theme.accentSoft : .clear)
    }

    private func inviteCard(_ room: Room) -> some View {
        let friendsList = invitable(room)
        return SystemSection(title: t("Позвать друга")) {
            if room.members.count >= capacity(room) {
                SystemRow(title: t("В комнате нет мест"))
            } else if friendsList.isEmpty {
                SystemRow(title: t("Позвать некого: все друзья уже здесь или список пуст"))
            } else {
                ForEach(Array(friendsList.enumerated()), id: \.element.username) { index, friend in
                    if index > 0 { RowDivider() }
                    let name = friend.displayName.isEmpty ? friend.username : friend.displayName
                    HStack(spacing: 12) {
                        Text(String(name.prefix(1)).uppercased())
                            .font(.system(size: 15, weight: .bold))
                            .foregroundStyle(Theme.textSecondary)
                            .frame(width: 36, height: 36)
                            .background(Theme.raisedHigh, in: Circle())
                        Text(name).font(.system(size: 16, weight: .medium)).foregroundStyle(Theme.text).lineLimit(1)
                        Spacer(minLength: 0)
                        chip(t("Позвать"), on: false) { Task { await live.invite(friend.username, name: name) } }
                    }
                    .padding(.horizontal, 16)
                    .padding(.vertical, 8)
                }
            }
        }
    }

    private func queueCard(_ room: Room) -> some View {
        let edit = RoomCore.canEditQueue(room, me)
        let control = RoomCore.canControl(room, me)
        return SystemSection(title: t("Очередь комнаты")) {
            SystemButtonRow(icon: .plus, title: edit ? t("Добавить, что играет у меня") : t("Предложить, что играет у меня"),
                            enabled: engine.current != nil) {
                guard let ref = engine.current?.ref else { return }
                act(edit ? .queueAdd(ref: ref) : .suggest(ref: ref))
            }
            ForEach(live.suggestions, id: \.self) { suggestion in
                RowDivider()
                suggestionRow(suggestion, edit: edit)
            }
            ForEach(Array(room.queue.enumerated()), id: \.offset) { index, item in
                RowDivider()
                queueRow(room, index: index, item: item, edit: edit, control: control)
            }
        }
    }

    private func suggestionRow(_ suggestion: RoomSuggestion, edit: Bool) -> some View {
        let track = live.tracks[suggestion.ref]
        return HStack(spacing: 12) {
            VStack(alignment: .leading, spacing: 2) {
                Text(track?.title ?? suggestion.ref).font(.system(size: 15, weight: .medium)).foregroundStyle(Theme.text).lineLimit(1)
                let by = t("{name} предлагает", ["name": live.nameOf(suggestion.by)])
                Text(track.map { "\(by) · \($0.artist)" } ?? by)
                    .font(.system(size: 12)).foregroundStyle(Theme.textTertiary).lineLimit(1)
            }
            Spacer(minLength: 0)
            if edit { chip(t("В очередь"), on: false) { live.resolveSuggestion(suggestion, toQueue: true) } }
            Button { live.resolveSuggestion(suggestion, toQueue: false) } label: {
                SonarIcon(.close, size: 16).foregroundStyle(Theme.textTertiary).frame(width: 32, height: 32)
            }
            .buttonStyle(PressableStyle(scale: 0.85))
            .accessibilityLabel(t("Не надо"))
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 8)
    }

    private func queueRow(_ room: Room, index: Int, item: RoomItem, edit: Bool, control: Bool) -> some View {
        let track = live.tracks[item.ref]
        return HStack(spacing: 12) {
            Button {
                act(.jump(index: index))
            } label: {
                HStack(spacing: 12) {
                    CoverImage(url: track?.coverURL, cornerRadius: 8).frame(width: 40, height: 40)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(track?.title ?? item.ref).font(.system(size: 15, weight: .medium)).foregroundStyle(Theme.text).lineLimit(1)
                        Text("\(track?.artist ?? "") · \(item.addedBy == me ? t("Ты") : live.nameOf(item.addedBy))")
                            .font(.system(size: 12)).foregroundStyle(Theme.textTertiary).lineLimit(1)
                    }
                    Spacer(minLength: 0)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle(scale: 0.99))
            .disabled(!control || index == room.pos)
            if edit && index != room.pos {
                Button { act(.queueRemove(index: index)) } label: {
                    SonarIcon(.close, size: 16).foregroundStyle(Theme.textTertiary).frame(width: 32, height: 32)
                }
                .buttonStyle(PressableStyle(scale: 0.85))
                .accessibilityLabel(t("Убрать"))
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 8)
        .background(index == room.pos ? Theme.accentSoft : .clear)
        .opacity(index < room.pos ? 0.55 : 1)
    }

    private func chip(_ title: String, on: Bool, action: @escaping @MainActor () -> Void) -> some View {
        Button(action: action) {
            Text(title)
                .font(.system(size: 13, weight: .semibold))
                .foregroundStyle(on ? Theme.text : Theme.textSecondary)
                .padding(.horizontal, 12)
                .frame(height: 30)
                .background(on ? Theme.accentSoft : .clear, in: Capsule())
                .overlay(Capsule().strokeBorder(on ? .clear : Theme.line))
        }
        .buttonStyle(PressableStyle(scale: 0.95))
    }

    private func act(_ op: RoomOp) {
        live.op(op)
        Haptics.select()
    }

    private static func clock(_ ms: Int) -> String {
        let s = ms / 1000
        return "\(s / 60):\(String(format: "%02d", s % 60))"
    }
}
