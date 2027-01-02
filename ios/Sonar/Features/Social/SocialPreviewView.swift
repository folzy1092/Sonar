import SwiftUI

/// «Комнаты» — совместное прослушивание (ПК `pages/SocialPage.svelte` + `pages/social/RoomView.svelte`).
/// Экран только рисует и отдаёт операции в `RoomLive` (предсказание сразу, правда — от сервера); кнопки видны всем,
/// работают по правам роли зрителя (`RoomCore.canControl` и т. д.). Имя типа осталось от предпросмотра: на него
/// ссылается экран приватности. Без входа и в офлайне — только подсказка.
struct SocialPreviewView: View {
    @Environment(\.scenePhase) private var scenePhase
    @Environment(PlaybackEngine.self) private var engine
    @State private var live = RoomLive.shared
    @State private var friends = FriendsStore.shared
    @State private var clearTarget: Room?
    @State private var removal: RoomLive.Removal?
    var invitePeer: String? = nil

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
                if let songs = live.roomSongs { RoomSongsCard(live: live, preview: songs).id(songs.id) }
                invitesCard.cascade(0)
                if live.entry == nil { roomContent.cascade(1) }
            }
        }
        .animation(Motion.spring, value: live.room?.closed)
        .animation(Motion.quick, value: live.invites.count)
        .task { await friends.refresh() }
        .task { await live.watch() }
        .confirmationDialog(t("Очистить очередь комнаты?"),
                            isPresented: Binding(get: { clearTarget != nil }, set: { if !$0 { clearTarget = nil } }),
                            titleVisibility: .visible, presenting: clearTarget) { target in
            Button(t("Очистить очередь"), role: .destructive) {
                guard let current = live.room, current.id == target.id, current.rev == target.rev,
                      current.queue == target.queue, RoomCore.can(current, me, .queueClear) else { return }
                act(.queueClear)
            }
            Button(t("Отмена"), role: .cancel) {}
        } message: { _ in
            Text(t("Музыка остановится у всех. Участники останутся в комнате."))
        }
        .confirmationDialog(t("Исключить из комнаты"),
                            isPresented: Binding(get: { removal != nil }, set: { if !$0 { removal = nil } }),
                            titleVisibility: .visible, presenting: removal) { target in
            Button(t("Исключить из комнаты"), role: .destructive) {
                Task { await live.removeMember(target) }
            }
            Button(t("Отмена"), role: .cancel) {}
        } message: { target in
            Text(t("Чтобы вернуться, @{name} понадобится новое приглашение", ["name": target.username]))
        }
        .onChange(of: live.room?.id) { _, _ in removal = nil }
        .onChange(of: me) { _, _ in removal = nil }
    }

    // MARK: — без входа и офлайн

    private var unavailable: some View {
        SystemSection(footer: OfflineFlag.isOn
            ? t("Выключи офлайн-режим, чтобы слушать вместе и переписываться.")
            : t("Войди в аккаунт Sonar: комнаты и сообщения живут на сервере.")) {
            SystemRow(icon: OfflineFlag.isOn ? .cloudOff : .lock,
                      title: OfflineFlag.isOn ? t("Офлайн: сообщество недоступно") : t("Нужен вход в аккаунт"))
            VisualAccountEntry().padding(.horizontal, Sp.s4)
        }
    }

    // MARK: — приглашения

    @ViewBuilder private var invitesCard: some View {
        if let entry = live.entry {
            RoomEntryCard(live: live, entry: entry).id(entry.id)
        }
        ForEach(live.entry == nil ? live.invites.filter { $0.roomId != live.joining?.roomId } : [], id: \.roomId) { invite in
            SystemSection(footer: t("Войдёшь — у вас будет общая очередь, играет у всех одновременно.")) {
                SystemRow(icon: .userHeart, title: t("{name} зовёт тебя в комнату", ["name": invite.from]))
                RowDivider()
                HStack(spacing: 10) {
                    chip(t("Не сейчас"), on: false) { live.decline(invite.roomId) }
                    chip(t("Войти"), on: true) {
                        let account = me
                        Task {
                            guard live.me == account, live.invites.contains(invite) else { return }
                            await live.accept(invite.roomId)
                        }
                    }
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
            if room.host == me {
                RoomAccessCard(live: live, id: room.id, account: me).id(room.id + ":" + me)
            }
            inviteCard(room)
            queueCard(room)
            // замер точности до сетевой части комнат (ROOMS §4.1) — нужен ПК с пультом
            if RemoteControl.shared.state != nil { RoomMeasureCard() }
        } else if live.room?.closed == true {
            RoomSeedCard(live: live, invitePeer: invitePeer, title: t("Комната закрыта"))
                .id(live.me)
        } else if !live.loaded {
            Text(live.listLoad.failed ? t("Нет связи с сервером Sonar") : t("Загружаю…"))
                .font(.system(size: 14)).foregroundStyle(Theme.textTertiary)
                .frame(maxWidth: .infinity).padding(.vertical, 24)
        } else {
            RoomSeedCard(live: live, invitePeer: invitePeer, title: t("Своей комнаты пока нет"))
                .id(live.me)
        }
    }

    private func nowPlaying(_ room: Room) -> some View {
        let current = room.queue.indices.contains(room.pos) ? live.tracks[room.queue[room.pos].ref] : nil
        let control = RoomCore.canControl(room, me)
        let hint = room.host == me ? t("Пульт у тебя: пауза и перемотка — у всех сразу")
            : t("Пауза действует только у тебя.")
        return SystemSection(title: roomTitle, footer: hint) {
            VStack(alignment: .leading, spacing: 12) {
                HStack(spacing: 14) {
                    CoverImage(url: current?.coverURL, cornerRadius: 12).frame(width: 72, height: 72)
                    VStack(alignment: .leading, spacing: 3) {
                        Text(current?.title ?? "—").font(.system(size: 17, weight: .semibold)).foregroundStyle(Theme.text).lineLimit(1)
                        Text(current?.artist ?? "").font(.system(size: 14)).foregroundStyle(Theme.textSecondary).lineLimit(1)
                    }
                    Spacer(minLength: 0)
                }
                TimelineView(ScreenTicks(active: scenePhase == .active && room.playing, interval: 0.5)) { _ in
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
                                    .disabled(!control).opacity(control ? 1 : 0.4)
                                CircleButton(icon: live.effectivePlaying ? .pause : .play, size: 44, iconSize: 20, filled: true,
                                             label: live.effectivePlaying ? t("Пауза") : t("Играть")) {
                                    live.transport(.toggle)
                                    Haptics.select()
                                }
                                .disabled(room.queue.isEmpty)
                                CircleButton(icon: .next, size: 38, iconSize: 18, label: t("Следующий трек")) { act(.next) }
                                    .disabled(!control).opacity(control ? 1 : 0.4)
                            }
                        }
                    }
                }
                if RoomPlan.canResync(room, me: me) {
                    if live.localPaused || !room.playing {
                        Text(live.localPaused ? t("Пауза у тебя") : t("Хост поставил на паузу"))
                            .font(.subheadline).foregroundStyle(Theme.textSecondary)
                    }
                    chip(live.localPaused ? t("Вернуться в эфир") : t("Синхронизировать"), on: live.localPaused) {
                        live.resyncNow()
                    }
                }
                Divider().overlay(Theme.line)
                RoomSpeedControl(live: live)
            }
            .padding(16)
        }
    }

    private func membersCard(_ room: Room) -> some View {
        let manage = RoomCore.canManageRoles(room, me)
        return SystemSection(title: "\(t("Участники")) · \(room.members.count) / \(capacity(room))",
                             footer: t("Эквалайзер, эффекты и громкость у каждого свои.")) {
            if room.hasChoices, let next = room.nextEntry, let id = next.entryID, !id.isEmpty {
                readiness(room, next: next, id: id)
                RowDivider()
            }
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

    private func readiness(_ room: Room, next: RoomItem, id: String) -> some View {
        let current = room.members.first { $0.username == me }?.nextReady
        return VStack(alignment: .leading, spacing: 8) {
            Text(t("Следующий трек")).font(.caption).foregroundStyle(Theme.textSecondary)
            Text(live.tracks[next.ref]?.title ?? "…").font(.body.weight(.medium))
                .foregroundStyle(Theme.text).lineLimit(2)
            ViewThatFits(in: .horizontal) {
                HStack { answers(room, id: id, current: current) }.fixedSize(horizontal: true, vertical: false)
                VStack(alignment: .leading) { answers(room, id: id, current: current) }
            }
            .disabled(!live.queueConfirmed)
            Text(t("Твой ответ видят участники. Если кто-то не может слушать, остальные продолжают."))
                .font(.footnote).foregroundStyle(Theme.textSecondary).fixedSize(horizontal: false, vertical: true)
            if live.limit.blend && (room.host == me || room.blend != nil) {
                Divider().overlay(Theme.line)
                TimelineView(ScreenTicks(active: scenePhase == .active && room.playing, interval: 1)) { _ in
                    roomBlend(room)
                }
            }
        }
        .padding(16)
    }

    private func roomBlend(_ room: Room) -> some View {
        let host = room.host == me
        let issue = host ? live.blendIssue(room) : nil
        return VStack(alignment: .leading, spacing: 8) {
            Text(t("Сведение")).font(.subheadline.weight(.medium)).foregroundStyle(Theme.text)
            if let plan = room.blend {
                if plan.stage == "armed" {
                    Text(t("Переход согласован · {s} с", ["s": (Double(plan.duration) / 1000).formatted()]))
                } else if plan.stage == "unavailable" {
                    Text(t("Не все устройства могут воспроизвести переход. Треки пойдут по очереди."))
                } else {
                    Text(t("Готовы к сведению · {n} из {total}", ["n": String(plan.ready.count), "total": String(room.members.count)]))
                }
            }
            if host {
                if let issue, room.blend == nil || room.blend?.stage == "preparing" { Text(issue) }
                if let plan = room.blend {
                    if plan.stage == "preparing" {
                        chip(t("Свести треки"), on: false) { live.blend(.start, in: room) }
                            .disabled(issue != nil || !room.members.allSatisfy { plan.ready.contains($0.username) })
                    }
                    chip(t("Без сведения"), on: false) { live.blend(.cancel, in: room) }
                        .disabled(!live.queueConfirmed)
                } else {
                    chip(t("Подготовить сведение на 6 с"), on: false) { live.blend(.offer, in: room) }
                        .disabled(issue != nil)
                }
            }
        }
        .font(.footnote).foregroundStyle(Theme.textSecondary).fixedSize(horizontal: false, vertical: true)
    }

    @ViewBuilder private func answers(_ room: Room, id: String, current: Bool?) -> some View {
        ForEach([true, false], id: \.self) { answer in
            chip(answer ? t("Готов слушать") : t("Не могу слушать"), on: current == answer) {
                act(.queueReady(entryID: id, ready: current == answer ? nil : answer), from: room)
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
                    if room.hasChoices {
                        if member.queueEditor == true && RoomCore.mainRole(room, member.username) == .listener {
                            Text(t("Правка очереди")).font(.caption).foregroundStyle(Theme.textSecondary)
                        }
                        if room.nextEntry?.entryID != nil, let ready = member.nextReady {
                            Text(ready ? t("Готов слушать") : t("Не могу слушать"))
                                .font(.caption).foregroundStyle(Theme.textSecondary)
                        }
                    }
                }
                Spacer(minLength: 0)
                if manage && live.canRemoveMembers && member.username != room.host {
                    Button {
                        removal = live.removalTarget(member.username)
                    } label: {
                        SonarIcon(.close, size: 16).foregroundStyle(Theme.danger).frame(width: 44, height: 44)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(PressableStyle())
                    .disabled(!live.queueConfirmed || live.removing != nil)
                    .accessibilityLabel(t("Исключить из комнаты"))
                    .accessibilityValue(member.username)
                }
            }
            if manage {
                HStack(spacing: 8) {
                    if member.username != room.leader {
                        chip(t("Отдать пульт"), on: false) { act(.leaderSet(username: member.username)) }
                    }
                    if member.username != room.host {
                        let dj = room.djs.contains(member.username)
                        chip(t("Диджей"), on: dj) { act(.djSet(username: member.username, on: !dj)) }
                    }
                }
                if room.hasChoices, member.username != room.host,
                   member.queueEditor == true || RoomCore.mainRole(room, member.username) == .listener {
                    chip(t("Правка очереди"), on: member.queueEditor == true) {
                        act(.queueEditorSet(username: member.username, on: member.queueEditor != true), from: room)
                    }
                    .accessibilityLabel(t("Правка очереди для {name}", ["name": name]))
                    .disabled(!live.queueConfirmed)
                }
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 10)
        .background(member.username == me ? Theme.accentSoft : .clear)
    }

    private func inviteCard(_ room: Room) -> some View {
        let available = invitable(room)
        let friendsList = available.filter { $0.username == invitePeer } + available.filter { $0.username != invitePeer }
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
            if RoomCore.can(room, me, .queueClear), !room.queue.isEmpty || room.playing {
                SystemButtonRow(icon: .trash, title: t("Очистить очередь"),
                                subtitle: live.queueConfirmed ? nil : t("Дождись подтверждения очереди."),
                                tint: Theme.danger, enabled: live.queueConfirmed) { clearTarget = room }
                RowDivider()
            }
            let current = engine.current
            let action = current.flatMap { live.trackAction($0) }
            SystemButtonRow(icon: .plus, title: edit ? t("Добавить, что играет у меня") : t("Предложить, что играет у меня"),
                            enabled: !PrivateSession.shared.active && action != nil) {
                guard !PrivateSession.shared.active, let action, let current, engine.current?.ref == current.ref else { return }
                if live.submitTrack(current, using: action) { Haptics.select() }
            }
            ForEach(live.suggestions, id: \.self) { suggestion in
                RowDivider()
                suggestionRow(suggestion, edit: edit)
            }
            ForEach(Array(room.queue.enumerated()), id: \.offset) { index, item in
                RowDivider()
                queueRow(room, index: index, item: item, edit: edit, control: control)
                if room.hasChoices, index > room.pos, let id = item.entryID, !id.isEmpty {
                    voteRow(room, index: index, id: id, edit: edit)
                }
            }
        }
    }

    private func voteRow(_ room: Room, index: Int, id: String, edit: Bool) -> some View {
        let count = room.members.filter { $0.voteEntry == id }.count
        let voted = room.members.first { $0.username == me }?.voteEntry == id
        let title = live.tracks[room.queue[index].ref]?.title ?? String(index + 1)
        return HStack(spacing: 12) {
            Button {
                act(.queueVote(entryID: id, on: !voted), from: room)
            } label: {
                HStack(spacing: 6) {
                    SonarIcon(.heart, filled: voted, size: 16)
                    Text(String(count)).font(.subheadline.monospacedDigit())
                }
                .foregroundStyle(voted ? Theme.accent : Theme.textSecondary)
                .frame(minWidth: 44, minHeight: 44).contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle())
            .accessibilityLabel(t("Голос за следующий трек «{track}». Всего голосов {count}",
                                  ["track": title, "count": String(count)]))
            .accessibilityAddTraits(voted ? .isSelected : [])
            if edit && index > room.pos + 1 {
                chip(t("Поставить следующим"), on: false) {
                    act(.queueMove(from: index, to: room.pos + 1), from: room)
                }
            }
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 16)
        .disabled(!live.queueConfirmed)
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
                act(.jump(index: index), from: room)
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
                Button { act(.queueRemove(index: index), from: room) } label: {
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
                .padding(.vertical, 6)
                .frame(minHeight: 30)
                .background(on ? Theme.accentSoft : .clear, in: Capsule())
                .overlay(Capsule().strokeBorder(on ? .clear : Theme.line))
                .frame(minHeight: 44).contentShape(Rectangle())
        }
        .buttonStyle(PressableStyle(scale: 0.95))
        .accessibilityAddTraits(on ? .isSelected : [])
    }

    private func act(_ op: RoomOp, from snapshot: Room? = nil) {
        if let snapshot, snapshot.id != live.room?.id || snapshot.rev != live.room?.rev { return }
        live.op(op)
        Haptics.select()
    }

    private static func clock(_ ms: Int) -> String {
        let s = ms / 1000
        return "\(s / 60):\(String(format: "%02d", s % 60))"
    }
}

/// Один и тот же регулятор в комнате и в полном плеере. На сервер уходит одно значение при отпускании.
struct RoomSpeedControl: View {
    let live: RoomLive
    @State private var preview: Double?

    static func value(_ speed: Double) -> String {
        String(format: "%.2f×", locale: currentLang().locale, speed)
    }

    var body: some View {
        if let room = live.room, !room.closed {
            VStack(alignment: .leading, spacing: 6) {
                Text(t("В комнате {speed}", ["speed": Self.value(preview ?? room.sharedSpeed)]))
                    .font(.headline.monospacedDigit()).foregroundStyle(Theme.text)
                if let reason = live.speedRestriction {
                    Text(reason).font(.subheadline).foregroundStyle(Theme.textSecondary)
                } else {
                    DrumRuler(value: room.sharedSpeed, range: 0.5 ... 2, step: 0.01, medium: 5, major: 25,
                              label: { Self.value($0) }, reset: 1, onPreview: { preview = $0 }) { value in
                        guard live.room?.id == room.id, live.room?.rev == room.rev else { return }
                        live.transport(.speed((value * 100).rounded() / 100))
                    }
                    .id(room.rev)
                    .accessibilityLabel(t("Скорость"))
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .onChange(of: room.rev) { _, _ in preview = nil }
        }
    }
}

/// Сохраняем именно проверенные вхождения. Разбиение ограничивает высоту карточки.
private struct RoomSongsCard: View {
    @Environment(Router.self) private var router
    @Environment(ChromeState.self) private var chrome
    let live: RoomLive
    let preview: RoomSelection.Preview
    @State private var page = 0

    var body: some View {
        let title = t("Треки из комнаты")
        let pages = (preview.songs.count + 4) / 5
        let start = min(page * 5, preview.songs.count)
        SystemSection(title: "\(title) · \(preview.songs.count)",
                      footer: t("Доступные тебе треки из общей очереди. Подборку можно сохранить в новый плейлист.")) {
            if preview.changed {
                SystemRow(icon: .info, title: t("Состав изменился. Проверь список перед сохранением."))
                RowDivider()
            }
            ForEach(Array(preview.songs.dropFirst(start).prefix(5)), id: \.ref) { song in
                SystemRow(title: song.title, subtitle: song.artist)
                RowDivider()
            }
            if pages > 1 {
                HStack {
                    Button(t("Назад")) { page -= 1 }.disabled(page == 0)
                    Spacer()
                    Text("\(page + 1) / \(pages)").monospacedDigit().foregroundStyle(Theme.textSecondary)
                    Spacer()
                    Button(t("Далее")) { page += 1 }.disabled(page + 1 >= pages)
                }
                .buttonStyle(PressableStyle()).foregroundStyle(Theme.text)
                .padding(.horizontal, 16).frame(minHeight: 44)
                RowDivider()
            }
            SystemButtonRow(icon: .plus, title: t("Сохранить подборку")) {
                live.saveSongs(preview.id) { tracks in
                    SaveToMine.save(name: title, tracks: tracks, router: router,
                                    stillCurrent: { live.roomSongs?.id == preview.id }) { id in
                        router.push(.sonarPlaylist(id: id), on: chrome.tab, chrome: chrome)
                    } != nil
                }
            }
            RowDivider()
            SystemButtonRow(icon: .close, title: t("Закрыть")) { live.dismissSongs(preview.id) }
        }
    }
}

/// В чате и в списке комнат показываем один и тот же состав до отправки.
private struct RoomSeedCard: View {
    @Environment(PlaybackEngine.self) private var engine
    let live: RoomLive
    let invitePeer: String?
    let title: String
    @State private var preview: RoomSeed?
    @State private var attempt: RoomSeed?
    @State private var sending: Task<Void, Never>?
    @State private var trackTitle = ""
    @State private var changed = false

    private func capture(_ mode: RoomSeed.Mode) -> RoomSeed {
        RoomSeed(engine.currentSnapshot(), playing: engine.isPlaying, generation: engine.roomSelectionGeneration, mode: mode)
    }

    private func select(_ mode: RoomSeed.Mode) {
        guard !live.busy else { return }
        preview = capture(mode)
        trackTitle = engine.current?.title ?? ""
        attempt = nil
        changed = false
    }

    private func submit(_ preview: RoomSeed) {
        guard !live.busy else { return }
        let fresh = capture(preview.mode)
        guard preview.sameSelection(as: fresh) else {
            select(preview.mode)
            changed = true
            return
        }
        // После потери ответа повторяем тот же манифест, включая позицию.
        let sent = attempt ?? fresh
        attempt = sent
        sending = Task {
            _ = await live.create(invite: invitePeer.map { [$0] } ?? [], seed: sent, onClosed: {
                attempt = nil
                self.preview = capture(sent.mode)
            }) {
                sent.sameSelection(as: capture(sent.mode))
            }
        }
    }

    @ViewBuilder private func choice(_ mode: RoomSeed.Mode, _ label: String, seed: RoomSeed) -> some View {
        Button {
            if seed.mode != mode { select(mode) }
        } label: {
            SystemRow(icon: seed.mode == mode ? .check : nil, title: label,
                      tint: seed.mode == mode ? Theme.accent : nil)
        }
        .buttonStyle(PressableStyle(scale: 0.99))
        .accessibilityAddTraits(seed.mode == mode ? .isSelected : [])
        .disabled(live.busy)
    }

    private func summary(_ seed: RoomSeed) -> String {
        var lines: [String] = []
        if changed { lines.append(t("Очередь изменилась. Проверь выбор ещё раз.")) }
        if seed.mode != .empty {
            lines.append(t("В очереди {n} из 1000", ["n": String(seed.refs.count)]))
            if seed.currentAvailable {
                let seconds = seed.positionMs / 1000
                lines.append("\(seed.pos + 1). \(trackTitle) · \(seconds / 60):\(String(format: "%02d", seconds % 60))")
            }
            if seed.skipped > 0 {
                lines.append(t("Пропущено локальных и недоступных треков · {n}", ["n": String(seed.skipped)]))
            }
            if !seed.valid { lines.append(t("Проверь очередь и позицию трека.")) }
        }
        lines.append(seed.playing ? t("Воспроизведение продолжится в комнате.") : t("Комната откроется на паузе."))
        return lines.joined(separator: "\n")
    }

    var body: some View {
        SystemSection(title: title) {
            if let seed = preview {
                if let invitePeer {
                    SystemRow(icon: .userHeart, title: t("Пригласим {name}", ["name": invitePeer]))
                    RowDivider()
                }
                if engine.current != nil && !engine.inRoom || seed.mode != .empty {
                    choice(.all, t("Вся очередь"), seed: seed)
                    RowDivider()
                    choice(.current, t("Только текущий трек"), seed: seed)
                    RowDivider()
                    choice(.empty, t("Пустая комната"), seed: seed)
                    RowDivider()
                }
                SystemRow(icon: .queue, title: seed.mode == .empty ? t("Пустая комната") : t("Очередь комнаты"),
                          subtitle: summary(attempt ?? seed))
                RowDivider()
                SystemButtonRow(icon: .plus, title: live.busy ? t("Загружаю…") :
                                (attempt == nil ? t("Создать комнату") : t("Повторить")),
                                enabled: !live.busy && seed.valid) { submit(seed) }
            }
        }
        .onAppear { if preview == nil { select(engine.current == nil || engine.inRoom ? .empty : .all) } }
        .onChange(of: live.busy) { _, busy in
            if !busy && preview == nil { select(engine.current == nil || engine.inRoom ? .empty : .all) }
        }
        .onDisappear {
            sending?.cancel()
            sending = nil
        }
    }
}

private struct RoomPasswordField: View {
    @Binding var password: String

    var body: some View {
        SecureField(t("Пароль комнаты"), text: $password)
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            .privacySensitive()
            .padding(16)
            .onDisappear { password = "" }
        if !password.isEmpty && !RoomAccess.valid(password) {
            Text(t("Введи от 1 до 128 символов. Одних пробелов недостаточно."))
                .sonarFont(.meta).foregroundStyle(Theme.textSecondary).padding(.horizontal, 16)
        }
    }
}

private struct RoomEntryCard: View {
    let live: RoomLive
    let entry: RoomLive.Entry
    @State private var password = ""

    var body: some View {
        SystemSection(title: t("{name} зовёт тебя в комнату", ["name": entry.invite.from]), footer: entry.message) {
            if entry.needsPassword {
                RoomPasswordField(password: $password)
                RowDivider()
            }
            SystemButtonRow(icon: .lock, title: entry.submitting ? t("Загружаю…") : entry.needsPassword ? t("Войти") : t("Повторить"),
                            enabled: !entry.needsPassword || RoomAccess.valid(password)) {
                let value = password
                password = ""
                Task { await live.submitEntry(entry, password: value) }
            }
            RowDivider()
            SystemButtonRow(title: t("Отмена")) {
                password = ""
                live.cancelEntry(entry)
            }
        }
        .disabled(entry.submitting)
    }
}

private struct RoomAccessCard: View {
    let live: RoomLive
    let id: String
    let account: String
    @State private var access: RoomAccess?
    @State private var password = ""
    @State private var message: String?
    @State private var pending = false
    @State private var removal: RoomAccess?
    @State private var unsupported = false

    var body: some View {
        Group {
            if !unsupported {
                SystemSection(title: t("Вход в комнату"), footer: message) {
                    if let access {
                        SystemToggle(icon: .lock, title: t("Приостановить вход"), isOn: Binding(
                            get: { access.paused },
                            set: { value in Task { await update(.pause(access.version, value)) } }
                        ))
                        RowDivider()
                        RoomPasswordField(password: $password)
                        SystemButtonRow(title: access.passwordRequired ? t("Заменить пароль комнаты") : t("Задать пароль комнаты"),
                                        enabled: RoomAccess.valid(password)) {
                            let value = password
                            password = ""
                            Task { await update(.password(access.version, value)) }
                        }
                        if access.passwordRequired {
                            RowDivider()
                            SystemButtonRow(title: t("Убрать пароль комнаты"), tint: Theme.danger) {
                                removal = access
                            }
                        }
                    } else if pending || message == nil {
                        SystemRow(icon: .lock, title: t("Загружаю…"))
                    } else {
                        SystemButtonRow(title: t("Повторить")) { Task { await update(nil) } }
                    }
                }
                .disabled(pending)
                .confirmationDialog(t("Приглашённые смогут войти без пароля. Убрать его?"),
                                    isPresented: Binding(get: { removal != nil }, set: { if !$0 { removal = nil } }),
                                    titleVisibility: .visible, presenting: removal) { target in
                    Button(t("Убрать пароль комнаты"), role: .destructive) {
                        password = ""
                        Task { await update(.removePassword(target.version)) }
                    }
                    Button(t("Отмена"), role: .cancel) {}
                }
            }
        }
        .task { await update(nil) }
    }

    private func update(_ change: RoomAccess.Change?) async {
        guard !pending else { return }
        pending = true
        defer { pending = false }
        message = nil
        do {
            access = try await live.hostAccess(id, account: account, change: change)
        } catch is CancellationError {
            return
        } catch {
            let api = error as? APIError
            if api?.status == 404 || api?.status == 405 {
                unsupported = true
                return
            }
            if api?.code == "stale" {
                password = ""
                access = try? await live.hostAccess(id, account: account, change: nil)
            }
            message = RoomAccess.message(api?.code ?? "")
        }
    }
}
