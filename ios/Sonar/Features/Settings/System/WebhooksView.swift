import SwiftUI
import UIKit

/// Интеграции → Ключ API → Вебхуки (docs/PACK_2.md §8, API.md «Вебхуки»): до трёх адресов, на которые сервер шлёт
/// POST, когда трек начался или попал в Любимые. Адрес проверяет сервер (только https, без внутренних адресов);
/// секрет подписи показываем один раз — сразу после создания. Как на ПК (`components/settings/Webhooks.svelte`).
struct WebhooksView: View {
    @State private var account = AccountStore.shared
    @State private var list: [Webhook] = []
    @State private var max = Webhooks.defaultMax
    @State private var loading = true
    @State private var busy: String?
    @State private var url = ""
    @State private var events: Set<String> = ["track.started"]
    @State private var secret: String?
    @State private var error: String?
    @State private var notice: String?
    @State private var confirmDelete: Webhook?

    private static let eventLabel = ["track.started": "Трек начался", "track.liked": "Лайк"]

    var body: some View {
        SystemScreen(title: t("Вебхуки")) {
            Text(t("Sonar шлёт POST на твой адрес, когда трек начался или ты поставил лайк. Подходит для Home Assistant, Discord и своих скриптов. Тело подписано секретом (X-Sonar-Signature)."))
                .sonarFont(.small)
                .foregroundStyle(Theme.textSecondary)
                .padding(.horizontal, 4)
                .cascade(0)

            if OfflineFlag.isOn {
                stub(t("В офлайн-режиме вебхуки недоступны"), icon: .cloudOff)
            } else if !account.signedIn {
                stub(t("Войди в аккаунт Sonar, чтобы добавить вебхук"), icon: .user)
            } else {
                hooks.cascade(1)
                if let secret { secretCard(secret).transition(.opacity) }
                if list.count < max { addForm.cascade(2) }
            }

            if let error { AccountError(text: error) }
            if let notice {
                Text(notice)
                    .sonarFont(.small)
                    .foregroundStyle(Theme.success)
                    .padding(.horizontal, 4)
                    .transition(.opacity)
            }
        }
        .animation(Motion.spring, value: list)
        .animation(Motion.spring, value: secret)
        .animation(Motion.spring, value: error)
        .animation(Motion.spring, value: notice)
        .task { await load() }
        .alert(t("Удалить вебхук"), isPresented: Binding(get: { confirmDelete != nil }, set: { if !$0 { confirmDelete = nil } })) {
            Button(t("Удалить"), role: .destructive) { if let hook = confirmDelete { remove(hook.id) } }
            Button(t("Отмена"), role: .cancel) {}
        } message: {
            Text(confirmDelete.map { Webhooks.shortURL($0.url) } ?? "")
        }
    }

    // MARK: куски

    private func stub(_ text: String, icon: IconName) -> some View {
        SystemSection {
            SystemRow(icon: icon, title: text)
        }
        .cascade(1)
    }

    @ViewBuilder private var hooks: some View {
        if loading {
            SystemSection {
                HStack { Spacer(); ProgressView().tint(Theme.textSecondary); Spacer() }.padding(20)
            }
        } else if !list.isEmpty {
            SystemSection(title: t("Вебхуки"), footer: t("Адрес скрыт: в нём бывает ключ получателя")) {
                ForEach(Array(list.enumerated()), id: \.element.id) { index, hook in
                    if index > 0 { RowDivider() }
                    row(hook)
                }
            }
        }
    }

