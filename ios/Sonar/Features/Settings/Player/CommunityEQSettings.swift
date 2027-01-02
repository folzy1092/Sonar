import SwiftUI

/// Отдельно от вкладки «Вместе»: в настройках пока только каталог эквалайзера.
struct CommunitySettingsView: View {
    var body: some View {
        SettingsScreen(title: t("Сообщество")) {
            SettingsSection {
                NavigationLink {
                    CommunityEQSettingsView()
                } label: {
                    SettingsRowLabel(icon: "slider.vertical.3", title: t("Эквалайзер"))
                }
                .buttonStyle(PressableStyle(scale: 0.99))
            }
        }
    }
}

@MainActor
struct CommunityEQSettingsView: View {
    /// Если открыт из шторки, публикуется именно текущая рабочая кривая, не предпросмотр удерживаемого пресета.
    var fromEqualizer = false
    var draft: CommunityEQDraft? = nil

    @Environment(\.dismiss) private var dismiss
    @Environment(SettingsStore.self) private var settings
    @Environment(PlaybackEngine.self) private var engine
    @State private var account = AccountStore.shared
    @State private var local = CommunityEQSnapshots.shared
    @State private var items: [CommunityEQItem] = []
    @State private var cursor: String?
    @State private var loaded: Context?
    @State private var gate = CommunityEQRequestGate()
    @State private var busy = false
    @State private var error: String?
    @State private var publication: [Double]?
    @State private var name = ""
    @State private var remove: CommunityEQItem?
    @State private var confirmRemoval = false

    private struct Context: Equatable, Sendable {
        let scope: String?
        let epoch: Int
        let base: URL?
        let offline: Bool
    }

    private enum Action: Sendable {
        case load(before: String?)
        case add(String)
        case publish(String, [Double])
        case unpublish(String)
    }

    static func scope(_ account: AccountStore) -> String? {
        if case .account(let key) = account.smartPlaylistScope { return key }
        return nil
    }

    static func owner(_ account: AccountStore) -> CommunityEQOwner? {
        scope(account).map { CommunityEQOwner(scope: $0, epoch: account.buildAccessSessionEpoch) }
    }

    private var publishableCurve: [Double]? {
        if fromEqualizer { return draft?.curve(for: Self.owner(account)) }
        let curve = engine.eqGains
        return CommunityEQCore.validGains(curve) ? curve : nil
    }

    private var context: Context {
        Context(scope: Self.scope(account), epoch: account.buildAccessSessionEpoch, base: account.apiBaseURL,
                offline: !account.enabled() || settings.bool(OfflineFlag.key) || OfflineFlag.isOn)
    }

    var body: some View {
        SettingsScreen(title: t("Эквалайзер сообщества")) {
            contents
        }
        .task(id: context) {
            let expected = context
            _ = gate.begin()
            busy = false
            items = []
            cursor = nil
            error = nil
            publication = nil
            remove = nil
            confirmRemoval = false
            loaded = expected
            if let draft, draft.owner != Self.owner(account) {
                dismiss()
                return
            }
            if expected.scope != nil && !expected.offline { await perform(.load(before: nil), expected: expected) }
        }
        .onDisappear {
            _ = gate.begin()
            busy = false
        }
        .confirmationDialog(t("Снять публикацию?"), isPresented: $confirmRemoval, titleVisibility: .visible) {
            Button(t("Снять публикацию"), role: .destructive) {
                if let remove, loaded == context { start(.unpublish(remove.id)) }
            }
            Button(t("Отмена"), role: .cancel) { remove = nil }
        } message: {
            Text(t("У тех, кто уже добавил этот пресет, копия останется."))
        }
    }

    @ViewBuilder private var contents: some View {
        if context.scope == nil {
            HintCard(icon: .globe, text: t("Для каталога нужен подтвержденный аккаунт Sonar."))
            VisualAccountEntry()
        } else if context.offline {
            HintCard(icon: .globe, text: t("Нет сети. Добавленные пресеты доступны в эквалайзере."))
        } else if loaded != context {
            ProgressView().frame(maxWidth: .infinity)
        } else {
            if let publication {
                publishForm(publication)
            } else {
                Button(t("Опубликовать свой")) {
                    guard let curve = publishableCurve else { return }
                    name = ""
                    publication = curve
                }
                .buttonStyle(.borderedProminent)
                .disabled(busy || publishableCurve == nil)
            }
            if let error {
                VStack(alignment: .leading, spacing: 10) {
                    Text(error).font(.footnote)
                        .foregroundStyle(Theme.textSecondary)
                    Button(t("Обновить список")) { start(.load(before: nil)) }
                        .buttonStyle(.bordered)
                        .disabled(busy)
                }
            } else if items.isEmpty && !busy {
                HintCard(icon: .globe, text: t("Пока никто не опубликовал пресет."))
            }
            LazyVStack(alignment: .leading, spacing: 12) {
                let saved = Set(local.list(scope: context.scope).map(\.id))
                ForEach(items) { item in card(item, isSaved: saved.contains(item.id)) }
            }
            if let cursor {
                Button(t("Показать еще")) { start(.load(before: cursor)) }
                    .buttonStyle(.bordered)
                    .disabled(busy)
            }
            if busy { ProgressView().frame(maxWidth: .infinity) }
        }
    }

