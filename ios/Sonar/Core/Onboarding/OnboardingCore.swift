import Foundation

// Ядро первого запуска (docs/ONBOARDING.md §2–4): кому что показывать, порядок подсказок, ключи настроек.
// Чистая логика, без SwiftUI и стора. Правила менять в обоих местах (+ onboarding.fixture.json): ПК —
// `windows/src/lib/onboarding-core.ts`, оба теста гоняют один и тот же `windows/src/lib/onboarding.fixture.json`.
// Тексты подсказок здесь не хранятся — только id и порядок (тексты — `windows/src/i18n/*/onboarding.ts`, в iPhone попадают через `gen-i18n.mjs`).

enum OnboardingCore {
    /// Поток пройден или пропущен на этом устройстве. Локальный ключ, не синкается.
    static let doneKey = "onboarding.done"
    /// Какие подсказки уже показаны (JSON-список id). Локальный ключ, не синкается.
    static let tipsKey = "onboarding.tips"

    /// Подсказки шага 3 в фиксированном порядке (≤ 6).
    static let tipIDs: [String] = ["search", "mix", "library", "player", "settings", "sync"]

    enum Step: String, Sendable, Equatable {
        case account, service, tipsOffer, tips
        /// Ничего не показывать. Имя не `none`, чтобы не путалось с `Optional.none`; в фикстуре — `"none"`.
        case hidden = "none"
    }

    struct StartInput: Sendable, Equatable {
        /// Человек вошёл в аккаунт Sonar.
        var signedIn: Bool
        /// Сервер ответил на запуске. Нет — поток начнётся при следующем запуске.
        var serverReachable: Bool
        /// Аккаунт только что зарегистрирован в этом потоке.
        var isNewAccount: Bool
        /// Сколько сервисов подключено: локально или по `GET /services/credentials`.
        var connectedServices: Int
        /// Значение `onboarding.done`.
        var done: Bool
        /// Включён офлайн-режим: вход и подключение сервисов недоступны, поток начнётся после выхода из него.
        var offline: Bool
    }

    /// С какого шага начинать (§3). `.hidden` — ничего не показывать.
    nonisolated static func startStep(_ input: StartInput) -> Step {
        if input.offline { return .hidden }
        if !input.signedIn { return input.serverReachable ? .account : .hidden }
        // пройдено на устройстве — только для старого аккаунта; новый аккаунт получает весь поток (§3)
        if input.done && !input.isNewAccount { return .hidden }
        guard input.connectedServices >= 1 else { return .service }
        return input.isNewAccount ? .tips : .tipsOffer
    }

    /// Шаг 2: «Дальше» появляется, когда подключён хотя бы один сервис.
    nonisolated static func canContinueFromService(_ connected: Int) -> Bool {
        connected >= 1
    }

    /// Следующая не показанная подсказка, чей элемент сейчас на экране. Невидимые пропускаются; нет — `nil`.
    nonisolated static func nextTip(seen: [String], visible: (String) -> Bool) -> String? {
        let shown = Set(seen)
        return tipIDs.first { !shown.contains($0) && visible($0) }
    }

    /// Новый список показанных подсказок: без дублей, исходный не меняется.
    nonisolated static func markSeen(_ seen: [String], _ id: String) -> [String] {
        seen.contains(id) ? seen : seen + [id]
    }

    /// «Пропустить»: значение для `doneKey`.
    nonisolated static func skipAll() -> Bool { true }

    /// Разбор сохранённого `onboarding.tips`: мусор — пустой список, неизвестные id и дубли отбрасываются.
    nonisolated static func parseSeenTips(_ raw: String?) -> [String] {
        guard let raw, !raw.isEmpty, let data = raw.data(using: .utf8),
              let parsed = try? JSONSerialization.jsonObject(with: data) as? [Any] else { return [] }
        var result: [String] = []
        for item in parsed {
            guard let id = item as? String, tipIDs.contains(id), !result.contains(id) else { continue }
            result.append(id)
        }
        return result
    }
}
