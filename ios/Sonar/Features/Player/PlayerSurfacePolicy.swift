import Foundation

/// Local, platform-stable preferences for player surfaces. Independent of the layout and general appearance glass.
enum PlayerSurfaceMaterial: String, CaseIterable, Sendable {
    case matte, glass
    static let key = "player.surface_material"

    static func resolve(_ raw: String) -> Self { Self(rawValue: raw) ?? .matte }
}

struct PlayerSurfacePreferences: Equatable, Sendable {
    static let opacityKey = "player.surface_opacity"
    static let defaultOpacity = 35
    let material: PlayerSurfaceMaterial
    let opacity: Int

    init(material: String, opacity: Double?) {
        self.material = PlayerSurfaceMaterial.resolve(material)
        self.opacity = Self.clampOpacity(opacity)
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
}

enum PlayerSurfaceRole: Equatable, Sendable {
    case context, lyrics, controls, next, theme, miniPalette

    var onArtwork: Bool {
        switch self {
        case .context, .lyrics, .controls, .next: true
        case .theme, .miniPalette: false
        }
    }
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
        return Palette.contrast(primary, background) >= 4.5
            && Palette.contrast(mix(background, secondary, by: alpha), background) >= 4.5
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
        case .theme:
            initial = tokens.s2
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

    /// Worst background bound, regardless of cover or the compositor's material adaptation.
    /// This contrast scrim remains below the tint layer; the slider changes exactly the tint alpha.
    static func scrimAlpha(_ tokens: ThemeTokens, role: PlayerSurfaceRole, tintAlpha: Double) -> Double {
        let color = matte(tokens, role: role)
        let darkText = darkInk(tokens: tokens, role: role)
        let worst = darkText ? RGB(0, 0, 0) : RGB(255, 255, 255)
        let scrim = darkText ? RGB(255, 255, 255) : RGB(0, 0, 0)
        for step in 0...20 {
            let alpha = Double(step) / 20
            let substrate = mix(worst, scrim, by: alpha)
            // Bound both extremes, because custom palettes can be unusually light/dark.
            let other = mix(scrim, scrim, by: alpha)
            if readable(mix(substrate, color, by: tintAlpha), tokens: tokens, role: role),
               readable(mix(other, color, by: tintAlpha), tokens: tokens, role: role) { return alpha }
        }
        return 1
    }

}
