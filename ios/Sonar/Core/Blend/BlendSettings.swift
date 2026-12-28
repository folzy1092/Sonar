import Foundation

// Настройки сведения (docs/BLEND.md §7.3, §10.2) — порт `windows/src/player/blend/settings.ts` и `BlendSettings`
// из `controller.svelte.ts`, менять — в обоих местах и в тестах. Ключи `audio.blend_*` → `BlendSettings`
// контроллера и выбор «Переход между треками» (Обычный · Кроссфейд · Сведение) поверх `audio.blend` и
// `audio.crossfade`.

struct BlendSettings: Hashable, Sendable {
    var type: BlendType
    var lengthSec: Double
    var cutSec: Double
    var tempoTolPct: Double
    var keyShift: Bool
    /// Перевес 👍/👎 по видам за 60 дней (§8.6): «Авто» реже берёт вид с минусом.
    var ratings: [BlendKind: Double] = [:]
    var timing: BlendTiming = .auto

    /// Значения по умолчанию из §7.3.
    static let defaults = BlendSettings(type: .auto, lengthSec: 10, cutSec: 16, tempoTolPct: 8, keyShift: true)
}

/// «Переход между треками».
enum TransitionMode: String, Sendable, CaseIterable {
    case normal, crossfade, blend
}

enum BlendPrefs {
    static let types = BlendType.allCases
    static let lengths: [Double] = [6, 10, 16]
    /// Кроссфейд, который включается выбором «Кроссфейд», если длины ещё нет, с.
    static let crossfadeDefaultSec = 6.0

    static func blendSettings(type: String) -> BlendSettings {
        var settings = BlendSettings.defaults
        settings.type = BlendType(rawValue: type) ?? .auto
        return settings
    }

    static func transitionMode(blend: Bool, crossfadeSec: Double) -> TransitionMode {
        if blend { return .blend }
        return crossfadeSec > 0 ? .crossfade : .normal
    }

    /// Что записать в `audio.blend` и `audio.crossfade`. Сведение длину кроссфейда не трогает — это подстраховка.
    static func applyMode(_ mode: TransitionMode, crossfadeSec: Double) -> (blend: Bool, crossfade: Double) {
        switch mode {
        case .blend: return (true, crossfadeSec)
        case .crossfade: return (false, crossfadeSec > 0 ? crossfadeSec : crossfadeDefaultSec)
        case .normal: return (false, 0)
        }
    }
}
