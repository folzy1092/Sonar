import SwiftUI

/// Аккаунт → Приватность (как ПК `pages/settings/Privacy.svelte`): кто может позвать в друзья и кто что
/// видит по ссылке на профиль, кто может писать и звать в комнату. Это настройки `privacy.*`; правила — `Core/Account/Privacy.swift`.
struct PrivacySettingsView: View {
    @Environment(SettingsStore.self) private var settings

    private var audiences: [SystemSegments<Audience>.Option] {
        Audience.allCases.map { .init(id: $0, title: t($0.title)) }
    }

    var body: some View {
        SystemScreen(title: t("Приватность")) {
            SystemSection(title: t("Приватный сеанс"), footer:
                t("Только на этом устройстве, до выключения режима или выхода из аккаунта. При закрытии приложения режим выключится.")
                + " " + t("Комнаты, лайки, музыкальные сервисы и системный плеер работают как обычно. После выключения учёт возобновится со следующего трека.")) {
                SystemToggle(icon: .shield, title: t("Скрывать прослушивание"),
                             subtitle: t("Sonar не считает прослушивания и не сохраняет очередь. Новые треки не видны в профиле и на пульте. В профиле может остаться прошлый трек."),
                             isOn: Binding(get: { PrivateSession.shared.active },
                                           set: { PlaybackEngine.shared.setPrivateSession($0) }))
            }
            SystemSection(title: t("Друзья"), footer: t("Кто может звать в друзья, что видят друзья в «Сейчас слушают друзья»")) {
                SystemChoiceRow(
                    icon: .userAdd,
                    title: t("Кто может добавить в друзья"),
                    subtitle: t("Остальные не смогут отправить заявку"),
                    options: FriendRequests.allCases.map { .init(id: $0, title: t($0.title)) },
                    selection: friendRequests
                )
                ForEach(PrivacyKey.presence) { row in
                    RowDivider()
                    SystemChoiceRow(icon: icon(row.key), title: t(row.title), subtitle: t(row.hint),
                                    options: row.audiences.map { .init(id: $0, title: t($0.title)) },
                                    selection: audience(row.key, friendsOnly: row.friendsOnly, fallback: .friends))
                }
                RowDivider()
                NavigationLink {
                    FriendsScreen()
                } label: {
                    SystemRow(icon: .userHeart, title: t("Открыть друзей"), chevron: true)
                }
                .buttonStyle(PressableStyle(scale: 0.99))
            }
            .cascade(0)
            SystemSection(title: t("Профиль"), footer: t("Кто что видит по ссылке на твой профиль")) {
                ForEach(Array(PrivacyKey.rows.enumerated()), id: \.element.id) { index, row in
                    if index > 0 { RowDivider() }
                    SystemChoiceRow(icon: icon(row.key), title: t(row.title), subtitle: t(row.hint),
                                    options: audiences, selection: audience(row.key))
                }
                RowDivider()
                NavigationLink {
                    ProfilePreviewView()
                } label: {
                    SystemRow(title: t("Как видят мой профиль"),
                              subtitle: FriendsStore.Viewer.allCases.map { t($0.title) }.joined(separator: " · "), chevron: true)
                }
                .buttonStyle(PressableStyle(scale: 0.99))
            }
            .cascade(1)
            SystemSection(title: t("Комнаты и сообщения"), footer: t("Кто может писать, звать в комнату и видит её")) {
                ForEach(Array(PrivacyKey.social.enumerated()), id: \.element.id) { index, row in
                    if index > 0 { RowDivider() }
                    SystemChoiceRow(icon: icon(row.key), title: t(row.title), subtitle: t(row.hint),
                                    options: row.audiences.map { .init(id: $0, title: t($0.title)) },
                                    selection: audience(row.key, friendsOnly: row.friendsOnly))
                }
                RowDivider()
                NavigationLink {
                    SocialPreviewView()
                } label: {
                    SystemRow(icon: .userHeart, title: t("Как это будет выглядеть"), chevron: true)
                }
                .buttonStyle(PressableStyle(scale: 0.99))
            }
            .cascade(2)
            SystemSection(title: t("Данные для улучшения"), footer: t("Раз в сутки — обезличенная сводка: без названий треков, логина и IP")) {
                SystemToggle(icon: .shield, title: t("Помогать улучшать Sonar Mix и сведение"), isOn: improveMix)
                RowDivider()
                SystemToggle(icon: .stats, title: t("Статистика запусков и сбоев"),
                             subtitle: t("Уходят версия и сборка Sonar, платформа, версия ОС, исход запуска и отпечаток сбоя. Сообщения, пути и треки не уходят. По умолчанию выключено"),
                             isOn: reliabilityConsent)
            }
            .cascade(3)
        }
    }

    /// Выключили — накопленная сводка стирается сразу.
    private var improveMix: Binding<Bool> {
        Binding(
            get: { settings.bool(PrivacyKey.improveMix) },
            set: { on in
                settings.set(PrivacyKey.improveMix, .bool(on))
                if !on { TelemetryLive.shared.wipe() }
            }
        )
    }

    /// Локальное согласие (`system.reliability_consent`, в синк не уходит). Выключили — очередь и маркер стираются сразу.
    private var reliabilityConsent: Binding<Bool> {
        Binding(
            get: { settings.bool(LaunchTelemetryLive.consentKey) },
            set: { on in
                settings.set(LaunchTelemetryLive.consentKey, .bool(on))
                LaunchTelemetryLive.shared.consentChanged()
            }
        )
    }

    private var friendRequests: Binding<FriendRequests> {
        Binding(
            get: { FriendRequests.of(settings.value(PrivacyKey.friendRequests)) },
            set: { settings.set(PrivacyKey.friendRequests, .string($0.rawValue)) }
        )
    }

    /// `fallback` — у ключа ещё нет значения (онлайн и устройство по умолчанию «Друзья», как на ПК).
    private func audience(_ key: String, friendsOnly: Bool = false, fallback: Audience = .everyone) -> Binding<Audience> {
        Binding(get: {
            let raw = settings.value(key)
            let value = raw == nil ? fallback : Audience.of(raw)
            return friendsOnly && value == .everyone ? .friends : value
        }, set: { settings.set(key, .string($0.rawValue)) })
    }

    private func icon(_ key: String) -> IconName {
        switch key {
        case "privacy.playlists": .library
        case "privacy.likes": .heart
        case "privacy.now_playing": .headphone
        case "privacy.messages": .share
        case "privacy.room_invites": .enterDoor
        case "privacy.room_visible": .globe
        case "privacy.friends", "privacy.online": .userHeart
        case "privacy.device": .cellphone
        case "privacy.queue_add": .share
        default: .stats
        }
    }
}
