import PhotosUI
import SwiftUI
import UIKit

/// Профиль → Интерфейс → Вид (ПК `pages/settings/Look.svelte` + «Стиль», скрины владельца раздела «Вид»):
/// тема (тёмная / светлая / как в системе), цвет — под обложку или одна из 13 готовых тем образцами,
/// стиль Sonar (поверхность), фон приложения (стандартный / цвет обложки / сама обложка / свой из
/// галереи), прозрачность и тип стекла, скругление, мини-плеер, анимации. Всё применяется сразу.
struct LookSettingsView: View {
    enum Sheet: String, Identifiable {
        case style, background, glass, corners, strength, tint, density
        var id: String { rawValue }
    }

    @Environment(SettingsStore.self) private var settings
    @AppStorage(LookKey.largeTypePreview) private var largeType = false
    @State private var sheet: Sheet?
    @State private var showPhotos = false
    @State private var photo: PhotosPickerItem?
    @State private var pickAfterSheet = false
    @State private var failed = false
    @AppStorage(LookKey.libraryDensity) private var density = LibraryDensity.regular
    /// Текущий значок приложения — система его помнит сама; перечитываем, когда вернулись с экрана значка.
    @State private var appIcon = AppIcon.shown

    private var theme: ThemeStore { ThemeStore.shared }
    private var mode: AppearanceMode { AppearanceMode(rawValue: settings.string(LookKey.mode)) ?? .dark }
    private var backdrop: BackdropMode { BackdropMode(rawValue: settings.string(LookKey.background)) ?? .coverColor }
    private var glassType: GlassType { GlassType(rawValue: settings.string(LookKey.glassType)) ?? .ultra }
    private var surface: Surface { Surface(rawValue: settings.string(LookKey.surface)) ?? .classic }
    private var material: PlayerSurfacePreferences { .current(settings) }
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency
    @Environment(\.colorSchemeContrast) private var contrast
    private var corners: MiniStyle.Corners { MiniStyle.current(settings).corners }
    private var strength: CoverStrength { CoverStrength(setting: settings.string(LookKey.coverStrength)) }
    /// Без темы под обложку «Два цвета» показываем как «Весь интерфейс» — так тема и красится.
    private var tint: Tint { LookTheme.effectiveTint(LookInputs(settings)) }

    /// Выбранный стиль: готовый или свой сохранённый, если его поверхность совпадает; иначе «Свой».
    private var styleTitle: String {
        let id = settings.string(LookKey.style)
        if let preset = StylePreset.named(id), preset.surface == surface { return preset.title }
        if let own = CustomStyles.named(id, in: CustomStyles.load(settings)), own.surface == surface { return own.name }
        return "Свой · \(surface.title)"
    }

