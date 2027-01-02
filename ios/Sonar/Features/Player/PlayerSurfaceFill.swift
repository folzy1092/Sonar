import SwiftUI

extension PlayerSurfacePreferences {
    @MainActor
    static func current(_ settings: SettingsStore) -> Self {
        func number(_ key: String) -> Double? {
            switch settings.explicitValue(key) {
            case let .int(value)?: Double(value)
            case let .double(value)?: value
            default: nil
            }
        }
        let appearanceGlass: Bool? = if case let .bool(enabled)? = settings.explicitValue(LookKey.glass) { enabled } else { nil }
        let legacyMaterial: String? = if case let .string(raw)? = settings.explicitValue(PlayerSurfaceMaterial.key) { raw } else { nil }
        let glass = appearanceGlass ?? (VisualBeta.enabled && legacyMaterial == nil ? true : nil)
        return unified(appearanceGlass: glass, appearanceOpacity: number(LookKey.opacity),
                       legacyMaterial: legacyMaterial, legacyOpacity: number(opacityKey))
    }

    @MainActor
    static func setMaterial(_ material: PlayerSurfaceMaterial, in settings: SettingsStore) {
        settings.set(LookKey.glass, material == .glass)
    }

    @MainActor
    static func setOpacity(_ value: Double, in settings: SettingsStore) {
        settings.set(LookKey.opacity, .int(clampOpacity(value)))
    }
}

/// Общий рендерер материала. Форма, оттенок и источник обложки по-прежнему определяются местом.
struct PlayerSurfaceFill<S: Shape>: View {
    let shape: S
    let role: PlayerSurfaceRole
    var coverURL: String?
    var showsCover = false
    var overScrollingContent = false
    @Environment(SettingsStore.self) private var settings
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency
    @Environment(\.colorSchemeContrast) private var contrast

    var body: some View {
        let prefs = PlayerSurfacePreferences.current(settings)
        let tokens = ThemeStore.shared.tokens
        let tint = Color(PlayerSurfacePalette.matte(tokens, role: role))
        let glass = prefs.effectiveMaterial(reduceTransparency: reduceTransparency,
                                             increasedContrast: contrast == .increased) == .glass
        let glassType = GlassType(rawValue: settings.string(LookKey.glassType)) ?? .ultra
        let backdropMode = BackdropMode(rawValue: settings.string(LookKey.background)) ?? .coverColor
        // В явном режиме «без размытия» сохраняем видимый список под хромом на цветовой теме.
        // Размытые панели поверх списка и любые фоновые картинки требуют более строгой подложки.
        let knownThemeBackdrop = !backdropMode.isPicture && (!overScrollingContent || glassType == .noBlur)
        let darkText = PlayerSurfacePalette.darkInk(tokens: tokens, role: role)
        let scrimColor = darkText ? Color.white : Color.black
        ZStack {
            if showsCover {
                // "Сама обложка" means the artwork is the chosen material source, not a faint ornament.
                // Its base stays opaque in Matte / Glass 100. In Glass <100 the material beneath can show.
                if glass && prefs.opacity < 100 { backdrop(glassType) }
                ZStack {
                    shape.fill(tint)
                    cover(blur: glass && glassType == .noBlur ? 0 : 6)
                }
                .compositingGroup()
                .opacity(glass ? prefs.tintAlpha : 1)
                // Both cover and underlying blur can have any pixel color. Bound them independently of opacity.
                shape.fill(scrimColor.opacity(PlayerSurfacePalette.scrimAlpha(tokens, role: role, tintAlpha: 0)))
            } else if glass && prefs.opacity < 100 {
                backdrop(glassType)
                shape.fill(scrimColor.opacity(PlayerSurfacePalette.scrimAlpha(tokens, role: role, tintAlpha: prefs.tintAlpha,
                                                                              knownThemeBackdrop: knownThemeBackdrop)))
                shape.fill(tint.opacity(prefs.tintAlpha))
            } else {
                shape.fill(tint)
            }
        }
        .environment(\.colorScheme, darkText ? .light : .dark)
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }

    @ViewBuilder
    private func backdrop(_ type: GlassType) -> some View {
        switch type {
        case .ultra: shape.fill(.ultraThinMaterial)
        case .balance: shape.fill(.regularMaterial)
        case .noBlur: EmptyView()
        }
    }

    private func cover(blur: CGFloat) -> some View {
        CoverImage(url: coverURL, cornerRadius: 0)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .clipped()
            .blur(radius: blur)
            .clipShape(shape)
            .id(coverURL)
            .transition(.opacity)
    }
}
