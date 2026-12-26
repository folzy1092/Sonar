import Foundation

/// Историю отличают обложка и заголовок. Прозрачность всей строки второй раз
/// приглушала имя исполнителя и метку автоматической рекомендации.
enum QueueHistoryStyle: Sendable {
    case none, replayable, unavailable

    var coverOpacity: Double {
        switch self {
        case .none: 1
        case .replayable: 0.8
        case .unavailable: 0.55
        }
    }

    var titleOpacity: Double { self == .replayable ? 0.8 : 1 }
}

/// Общий материал интерфейса и плеера iPhone. Старый локальный ключ сохранён для совместимости.
enum PlayerSurfaceMaterial: String, CaseIterable, Sendable {
    case matte, glass
    static let key = "player.surface_material"

    static func resolve(_ raw: String) -> Self { Self(rawValue: raw) ?? .matte }
}

struct PlayerSurfacePreferences: Equatable, Sendable {
    static let opacityKey = "player.surface_opacity"
    static let defaultOpacity = 35
    static let appearanceDefaultOpacity = 80
    let material: PlayerSurfaceMaterial
    let opacity: Int

    init(material: String, opacity: Double?) {
        self.material = PlayerSurfaceMaterial.resolve(material)
        self.opacity = Self.clampOpacity(opacity)
    }

    /// Явный выбор интерфейса имеет приоритет; старые значения читаем только при его отсутствии.
    /// Не удаляем локальные ключи плеера и не записываем их автоматически в синхронизируемые настройки.
    static func unified(appearanceGlass: Bool?, appearanceOpacity: Double?,
                        legacyMaterial: String?, legacyOpacity: Double?) -> Self {
        let material = appearanceGlass.map { $0 ? PlayerSurfaceMaterial.glass : .matte }
            ?? PlayerSurfaceMaterial.resolve(legacyMaterial ?? "")
        let usesLegacyMaterial = appearanceGlass == nil && legacyMaterial == PlayerSurfaceMaterial.glass.rawValue
        let opacity = [appearanceOpacity, legacyOpacity].compactMap { $0 }.first { $0.isFinite }
            ?? Double(usesLegacyMaterial ? defaultOpacity : appearanceDefaultOpacity)
        return Self(material: material.rawValue, opacity: opacity)
    }

    /// Reject malformed/non-finite values before conversion to Int; accept integer range inclusively.
    static func clampOpacity(_ raw: Double?) -> Int {
        guard let raw, raw.isFinite else { return defaultOpacity }
        return Int(min(100, max(5, raw)).rounded())
    }

    var tintAlpha: Double { Double(opacity) / 100 }
    func effectiveMaterial(reduceTransparency: Bool, increasedContrast: Bool) -> PlayerSurfaceMaterial {
        reduceTransparency || increasedContrast ? .matte : material
    }

    /// При стекле нижний градиент не должен скрывать тот фон, который просит показать ползунок.
    func chromeFadeAlpha(reduceTransparency: Bool, increasedContrast: Bool) -> Double {
        let glass = effectiveMaterial(reduceTransparency: reduceTransparency, increasedContrast: increasedContrast) == .glass
        return 0.92 * (glass ? tintAlpha : 1)
    }
}

enum PlayerSurfaceRole: Equatable, Sendable {
    case context, lyrics, controls, next, theme, queue, miniPalette, chrome, chromePalette

    var onArtwork: Bool {
        switch self {
        case .context, .lyrics, .controls, .next: true
        case .theme, .queue, .miniPalette, .chrome, .chromePalette: false
        }
    }

    var isChrome: Bool { self == .chrome || self == .chromePalette }
}

/// All colors follow the active palette. Artwork controls retain their existing light ink,
/// even on a light system theme. Safety contrast is independent of the user's tint opacity.
enum PlayerSurfacePalette {
    static let artInk = RGB(245, 245, 245)

    static func mix(_ base: RGB, _ overlay: RGB, by alpha: Double) -> RGB {
        RGB(base.r + (overlay.r - base.r) * alpha,
            base.g + (overlay.g - base.g) * alpha,
            base.b + (overlay.b - base.b) * alpha)
    }

    static func darkInk(tokens: ThemeTokens, role: PlayerSurfaceRole) -> Bool {
        !role.onArtwork && tokens.light
    }

    static func readable(_ background: RGB, tokens: ThemeTokens, role: PlayerSurfaceRole) -> Bool {
        let primary = role.onArtwork ? artInk : tokens.text
        let secondary = role.onArtwork ? artInk : tokens.t2
        let alpha = role.onArtwork ? 0.66 : 0.85
        let accent = role.onArtwork ? artAccent(tokens) : tokens.accent
        // Запас для округления при наложении мелкой подписи поверх стекла очереди.
        let secondaryMinimum = role == .queue ? 4.6 : 4.5
        return Palette.contrast(primary, background) >= 4.5
            && Palette.contrast(mix(background, secondary, by: alpha), background) >= secondaryMinimum
            && Palette.contrast(accent, background) >= 3
    }

