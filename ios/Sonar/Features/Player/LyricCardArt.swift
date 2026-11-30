import SwiftUI
import UIKit

/// Картинка карточки строк «как Genius» (docs/PACK_2.md §5): размытая обложка, строки белыми плашками, внизу
/// обложка, «Название — Исполнитель», знак Sonar и мелко короткая ссылка. Рисует `Canvas` в px карточки
/// (1080 × 1350 / 1920), вид — в точках ⅓ размера, `ImageRenderer` со шкалой 3 возвращает px. Числа — как ПК
/// `windows/src/lib/lyric-card-draw.ts`, раскладка — общий `LyricCardLayout` (менять вместе).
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
        static let rowLine = 1.32
        static let platePadX = 0.32
        static let lineGap = 0.55
        static let footCover = 120.0
        static let footBottom = 112.0
        static let mark = 64.0
        static let blur = 64.0
        static let shade = 0.42
        static let fallback = Color(red: 0x1B / 255, green: 0x1B / 255, blue: 0x1F / 255)
        static let ink = Color(red: 0x11 / 255, green: 0x11 / 255, blue: 0x11 / 255)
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
        background(context, w: w, h: h)
        var g = context
        g.scaleBy(x: 1 / Self.scale, y: 1 / Self.scale)
        let layout = LyricCardLayout.layout(lines, format: format, measure: { Self.measure($0, $1) })
        // строки — по центру между верхним краем и подвалом
        let area = h - K.footBottom - K.footCover - 48
        let top = max(K.pad, (area - blockHeight(layout)) / 2)
        plates(g, layout: layout, top: top)
        footer(g, w: w, h: h)
    }

    /// Фон — в точках вида: радиус размытия фильтра не зависит от масштаба контекста.
    private func background(_ context: GraphicsContext, w: Double, h: Double) {
        let rect = CGRect(x: 0, y: 0, width: w / Self.scale, height: h / Self.scale)
        context.fill(Path(rect), with: .color(K.fallback))
        if let cover, cover.size.width > 0, cover.size.height > 0 {
            // обложка с запасом по краям: размытие иначе тянет внутрь прозрачную кайму
            let k = max(rect.width / cover.size.width, rect.height / cover.size.height) * 1.15
            let size = CGSize(width: cover.size.width * k, height: cover.size.height * k)
            context.drawLayer { layer in
                layer.addFilter(.blur(radius: K.blur / Self.scale))
                layer.addFilter(.saturation(1.2))
                layer.draw(Image(uiImage: cover), in: CGRect(
                    x: (rect.width - size.width) / 2, y: (rect.height - size.height) / 2,
                    width: size.width, height: size.height))
            }
        }
        context.fill(Path(rect), with: .color(.black.opacity(K.shade)))
    }

    private func blockHeight(_ layout: LyricCardLayout.Result) -> Double {
        let rows = layout.plates.reduce(0) { $0 + $1.count }
        return Double(rows) * layout.size * K.rowLine + Double(max(0, layout.plates.count - 1)) * layout.size * K.lineGap
    }

    private func plates(_ g: GraphicsContext, layout: LyricCardLayout.Result, top: Double) {
        let size = layout.size
        let rowH = size * K.rowLine
        let padX = size * K.platePadX
        let font = Font(Self.font(size, .bold) as CTFont)
        var y = top
        for plate in layout.plates {
            for row in plate {
                let width = Self.measure(row, size)
                let box = CGRect(x: K.pad - padX, y: y, width: width + padX * 2, height: rowH)
                g.fill(Path(roundedRect: box, cornerRadius: size * 0.14, style: .continuous), with: .color(.white))
                let text = g.resolve(Text(row).font(font).foregroundColor(K.ink))
                g.draw(text, at: CGPoint(x: K.pad, y: y + rowH / 2 + size * 0.04), anchor: .leading)
                y += rowH
            }
            y += size * K.lineGap
        }
    }

    private func footer(_ g: GraphicsContext, w: Double, h: Double) {
        let top = h - K.footBottom - K.footCover
        let box = CGRect(x: K.pad, y: top, width: K.footCover, height: K.footCover)
        let clip = Path(roundedRect: box, cornerRadius: 16, style: .continuous)
        if let cover {
            g.drawLayer { layer in
                layer.clip(to: clip)
                layer.draw(Image(uiImage: cover), in: box)
            }
        } else {
            g.fill(clip, with: .color(.white.opacity(0.16)))
        }

        let x = K.pad + K.footCover + 32
        let max = w - K.pad - K.mark - 32 - x
        line(g, title, font: Self.font(38, .bold), color: .white, x: x, baseline: top + 52, max: max)
        line(g, artist, font: Self.font(32, .medium), color: .white.opacity(0.72), x: x, baseline: top + 98, max: max)

        let markBox = CGRect(x: w - K.pad - K.mark, y: top + (K.footCover - K.mark) / 2, width: K.mark, height: K.mark)
        g.fill(IconShape(name: .logo).path(in: markBox), with: .color(.white), style: FillStyle(eoFill: true))

        if let link, !link.isEmpty {
            let font = Self.font(24, .medium)
            let text = g.resolve(Text(link).font(Font(font as CTFont)).foregroundColor(.white.opacity(0.55)))
            g.draw(text, at: CGPoint(x: w / 2, y: h - 44 - font.ascender), anchor: .top)
        }
    }

    /// Строка подвала по базовой линии, как `fillText` на ПК.
    private func line(_ g: GraphicsContext, _ s: String, font: UIFont, color: Color, x: Double, baseline: Double, max: Double) {
        let text = g.resolve(Text(Self.fit(s, font: font, max: max)).font(Font(font as CTFont)).foregroundColor(color))
        g.draw(text, at: CGPoint(x: x, y: baseline - font.ascender), anchor: .topLeading)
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
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(name).appendingPathExtension("png")
        do {
            try png.write(to: url, options: .atomic)
        } catch {
            CrashLog.warn("карточка строк: не записалась во временную папку")
            return nil
        }
        return LyricCardShot(url: url, image: image, png: png)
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