    var body: some View {
        LookScreen(title: "Вид") {
            LookCaption(text: "Тема").cascade(0)
            modeTiles.cascade(1)

            LookCaption(text: "Цвет").cascade(2)
            swatches.cascade(3)
            if settings.bool(LookKey.coverTheme) {
                // сила темы под обложку — только когда цвет берётся с обложки (ПК Look.svelte)
                LookCard {
                    LookRow(title: t("Сила темы под обложку"), value: t(strength.title), icon: .contrast) { sheet = .strength }
                }
                .cascade(4)
                .transition(.opacity.combined(with: .move(edge: .top)))
            }

            LookCard {
                LookRow(title: t("Подкраска"), value: t(tint.title), icon: .palette) { sheet = .tint }
            }
            .cascade(4)

            LookCard {
                LookRow(title: "Стиль", value: styleTitle, icon: .paintBrush) { sheet = .style }
                LookRow(title: "Фон", value: backdropValue, icon: backdropIcon(backdrop)) { sheet = .background }
                if backdrop == .custom {
                    Button { showPhotos = true } label: {
                        LookRowLabel(title: BackdropStore.shared.image == nil ? "Выбрать картинку" : "Другая картинка",
                                     value: "Из галереи, хранится на телефоне", icon: .imagePlus)
                    }
                    .buttonStyle(PressableStyle(scale: 0.99))
                    .transition(.opacity.combined(with: .move(edge: .top)))
                }
                if backdrop.isPicture {
                    LookSlider(title: "Затемнение", range: 0 ... 90, step: 5, value: number(LookKey.bgDim))
                        .transition(.opacity)
                    LookSlider(title: "Размытие", range: 0 ... 40, unit: "", value: number(LookKey.bgBlur))
                        .transition(.opacity)
                }
            }
            .cascade(5)

            LookCard {
                LookToggle(title: t("Прозрачность"), value: material.material == .glass ? "Включено (\(material.opacity)%)" : "Выключено",
                           isOn: Binding(get: { material.material == .glass }, set: {
                               PlayerSurfacePreferences.setMaterial($0 ? .glass : .matte, in: settings)
                           }))
                if material.material == .glass {
                    LookSlider(title: t("Непрозрачность"), range: 5 ... 100, step: 5,
                               value: Binding(get: { Double(material.opacity) },
                                              set: { PlayerSurfacePreferences.setOpacity($0, in: settings) }))
                        .transition(.opacity)
                    LookRow(title: "Тип стекла", value: glassType.title, icon: glassIcon(glassType)) { sheet = .glass }
                        .transition(.opacity)
                    if reduceTransparency || contrast == .increased {
                        Text(t("player-surface::Системные настройки требуют матовый фон"))
                            .sonarFont(.small)
                            .foregroundStyle(Theme.textSecondary)
                            .padding(.horizontal, 22)
                            .padding(.bottom, 10)
                    }
                }
            }
            .cascade(6)

            LookCard {
                LookRow(title: "Скругление", value: corners.title, icon: corners.icon) { sheet = .corners }
                LookRow(title: t("Плотность списка"), value: density.title, icon: density.icon) { sheet = .density }
                NavigationLink { MiniPlayerSettingsView() } label: {
                    LookRowLabel(title: "Мини-плеер", value: MiniStyle.current(settings).preset.title, icon: .capsule)
                }
                .buttonStyle(PressableStyle(scale: 0.99))
            }
            .cascade(7)

            LookCard {
                LookToggle(title: t("Крупный шрифт и плотная сетка"),
                           value: t("Предпросмотр на Главной, в плеере и очереди"),
                           isOn: $largeType)
                    .padding(.vertical, Sp.s2)
            }
            .cascade(7)

            LookCard {
                NavigationLink { AppIconSettingsView() } label: {
                    LookRowLabel(title: t("Значок приложения"), value: t(appIcon.title), icon: .square)
                }
                .buttonStyle(PressableStyle(scale: 0.99))
            }
            .cascade(7)

            LookCard {
                LookToggle(title: "Анимации",
                           value: settings.bool(LookKey.animations) ? "Переходы, листы, списки" : "Только короткие переходы",
                           isOn: binding(LookKey.animations))
            }
            .cascade(7)
        }
        .animation(Motion.spring, value: backdrop)
        .onAppear { appIcon = AppIcon.shown }
        .animation(Motion.spring, value: material.material)
        .animation(Motion.spring, value: settings.bool(LookKey.coverTheme))
        .sheet(item: $sheet, onDismiss: {
            if pickAfterSheet {
                pickAfterSheet = false
                showPhotos = true
            }
        }) { kind in
            sheetContent(kind)
        }
        .photosPicker(isPresented: $showPhotos, selection: $photo, matching: .images)
        .onChange(of: photo) { _, item in
            guard let item else { return }
            Task { await usePhoto(item) }
        }
        .alert("Не получилось открыть картинку", isPresented: $failed) {
            Button("Понятно", role: .cancel) {}
        }
    }

    // MARK: Тема и цвет

