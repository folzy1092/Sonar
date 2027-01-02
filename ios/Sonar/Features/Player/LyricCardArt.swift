import SwiftUI
import UIKit

/// Цвета карточки (ПК `tones` в `lyric-card-draw.ts`): тёмный фон, второй текст и ссылка — оттенок обложки,
/// серая обложка (или её нет) даёт нейтральный тон. Акцент — `Palette.pickAccent` по обложке 64 × 64, дальше OKLCH.
struct LyricCardTones: Equatable, Sendable {
    let dark: RGB
    let sub: RGB
    let quiet: RGB

    init(cover: CGImage?) {
        var hue = 0.0
        var chroma = 0.0
        if let cover, let px = Self.pixels(cover), let accent = Palette.pickAccent(px) {
            let lch = Palette.oklch(accent)
            hue = lch.h
            chroma = lch.c
        }
        dark = Palette.rgb(Lch(l: 0.17, c: min(chroma * 0.45, 0.045), h: hue))
        sub = Palette.rgb(Lch(l: 0.84, c: min(chroma * 0.35, 0.05), h: hue))
        quiet = Palette.rgb(Lch(l: 0.70, c: min(chroma * 0.3, 0.04), h: hue))
    }

    /// Обложка, сжатая до 64 × 64 пикселей RGBA (по 4 байта), как `probe.drawImage` на ПК.
    static func pixels(_ image: CGImage) -> [UInt8]? {
        let side = 64
        var px = [UInt8](repeating: 0, count: side * side * 4)
        let drawn: Bool = px.withUnsafeMutableBytes { buffer in
            guard let context = CGContext(data: buffer.baseAddress, width: side, height: side, bitsPerComponent: 8,
                                          bytesPerRow: side * 4, space: CGColorSpaceCreateDeviceRGB(),
                                          bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return false }
            context.interpolationQuality = .medium
            context.draw(image, in: CGRect(x: 0, y: 0, width: side, height: side))
            return true
        }
        return drawn ? px : nil
    }
}

/// Картинка карточки строк (docs/PACK_2.md §5): сверху резкая обложка, она растворяется в тёмный тон её же цвета,
/// ниже — строки крупным набором слева, в подвале обложка, «Название», «Исполнитель», знак Sonar и тихо короткая
/// ссылка. Рисует `Canvas` в px карточки (1080 × 1350 / 1920), вид — в точках ⅓ размера, `ImageRenderer` со
/// шкалой 3 возвращает px. Числа — как ПК `windows/src/lib/lyric-card-draw.ts`, раскладка — общий
/// `LyricCardLayout` (менять вместе).
struct LyricCardArt: View {
    let lines: [String]
    let title: String
    let artist: String
    /// Обложка загружена заранее: `ImageRenderer` не ждёт `AsyncImage`.
    let cover: UIImage?
    /// Короткая ссылка без `https://`; нет — строки ссылки нет.
    let link: String?
    let format: LyricCardLayout.Format

    /// Во сколько раз px карточки мельче точек вида (шкала рендера).
    static let scale: CGFloat = 3

    private enum K {
        static let pad = (1080 - LyricCardLayout.textWidth) / 2
        static let rowLine = 1.14
        static let verseGap = 0.5
        static let footCover = 104.0
        static let footBottom = 96.0
        static let mark = 56.0
        /// Зазор между цитатой и подвалом.
        static let quoteFootGap = 64.0
        /// Верхняя часть картинки, куда не заходит цитата.
        static let topPad = 120.0
        static let fade = 480.0
        static let coverRadius = 20.0
        /// Знак Sonar в `IconShape(name: .logo)`: квадрат 820 × 820, сам знак шириной 632 по центру (viewBox
        /// `196 102 632 820` из `brand/logo.svg`) — правый край знака стоит на (820 + 632) / 2 от левого края квадрата.
        static let logoSide = 820.0
        static let logoWidth = 632.0
    }

    nonisolated static func font(_ size: Double, _ weight: UIFont.Weight) -> UIFont {
        UIFont.systemFont(ofSize: size, weight: weight)
    }

    nonisolated static func measure(_ text: String, _ size: Double) -> Double {
        (text as NSString).size(withAttributes: [.font: font(size, .bold)]).width
    }

    /// Обрезать по ширине с «…».
    nonisolated static func fit(_ text: String, font: UIFont, max: Double) -> String {
        func width(_ s: String) -> Double { (s as NSString).size(withAttributes: [.font: font]).width }
        guard width(text) > max else { return text }
        var chars = Array(text)
        func cut() -> String { String(chars).trimmingCharacters(in: .whitespaces) + "…" }
        while !chars.isEmpty, width(cut()) > max { chars.removeLast() }
        return cut()
    }