    private func row(_ hook: Webhook) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            SystemRow(
                icon: .link,
                title: Webhooks.shortURL(hook.url),
                subtitle: subtitle(hook),
                tint: hook.enabled ? nil : Theme.textTertiary
            )
            HStack(spacing: 8) {
                pill(t("Проверить"), icon: .refresh, enabled: busy == nil) { test(hook.id) }
                    .accessibilityHint(t("Отправить тестовое событие"))
                pill(t("Удалить"), icon: .trash, tint: Theme.danger, enabled: busy == nil) { confirmDelete = hook }
                    .accessibilityLabel(t("Удалить вебхук"))
                Spacer()
            }
            .padding(.horizontal, 16)
            .padding(.bottom, 12)
        }
    }

    private func pill(_ title: String, icon: IconName, tint: Color = Theme.text, enabled: Bool,
                      action: @escaping @MainActor () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 6) {
                SonarIcon(icon, size: 16)
                Text(title).sonarFont(.small, weight: .medium)
            }
            .foregroundStyle(tint)
            .padding(.horizontal, 12)
            .frame(height: 32)
            .background(Theme.raised, in: Capsule())
        }
        .buttonStyle(PressableStyle(scale: 0.97))
        .disabled(!enabled)
        .opacity(enabled ? 1 : 0.45)
    }

    private func secretCard(_ value: String) -> some View {
        SystemSection(footer: t("Секрет показывается один раз. Сохрани его там, где проверяешь подпись")) {
            SystemRow(icon: .key, title: value)
            RowDivider()
            SystemButtonRow(icon: .copy, title: t("Скопировать секрет")) {
                UIPasteboard.general.string = value
                Haptics.tap()
                notice = t("Скопировано")
            }
        }
    }

    private var addForm: some View {
        SystemSection(title: t("Добавить вебхук"), footer: t("Вебхуков не больше {n}", ["n": String(max)])) {
            TextField(t("Адрес вебхука"), text: $url)
                .keyboardType(.URL)
                .textContentType(.URL)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .font(.system(size: 15, design: .monospaced))
                .padding(.horizontal, 16)
                .frame(minHeight: 52)
            RowDivider()
            ForEach(Webhook.events, id: \.self) { event in
                SystemToggle(title: t(Self.eventLabel[event] ?? event), isOn: Binding(
                    get: { events.contains(event) },
                    set: { on in events = on ? events.union([event]) : events.subtracting([event]) }
                ))
                RowDivider()
            }
            SystemButtonRow(icon: .plus, title: t("Добавить вебхук"), tint: Theme.accent, enabled: canAdd) { add() }
        }
    }

    private var canAdd: Bool {
        busy == nil && !events.isEmpty && !url.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    private func subtitle(_ hook: Webhook) -> String {
        let events = hook.events.map { t(Self.eventLabel[$0] ?? $0) }.joined(separator: " · ")
        let last = hook.enabled ? Self.resultText(Webhooks.lastResult(hook))
            : t("Выключен после 20 неудач подряд. Нажми «Проверить», чтобы включить")
        return events.isEmpty ? last : "\(events)\n\(last)"
    }

    static func resultText(_ result: WebhookResult) -> String {
        switch result {
        case .never: t("Ещё не отправлялся")
        case let .ok(status): t("Доставлено · HTTP {n}", ["n": String(status)])
        case let .redirect(status): t("Редирект {n}: по редиректам не ходим", ["n": String(status)])
        case let .http(status): t("Сервер ответил {n}", ["n": String(status)])
        case .timeout: t("Не ответил за 5 с")
        case .blocked: t("Адрес ведёт во внутреннюю сеть")
        case .network: t("Не соединился")
        }
    }

    // MARK: действия

    private func load() async {
        defer { loading = false }
        guard account.signedIn, !OfflineFlag.isOn else { return }
        do {
            let parsed = Webhooks.list(try await account.webhooks())
            list = parsed.items
            max = parsed.max
        } catch {
            self.error = t(error.localizedDescription)
        }
    }

    private func add() {
        let target = url.trimmingCharacters(in: .whitespacesAndNewlines)
        guard canAdd else { return }
        busy = "add"
        error = nil
        let chosen = Webhook.events.filter(events.contains)
        Task {
            defer { busy = nil }
            do {
                let raw = try await account.addWebhook(url: target, events: chosen)
                if let hook = Webhooks.parse(raw) {
                    list = list + [hook]
                    secret = raw["secret"].string
                }
                url = ""
                notice = t("Вебхук добавлен")
                Haptics.tap()
            } catch {
                self.error = t(error.localizedDescription)
            }
        }
    }

    private func test(_ id: String) {
        busy = id
        error = nil
        Task {
            defer { busy = nil }
            do {
                let out = try await account.testWebhook(id)
                if let hook = Webhooks.parse(out["webhook"]) {
                    list = list.map { $0.id == id ? hook : $0 }
                }
                notice = out["ok"].bool == true ? t("Доставлено") : t("Не доставлено. Смотри ответ ниже")
            } catch {
                self.error = t(error.localizedDescription)
            }
        }
    }

    private func remove(_ id: String) {
        busy = id
        error = nil
        Task {
            defer { busy = nil }
            do {
                try await account.deleteWebhook(id)
                list = list.filter { $0.id != id }
                if list.isEmpty { secret = nil }
                notice = t("Вебхук удалён")
            } catch {
                self.error = t(error.localizedDescription)
            }
        }
    }
}
