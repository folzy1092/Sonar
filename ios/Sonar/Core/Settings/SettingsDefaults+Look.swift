import Foundation

extension SettingsDefaults {
    /// Интерфейс: Вид, Вкладки, Профиль — ключи и умолчания как в docs/SETTINGS.md.
    /// У `appearance.corner_radius` и других ключей мини-плеера умолчаний здесь нет: пусто — заготовка
    /// «Капсула» (`MiniStyle.current`).
    static let look: [String: SettingValue] = [
        "appearance.mode": .string("dark"),
        "appearance.cover_theme": .bool(true),
        "appearance.cover_strength": .string("medium"),
        "appearance.tint": .string("duo"),
        "appearance.preset": .string("neutral"),
        // «Классика» — основной вид ПК и iPhone с 2026-11-22 (design/classic)
        "appearance.style": .string("classic"),
        "appearance.surface": .string("classic"),
        "appearance.classic_switched": .bool(false),
        "appearance.background": .string(VisualBeta.enabled ? "standard" : "cover_color"),
        "appearance.bg_dim": .int(0),
        "appearance.bg_blur": .int(0),
        // iPhone: общий материал интерфейса и плеера по умолчанию матовый.
        "appearance.glass": .bool(VisualBeta.enabled),
        "appearance.glass_type": .string("ultra"),
        "appearance.opacity": .int(PlayerSurfacePreferences.appearanceDefaultOpacity),
        "appearance.tab_style": .string("floating"),
        "tabs.adapt": .bool(false),
        "tabs.collapse": .bool(true),
        "profile.name": .string(""),
        "profile.username": .string(""),
        "profile.avatar": .string(""),
        "profile.background": .string(""),
        "profile.color": .string(""),
    ]
}