    private func publishForm(_ curve: [Double]) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(t("Новый пресет")).font(.headline)
            EqualizerCurveView(gains: curve).frame(height: 76).accessibilityHidden(true)
            TextField(t("Название"), text: $name)
                .textFieldStyle(.roundedBorder)
            Text(t("Имя, кривая и имя твоего профиля будут видны в каталоге Sonar."))
                .font(.footnote)
                .foregroundStyle(Theme.textSecondary)
            HStack {
                Button(t("Опубликовать")) { start(.publish(name, curve)) }
                    .buttonStyle(.borderedProminent)
                    .disabled(busy || CommunityEQCore.name(name) == nil)
                Button(t("Отмена")) { publication = nil }
                    .buttonStyle(.bordered)
                    .disabled(busy)
            }
        }
        .padding(14)
        .background(Theme.card, in: RoundedRectangle(cornerRadius: Theme.cardRadius))
    }

    private func card(_ item: CommunityEQItem, isSaved: Bool) -> some View {
        VStack(alignment: .leading, spacing: 9) {
            Text(item.name).font(.headline)
            Text(item.authorDisplayName).font(.footnote).foregroundStyle(Theme.textSecondary)
            EqualizerCurveView(gains: item.gains).frame(height: 54).accessibilityHidden(true)
            ViewThatFits(in: .horizontal) {
                HStack { actions(item, isSaved: isSaved) }
                VStack(alignment: .leading) { actions(item, isSaved: isSaved) }
            }
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Theme.card, in: RoundedRectangle(cornerRadius: Theme.cardRadius))
    }

    @ViewBuilder private func actions(_ item: CommunityEQItem, isSaved: Bool) -> some View {
        Button(t(isSaved ? "Добавлено к себе" : "Добавить к себе")) { start(.add(item.id)) }
            .buttonStyle(.bordered)
            .disabled(busy || isSaved)
        if item.isMine {
            Button(t("Снять публикацию"), role: .destructive) {
                remove = item
                confirmRemoval = true
            }
            .buttonStyle(.bordered)
            .disabled(busy)
        }
    }

    private func start(_ action: Action) {
        let expected = context
        Task { await perform(action, expected: expected) }
    }

    private func perform(_ action: Action, expected: Context) async {
        guard loaded == expected, expected == context, !expected.offline, !busy,
              draft.map({ $0.owner == Self.owner(account) }) ?? true,
              let scope = expected.scope, let client = try? account.api().client,
              client.token != nil, client.base == expected.base else { return }
        let id = gate.begin()
        let api = CommunityEQAPI(client: client)
        busy = true
        error = nil
        defer { if gate.accepts(id) { busy = false } }
        do {
            switch action {
            case let .load(before):
                let page = try await api.page(before: before)
                guard accepts(id, expected) else { return }
                items = CommunityEQCore.stitch(before == nil ? [] : items, page.items)
                cursor = page.nextBefore
            case let .add(presetID):
                let snapshot = try await api.snapshot(presetID)
                guard accepts(id, expected) else { return }
                if !local.add(snapshot, scope: scope) {
                    error = t("Не удалось сохранить пресет. Удали ненужный в эквалайзере и попробуй снова.")
                }
            case let .publish(title, curve):
                let published = try await api.publish(name: title, gains: curve)
                guard accepts(id, expected) else { return }
                items = CommunityEQCore.stitch([published], items)
                publication = nil
                name = ""
            case let .unpublish(presetID):
                try await api.unpublish(presetID)
                guard accepts(id, expected) else { return }
                items.removeAll { $0.id == presetID }
                remove = nil
            }
        } catch {
            guard accepts(id, expected) else { return }
            if let api = error as? APIError, api.status == 404 {
                if case let .add(presetID) = action { items.removeAll { $0.id == presetID } }
                if case let .unpublish(presetID) = action { items.removeAll { $0.id == presetID } }
                self.error = t("Каталог или пресет еще недоступен.")
            } else {
                self.error = error.localizedDescription
            }
        }
    }

    private func accepts(_ id: UUID, _ expected: Context) -> Bool {
        !Task.isCancelled && gate.accepts(id) && loaded == expected && context == expected
    }
}