    @Environment(\.dynamicTypeSize) private var sizeCategory
    private var modeTiles: some View {
        let layout = VisualBeta.enabled && sizeCategory.isAccessibilitySize
            ? AnyLayout(VStackLayout(spacing: Sp.s2)) : AnyLayout(HStackLayout(spacing: 10))
        return layout {
            ForEach(AppearanceMode.allCases) { item in
                LookTile(icon: modeIcon(item), title: item.title, selected: mode == item) {
                    settings.set(LookKey.mode, .string(item.rawValue))
                    Haptics.select()
                }
            }
        }
    }

    /// «Под трек» и 13 готовых тем: два кружка — акцент и фон (как ПК). Готовая тема выключает «Под трек».
    private var swatches: some View {
        let cover = settings.bool(LookKey.coverTheme)
        let preset = settings.string(LookKey.preset)
        let light = theme.tokens.light
        return LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 8), count: VisualBeta.enabled && (largeType || sizeCategory > .xLarge) ? 2 : 4), spacing: VisualBeta.enabled ? Sp.s1 : 8) {
            swatch(title: "Под трек", colors: LookTheme.swatch(theme.coverAccent ?? RGB(196, 164, 132), surface: surface, light: light),
                   on: cover) {
                settings.set(LookKey.coverTheme, true)
            }
            ForEach(ThemePreset.all) { item in
                swatch(title: item.title,
                       colors: LookTheme.swatch(item.accent, black: item.black, surface: surface, light: light),
                       on: !cover && preset == item.id) {
                    settings.set(LookKey.preset, .string(item.id))
                    settings.set(LookKey.coverTheme, false)
                }
            }
        }
    }

    private func swatch(title: String, colors: (accent: RGB, bg: RGB), on: Bool, pick: @escaping @MainActor () -> Void) -> some View {
        Button {
            pick()
            Haptics.select()
        } label: {
            VStack(spacing: VisualBeta.enabled ? Sp.s1 : 8) {
                HStack(spacing: -7) {
                    Circle().fill(Color(colors.accent)).frame(width: 22, height: 22)
                    Circle().fill(Color(colors.bg)).frame(width: 22, height: 22)
                        .overlay(Circle().strokeBorder(Theme.line))
                }
                Text(title)
                    .sonarFont(.meta, weight: .semibold)
                    .lineLimit(1)
                    .minimumScaleFactor(0.8)
            }
            .foregroundStyle(on ? Theme.text : Theme.textSecondary)
            .frame(maxWidth: .infinity, minHeight: VisualBeta.enabled ? 56 : 70)
            .background(on ? Theme.raisedHigh : (VisualBeta.enabled ? .clear : Theme.raised.opacity(0.6)), in: RoundedRectangle(cornerRadius: 16, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 16, style: .continuous)
                .strokeBorder(on ? (VisualBeta.enabled ? VisualBeta.accent : Theme.accent.opacity(0.7)) : .clear, lineWidth: 1.5))
        }
        .buttonStyle(PressableStyle(scale: 0.94))
        .accessibilityLabel(title)
        .accessibilityAddTraits(on ? .isSelected : [])
        .animation(Motion.spring, value: on)
    }

    // MARK: Листы

    @ViewBuilder
    private func sheetContent(_ kind: Sheet) -> some View {
        switch kind {
        case .style:
            StylePickerSheet()
        case .density:
            let options = LibraryDensity.allCases.map { LookChoice(id: $0.rawValue, title: $0.title, icon: $0.icon) }
            LookChoiceSheet(options: options, selected: density.rawValue) { id in
                if let choice = LibraryDensity(rawValue: id) { density = choice }
            }
            .lookSheet(height: LookChoiceSheet.height(options.count))
        case .background:
            let options = BackdropMode.allCases.map { LookChoice(id: $0.rawValue, title: $0.title, icon: backdropIcon($0)) }
            LookChoiceSheet(options: options, selected: backdrop.rawValue) { id in
                guard let next = BackdropMode(rawValue: id) else { return }
                if next == .custom, BackdropStore.shared.image == nil {
                    // своей картинки ещё нет — сначала галерея, фон включится, когда картинка выбрана
                    pickAfterSheet = true
                    sheet = nil
                } else {
                    settings.set(LookKey.background, .string(id))
                }
            }
            .lookSheet(height: LookChoiceSheet.height(options.count))
        case .glass:
            let options = GlassType.allCases.map { LookChoice(id: $0.rawValue, title: $0.title, subtitle: $0.subtitle, icon: glassIcon($0)) }
            LookChoiceSheet(options: options, selected: glassType.rawValue) { id in
                settings.set(LookKey.glassType, .string(id))
            }
            .lookSheet(height: LookChoiceSheet.height(options.count, subtitles: true))
        case .corners:
            let options = MiniStyle.Corners.allCases.map { LookChoice(id: $0.rawValue, title: $0.title, icon: $0.icon) }
            LookChoiceSheet(options: options, selected: corners.rawValue) { id in
                guard let next = MiniStyle.Corners(rawValue: id) else { return }
                // тот же ключ, что «Скругление границ» мини-плеера: заготовка сама станет «Своей»
                var style = MiniStyle.current(settings)
                style.corners = next
                style.save(settings)
            }
            .lookSheet(height: LookChoiceSheet.height(options.count))
        case .strength:
            let options = CoverStrength.allCases.map { LookChoice(id: $0.rawValue, title: t($0.title), icon: .contrast) }
            LookChoiceSheet(options: options, selected: strength.rawValue) { id in
                settings.set(LookKey.coverStrength, .string(id))
            }
            .lookSheet(height: LookChoiceSheet.height(options.count))
        case .tint:
            // «Два цвета» берёт фон из обложки — без темы под обложку его нет (ПК Look.svelte)
            let cover = settings.bool(LookKey.coverTheme)
            let options = Tint.allCases.filter { $0 != .duo || cover }
                .map { LookChoice(id: $0.rawValue, title: t($0.title), subtitle: t($0.hint), icon: tintIcon($0)) }
            LookChoiceSheet(options: options, selected: tint.rawValue) { id in
                settings.set(LookKey.tint, .string(id))
            }
            .lookSheet(height: LookChoiceSheet.height(options.count, subtitles: true))
        }
    }

    // MARK: Своя картинка

    private func usePhoto(_ item: PhotosPickerItem) async {
        defer { photo = nil }
        guard let data = try? await item.loadTransferable(type: Data.self), BackdropStore.shared.save(data) else {
            failed = true
            return
        }
        settings.set(LookKey.background, .string(BackdropMode.custom.rawValue))
    }

    // MARK: Помощники

    private var backdropValue: String {
        if backdrop == .custom, BackdropStore.shared.image == nil { return "Свой: картинка не выбрана" }
        return backdrop.title
    }

    private func binding(_ key: String) -> Binding<Bool> {
        Binding(get: { settings.bool(key) }, set: { settings.set(key, $0) })
    }

    private func number(_ key: String) -> Binding<Double> {
        Binding(get: { settings.number(key, fallback: 0) }, set: { settings.set(key, .int(Int($0.rounded()))) })
    }

    private func modeIcon(_ mode: AppearanceMode) -> IconName {
        switch mode {
        case .dark: .moon
        case .light: .sun
        case .system: .contrast
        }
    }

    private func backdropIcon(_ mode: BackdropMode) -> IconName {
        switch mode {
        case .standard: .background
        case .coverColor: .palette
        case .cover: .pic
        case .custom: .imagePlus
        }
    }

    private func glassIcon(_ type: GlassType) -> IconName {
        switch type {
        case .balance: .contrast
        case .ultra: .drop
        case .noBlur: .dropOff
        }
    }

    private func tintIcon(_ tint: Tint) -> IconName {
        switch tint {
        case .calm: .contrast
        case .full: .palette
        case .duo: .layers
        }
    }
}
