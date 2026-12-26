import SwiftUI
import UIKit

/// Цвета интерфейса. Тема — под обложку текущего трека или готовая (SPEC §4.4, как ПК-клиент):
/// `ThemeStore` берёт исходный цвет и считает фон, поверхности и текст по формулам выбранной поверхности
/// стиля (`Palette`, Интерфейс → Вид), тёмные или светлые. Ничего не играет или обложка серая — монохром.
@MainActor
enum Theme {
    private static var tokens: ThemeTokens { ThemeStore.shared.tokens }

    static var background: Color { Color(tokens.bg) }
    static var surface0: Color { Color(tokens.s0) }
    static var surface: Color { Color(tokens.s1) }
    /// Круглые кнопки, капсулы, плашки — поверхность 2, как на скринах (`IMG_6770`).
    static var raised: Color { Color(tokens.s2) }
    static var raisedHigh: Color { Color(tokens.s3) }
    /// Карточки настроек — полупрозрачные, как стекло на `photo_1..3`.
    /// Наведение / нажатие / подложка — белые (чёрные в светлой) или в оттенке акцента (`appearance.tint`).
    static var card: Color { Color(tokens.wash).opacity(Palette.washAlpha(light: tokens.light).hover) }
    static var cardPressed: Color { Color(tokens.wash).opacity(Palette.washAlpha(light: tokens.light).press) }
    static var plate: Color { Color(tokens.wash).opacity(Palette.washAlpha(light: tokens.light).plate) }
    /// Заглушка обложки (нет картинки): подложка и значок; «Спокойно» и монохром — серые.
    static var placeholderWash: Color {
        tokens.phWash.map { Color($0).opacity(Palette.placeholderAlpha(light: tokens.light)) } ?? .clear
    }
    static var placeholderInk: Color { Color(tokens.phInk) }
    static var text: Color { Color(tokens.text) }
    static var textSecondary: Color { Color(tokens.t2).opacity(ThemeStore.shared.labels.secondary) }
    static var textTertiary: Color { Color(tokens.t3).opacity(ThemeStore.shared.labels.tertiary) }
    static var line: Color { Color(tokens.text).opacity(0.08) }
    static var border: Color { Color(tokens.border) }
    static var accent: Color { Color(tokens.accent) }
    /// Текст и значки на акценте.
    static var accentInk: Color { Color(tokens.ink) }
    /// Мягкий акцент: мини-плеер, выбранное.
    static var accentSoft: Color { Color(tokens.accent).opacity(tokens.softAlpha) }
    static var tint: Color { Color(tokens.tint) }
    static var glow: Color { Color(tokens.glow) }
    static var track: Color { Color(tokens.track) }
    static var isLight: Bool { tokens.light }
    /// Затемнение под текст на картинках: в светлой теме — светлое.
    static var scrim: Color { tokens.light ? .white : .black }
    nonisolated static let danger = Color(red: 1.0, green: 0.55, blue: 0.6)
    nonisolated static let success = Color(red: 0.42, green: 0.86, blue: 0.56)

    nonisolated static let cardRadius: CGFloat = 18
    nonisolated static let gutter: CGFloat = 16
}

extension Color {
    init(_ c: RGB) {
        self.init(.sRGB, red: c.r / 255, green: c.g / 255, blue: c.b / 255, opacity: 1)
    }
}

/// Тема. Следит за текущим треком (обложка → картинка 48×48 → `Palette.pickAccent`, цвета кэшируются) и
/// за настройками Вида (`LookInputs`: тёмная / светлая / как в системе, под обложку или готовая тема,
/// поверхность стиля). Смена плавная (450 мс, `Motion.settle`) — меняются фон, акцент, мини-плеер, кнопки.
@MainActor
@Observable
final class ThemeStore {
    static let shared = ThemeStore()

    private static let initial = LookTheme.tokens(LookInputs(), coverAccent: nil, systemDark: true)
    private(set) var tokens = ThemeStore.initial
    private(set) var labels = Palette.labelOpacity(ThemeStore.initial)
    /// Монохромная тема (ничего не играет / серая обложка) — акцент белый.
    var isMono: Bool { tokens.mono }
    /// Цвет текущей обложки (образец «Под трек» в настройках); nil — нет или серая.
    private(set) var coverAccent: RGB?
    /// Средняя светлота текущей обложки (тема уходит за ней, `appearance.cover_strength`); nil — нет обложки.
    @ObservationIgnored private var coverLightness: Double?
    /// Основной цвет обложки — фон при «Два цвета».
    @ObservationIgnored private var coverBase: RGB?
    /// Схема для `preferredColorScheme`: nil — как в системе.
    private(set) var colorScheme: ColorScheme? = .dark

    @ObservationIgnored private var inputs = LookInputs()
    @ObservationIgnored private var systemDark = true
    private let loader = CoverPaletteLoader()

    /// Новая обложка (или nil — ничего не играет).
    func follow(cover source: URL?, retryPending: Bool = false) {
        loader.follow(source, retryPending: retryPending, sample: { await Self.sample(of: $0) }) { [weak self] in
            self?.setCover($0)
        }
    }

    /// Настройки Вида поменялись (или системная тема — при «Как в системе»).
    func update(_ next: LookInputs, systemDark: Bool) {
        let scheme: ColorScheme? = switch next.mode {
        case .dark: .dark
        case .light: .light
        case .system: nil
        }
        if scheme != colorScheme { colorScheme = scheme }
        guard next != inputs || systemDark != self.systemDark else { return }
        inputs = next
        self.systemDark = systemDark
        recompute()
    }

    private func setCover(_ sample: CoverSample?) {
        coverAccent = sample?.themeAccent
        coverLightness = sample?.lightness
        coverBase = sample?.base
        if inputs.coverTheme { recompute() }
    }

    private func recompute() {
        let next = LookTheme.tokens(inputs, coverAccent: coverAccent, coverLightness: coverLightness, coverBase: coverBase,
                                    systemDark: systemDark)
        guard next != tokens else { return }
        let opacity = Palette.labelOpacity(next)
        withAnimation(UIAccessibility.isReduceMotionEnabled ? nil : Motion.settle) {
            tokens = next
            labels = opacity
        }
    }

    /// Пиксели уменьшенной обложки → акцент и светлота. Сеть и разбор — вне главного потока. Ещё — цвета
    /// итогов (`RecapModel`).
    nonisolated static func sample(of url: URL) async -> CoverSample? {
        guard !Task.isCancelled, let image = await ImageLoader.shared.image(url, px: 48)?.cgImage,
              !Task.isCancelled else { return nil }
        return sample(cgImage: image)
    }

    /// То же по уже загруженной картинке: список Любимых берёт цвета из кэша картинок, без второй загрузки.
    nonisolated static func sample(cgImage image: CGImage) -> CoverSample? {
        let side = 48
        var px = [UInt8](repeating: 0, count: side * side * 4)
        let drawn: Bool = px.withUnsafeMutableBytes { buffer in
            guard let context = CGContext(data: buffer.baseAddress, width: side, height: side, bitsPerComponent: 8,
                                          bytesPerRow: side * 4, space: CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB(),
                                          bitmapInfo: CGBitmapInfo.byteOrder32Big.rawValue | CGImageAlphaInfo.premultipliedLast.rawValue) else { return false }
            context.interpolationQuality = .medium
            context.draw(image, in: CGRect(x: 0, y: 0, width: side, height: side))
            return true
        }
        return drawn ? Palette.samplePremultipliedRGBA(px) : nil
    }
}