    var body: some View {
        let spec = format.spec
        Canvas { context, _ in
            draw(context, spec: spec)
        }
        .frame(width: spec.width / Self.scale, height: spec.height / Self.scale)
        .environment(\.colorScheme, .dark)
    }

    private func draw(_ context: GraphicsContext, spec: LyricCardLayout.Spec) {
        let w = spec.width
        let h = spec.height
        var g = context
        g.scaleBy(x: 1 / Self.scale, y: 1 / Self.scale)
        let layout = LyricCardLayout.layout(lines, format: format, measure: { Self.measure($0, $1) })
        let tones = LyricCardTones(cover: cover?.cgImage)
        g.fill(Path(CGRect(x: 0, y: 0, width: w, height: h)), with: .color(Color(tones.dark)))

        let footTop = h - K.footBottom - K.footCover
        let height = blockHeight(layout)
        // с обложкой цитата прижата к подвалу, обложка занимает верх; без неё — цитата по центру между краем и подвалом
        let bottomTop = footTop - K.quoteFootGap - height
        if let cover, cover.size.width > 0, cover.size.height > 0 {
            let coverH = min(max(bottomTop + 140, h * 0.4), h * 0.75)
            coverFill(g, cover, rect: CGRect(x: 0, y: 0, width: w, height: coverH))
            fade(g, tones: tones, width: w, height: h, coverBottom: coverH)
            quote(g, layout: layout, top: bottomTop)
        } else {
            quote(g, layout: layout, top: max(K.topPad, (footTop - height) / 2 - 40))
        }
        footer(g, tones: tones, w: w, h: h)
    }

    /// Обложка на всю область, лишнее по краям обрезано.
    private func coverFill(_ g: GraphicsContext, _ image: UIImage, rect: CGRect) {
        let size = image.size
        let k = max(rect.width / size.width, rect.height / size.height)
        let dw = size.width * k
        let dh = size.height * k
        let dest = CGRect(x: rect.minX + (rect.width - dw) / 2, y: rect.minY + (rect.height - dh) / 2, width: dw, height: dh)
        g.drawLayer { layer in
            layer.clip(to: Path(rect))
            layer.draw(Image(uiImage: image), in: dest)
        }
    }

    /// Затемнение к низу обложки: плавная ступень (smoothstep), без видимого шва, где обложка кончается.
    private func fade(_ g: GraphicsContext, tones: LyricCardTones, width: Double, height: Double, coverBottom: Double) {
        let stops: [Gradient.Stop] = (0 ... 8).map { i in
            let x = Double(i) / 8
            return Gradient.Stop(color: Color(tones.dark).opacity(x * x * (3 - 2 * x)), location: CGFloat(x))
        }
        // Полностью непрозрачный цвет перекрывает сглаженный край обложки.
        let bottom = coverBottom - 1
        let top = coverBottom - K.fade
        g.fill(Path(CGRect(x: 0, y: top, width: width, height: height - top)),
               with: .linearGradient(Gradient(stops: stops), startPoint: CGPoint(x: 0, y: top), endPoint: CGPoint(x: 0, y: bottom)))
    }

    private func blockHeight(_ layout: LyricCardLayout.Result) -> Double {
        let rows = layout.verses.reduce(0) { $0 + $1.count }
        return Double(rows) * layout.size * K.rowLine + Double(max(0, layout.verses.count - 1)) * layout.size * K.verseGap
    }

    private func quote(_ g: GraphicsContext, layout: LyricCardLayout.Result, top: Double) {
        let size = layout.size
        let font = Self.font(size, .bold)
        var y = top
        for verse in layout.verses {
            for row in verse {
                y += size * K.rowLine
                // базовая линия: середина строки минус пол-высоты знаков
                text(g, row, font: font, color: .white, x: K.pad, baseline: y - size * (K.rowLine - 0.8) / 2 - size * 0.02)
            }
            y += size * K.verseGap
        }
    }