    static func matte(_ tokens: ThemeTokens, role: PlayerSurfaceRole) -> RGB {
        let initial: RGB
        switch role {
        case .context, .lyrics, .controls, .next:
            // Use the active palette hue, including static user themes. Real monochrome themes remain monochrome.
            let accent = Palette.oklch(tokens.accent)
            let saturation = tokens.mono ? 0 : min(0.08, accent.c * 0.7)
            let lightness: Double = role == .controls ? 0.29 : 0.36
            initial = Palette.rgb(Lch(l: lightness, c: saturation, h: accent.h))
        case .miniPalette:
            initial = mix(tokens.s2, tokens.accent, by: tokens.mono ? 0.08 : 0.22)
        case .theme, .queue:
            initial = tokens.s2
        case .chrome:
            initial = tokens.s1
        case .chromePalette:
            initial = tokens.tint
        }
        let safer = darkInk(tokens: tokens, role: role) ? RGB(255, 255, 255) : RGB(0, 0, 0)
        // Keep the intended hue; only move lightness toward the safer end if a theme requires it.
        for step in 0...20 {
            let candidate = mix(initial, safer, by: Double(step) / 20)
            if readable(candidate, tokens: tokens, role: role) { return candidate }
        }
        return safer
    }

    static func artAccent(_ tokens: ThemeTokens) -> RGB {
        // Light-theme accent may be dark; brighten that *same hue* only on the dark artwork UI.
        guard tokens.light else { return tokens.accent }
        let accent = Palette.oklch(tokens.accent)
        return Palette.rgb(Lch(l: max(0.81, accent.l), c: tokens.mono ? 0 : accent.c, h: accent.h))
    }

    /// В очереди «Авто похожие» и текущее название используют акцент как мелкий текст.
    /// Иконкам остаётся исходный цвет. Для стекла берём предел наихудшего фона под подложкой.
    static func queueTextAccent(_ tokens: ThemeTokens, tintAlpha: Double) -> RGB {
        let color = matte(tokens, role: .queue)
        let background: RGB
        if tintAlpha < 1 {
            let white = RGB(255, 255, 255), black = RGB(0, 0, 0)
            let scrim = scrimAlpha(tokens, role: .queue, tintAlpha: tintAlpha)
            let base = mix(tokens.light ? black : white, tokens.light ? white : black, by: scrim)
            background = mix(base, color, by: tintAlpha)
        } else {
            background = color
        }
        guard Palette.contrast(tokens.accent, background) < 4.6 else { return tokens.accent }
        // Меняем только светлоту и только настолько, насколько надо для контраста.
        let accent = Palette.oklch(tokens.accent)
        var lo = 0.0, hi = 1.0, best = tokens.text
        for _ in 0 ..< 9 {
            let fraction = (lo + hi) / 2
            let l = accent.l + ((tokens.light ? 0 : 1) - accent.l) * fraction
            let candidate = Palette.rgb(Lch(l: l, c: accent.c, h: accent.h))
            if Palette.contrast(candidate, background) >= 4.6 {
                best = candidate
                hi = fraction
            } else {
                lo = fraction
            }
        }
        return best
    }

    /// Контрастная подложка под tint: для неизвестных пикселей (обложка, фон-картинка) — границы RGB;
    /// для хрома на цветовой теме — её поверхности и цветовой градиент. Так стекло в 15% не превращается
    /// в непрозрачную плашку на уже тёмном фоне. Системные ограничения прозрачности обрабатываются отдельно.
    static func scrimAlpha(_ tokens: ThemeTokens, role: PlayerSurfaceRole, tintAlpha: Double,
                           knownThemeBackdrop: Bool = false) -> Double {
        let color = matte(tokens, role: role)
        let darkText = darkInk(tokens: tokens, role: role)
        let worst = darkText ? RGB(0, 0, 0) : RGB(255, 255, 255)
        let scrim = darkText ? RGB(255, 255, 255) : RGB(0, 0, 0)
        let backgrounds = role.isChrome && knownThemeBackdrop
            ? themeBackdrops(tokens) : [worst, scrim]
        for step in 0...20 {
            let alpha = Double(step) / 20
            if backgrounds.allSatisfy({ background in
                let substrate = mix(background, scrim, by: alpha)
                return readable(mix(substrate, color, by: tintAlpha), tokens: tokens, role: role)
            }) { return alpha }
        }
        return 1
    }

    static func themeBackdrops(_ tokens: ThemeTokens) -> [RGB] {
        [tokens.bg, tokens.s0, tokens.s1, tokens.s2, tokens.s3, tokens.tint, tokens.glow]
    }

}
