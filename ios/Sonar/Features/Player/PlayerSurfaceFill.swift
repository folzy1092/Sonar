import SwiftUI

extension PlayerSurfacePreferences {
    @MainActor
    static func current(_ settings: SettingsStore) -> Self {
        let opacity: Double?
        switch settings.value(opacityKey) {
        case let .int(value)?: opacity = Double(value)
        case let .double(value)?: opacity = value
        default: opacity = nil
        }
        return Self(material: settings.string(PlayerSurfaceMaterial.key), opacity: opacity)
    }

    @MainActor
    static func setOpacity(_ value: Double, in settings: SettingsStore) {
        settings.set(opacityKey, .int(clampOpacity(value)))
    }
}

/// Player-only materials; global appearance.glass/type/opacity and mini layout presets are unchanged.
struct PlayerSurfaceFill<S: Shape>: View {
    let shape: S
    let role: PlayerSurfaceRole
    var coverURL: String?
    var showsCover = false
    @Environment(SettingsStore.self) private var settings
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency
    @Environment(\.colorSchemeContrast) private var contrast

    var body: some View {
        let prefs = PlayerSurfacePreferences.current(settings)
        let tokens = ThemeStore.shared.tokens
        let tint = Color(PlayerSurfacePalette.matte(tokens, role: role))
        let glass = prefs.effectiveMaterial(reduceTransparency: reduceTransparency,
                                             increasedContrast: contrast == .increased) == .glass
        let darkText = PlayerSurfacePalette.darkInk(tokens: tokens, role: role)
        let scrimColor = darkText ? Color.white : Color.black
        ZStack {
            if showsCover {
                // "Сама обложка" means the artwork is the chosen material source, not a faint ornament.
                // Its base stays opaque in Matte / Glass 100. In Glass <100 the material beneath can show.
                if glass && prefs.opacity < 100 { shape.fill(.ultraThinMaterial) }
                ZStack {
                    shape.fill(tint)
                    cover
                }
                .compositingGroup()
                .opacity(glass ? prefs.tintAlpha : 1)
                // Both cover and underlying blur can have any pixel color. Bound them independently of opacity.
                shape.fill(scrimColor.opacity(PlayerSurfacePalette.scrimAlpha(tokens, role: role, tintAlpha: 0)))
            } else if glass && prefs.opacity < 100 {
                shape.fill(.ultraThinMaterial)
                shape.fill(scrimColor.opacity(PlayerSurfacePalette.scrimAlpha(tokens, role: role, tintAlpha: prefs.tintAlpha)))
                shape.fill(tint.opacity(prefs.tintAlpha))
            } else {
                shape.fill(tint)
            }
        }
        .environment(\.colorScheme, darkText ? .light : .dark)
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }

    private var cover: some View {
        CoverImage(url: coverURL, cornerRadius: 0)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .clipped()
            .blur(radius: 6)
            .clipShape(shape)
            .id(coverURL)
            .transition(.opacity)
    }
}