    private func footer(_ g: GraphicsContext, tones: LyricCardTones, w: Double, h: Double) {
        let top = h - K.footBottom - K.footCover
        let box = CGRect(x: K.pad, y: top, width: K.footCover, height: K.footCover)
        let clip = Path(roundedRect: box, cornerRadius: K.coverRadius)
        if let cover {
            g.drawLayer { layer in
                layer.clip(to: clip)
                layer.draw(Image(uiImage: cover), in: box)
            }
        } else {
            g.fill(clip, with: .color(.white.opacity(0.12)))
        }

        let x = K.pad + K.footCover + 28
        let max = w - K.pad - K.mark - 40 - x
        let titleFont = Self.font(38, .bold)
        let artistFont = Self.font(32, .medium)
        text(g, Self.fit(title, font: titleFont, max: max), font: titleFont, color: .white, x: x, baseline: top + 44)
        text(g, Self.fit(artist, font: artistFont, max: max), font: artistFont, color: Color(tones.sub), x: x, baseline: top + 88)

        // знак высотой `mark`, правым краем в w - pad: квадрат логотипа шире знака на поля слева и справа
        let k = K.mark / K.logoSide
        let markBox = CGRect(x: w - K.pad - (K.logoSide + K.logoWidth) / 2 * k, y: top + (K.footCover - K.mark) / 2,
                             width: K.mark, height: K.mark)
        g.fill(IconShape(name: .logo).path(in: markBox), with: .color(.white.opacity(0.9)), style: FillStyle(eoFill: true))

        if let link, !link.isEmpty {
            text(g, link, font: Self.font(26, .medium), color: Color(tones.quiet).opacity(0.8), x: K.pad, baseline: h - 48)
        }
    }

    /// Строка по базовой линии, слева от `x`, как `fillText` на ПК.
    private func text(_ g: GraphicsContext, _ s: String, font: UIFont, color: Color, x: Double, baseline: Double) {
        let resolved = g.resolve(Text(s).font(Font(font as CTFont)).foregroundColor(color))
        g.draw(resolved, at: CGPoint(x: x, y: baseline - font.ascender), anchor: .topLeading)
    }
}

/// Готовая картинка: PNG во временной папке (для `ShareLink`) и она же — для буфера и «Фото».
struct LyricCardShot: Equatable {
    let url: URL
    let image: UIImage
    let png: Data
}

@MainActor
enum LyricCardRender {
    static func render(_ art: LyricCardArt, name: String) -> LyricCardShot? {
        let renderer = ImageRenderer(content: art)
        renderer.scale = LyricCardArt.scale
        guard let image = renderer.uiImage, let png = image.pngData() else { return nil }
        do {
            let url = try writeUniquePNG(png, name: name)
            return LyricCardShot(url: url, image: image, png: png)
        } catch {
            CrashLog.warn("карточка строк: не записалась во временную папку")
            return nil
        }
    }

    /// Each export keeps its visible filename but gets its own OS temporary directory.
    /// A live activity controller can never read a later card's bytes at its granted URL.
    static func writeUniquePNG(_ png: Data, name: String, root: URL = FileManager.default.temporaryDirectory) throws -> URL {
        let directory = root.appendingPathComponent("sonar-lyric-card-" + UUID().uuidString, isDirectory: true)
        let base = name.replacingOccurrences(of: "/", with: " ").replacingOccurrences(of: "\\", with: " ")
        let url = directory.appendingPathComponent(base.isEmpty || base == "." || base == ".." ? "Sonar" : base)
            .appendingPathExtension("png")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
        do {
            try png.write(to: url, options: .atomic)
            return url
        } catch {
            // Only our just-created failed directory; existing share URLs remain untouched.
            try? FileManager.default.removeItem(at: directory)
            throw error
        }
    }

    /// Имя файла: «Sonar - Исполнитель - Название» без знаков, запрещённых в именах файлов (как ПК `lyricCardName`).
    static func name(artist: String, title: String) -> String {
        let raw = "Sonar - \(artist) - \(title)"
        let banned = CharacterSet(charactersIn: "\\/:*?\"<>|").union(.controlCharacters)
        let cleaned = raw.unicodeScalars.map { banned.contains($0) ? " " : String($0) }.joined()
        let squeezed = cleaned.split(whereSeparator: \.isWhitespace).joined(separator: " ")
        return String(squeezed.prefix(120))
    }

    /// Обложка с телефона (скачанное, кэш волны); в сети — скачать. В офлайне только с телефона.
    static func cover(_ url: String?) async -> UIImage? {
        guard let url, !url.isEmpty else { return nil }
        if let local = DownloadStore.shared.localCover(url) ?? WaveCache.shared.localCover(url),
           let data = try? Data(contentsOf: local), let image = UIImage(data: data) {
            return image
        }
        guard !OfflineFlag.isOn, let data = await CoverSave.download(CoverSave.candidates(url)) else { return nil }
        return UIImage(data: data)
    }

    /// Короткая ссылка трека без схемы; не вошли, офлайн или сервер молчит — `nil`.
    static func link(_ track: Track) async -> String? {
        guard let data = ShareLinkCodec.data(track), let code = await ShareLinkClient.code(for: data),
              let url = ShareLinkCodec.shortURL(code, lang: currentLang().rawValue) else { return nil }
        return url.absoluteString.replacingOccurrences(of: #"^https?://"#, with: "", options: .regularExpression)
    }
}
