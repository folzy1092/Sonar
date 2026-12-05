import Foundation

/// Обложка нужного размера — порт ПК `windows/src/lib/cover-size.ts` (**правила размеров менять в обоих местах**).
/// Сервисы отдают одну картинку в разных размерах, а строке списка 44 pt не нужен 500×500: ссылка переписывается на
/// ближайший размер не меньше нужного; крупнее исходной не делаем, незнакомые адреса — как есть (FIXES Э5б §5.1).
enum CoverSize {
    /// Плотность экрана для выбора размера: выше 2 глаз на миниатюре не видит, а память растёт вчетверо.
    static let maxScale: CGFloat = 2

    /// Сколько пикселей картинки нужно блоку `points` на экране с плотностью `scale`.
    static func neededPx(_ points: CGFloat, scale: CGFloat) -> Int {
        Int((points * min(maxScale, max(1, scale))).rounded(.up))
    }

    // SoundCloud: имя размера в конце файла. `large` — это 100×100.
    private static let scSizes: [(Int, String)] = [(100, "large"), (200, "t200x200"), (300, "t300x300")]
    private static let yandexSizes = [50, 100, 200, 300]
    private static let googleSizes = [60, 120, 226]
    // разбираются один раз, а не на каждую строку списка
    nonisolated(unsafe) private static let scHost = try! NSRegularExpression(pattern: #"^https://i\d?\.sndcdn\.com/"#)
    nonisolated(unsafe) private static let scName = try! NSRegularExpression(pattern: #"-t500x500(\.\w+)(\?.*)?$"#)
    nonisolated(unsafe) private static let googleHost = try! NSRegularExpression(pattern: #"^https://(?:lh\d|yt\d)\.googleusercontent\.com/"#)
    nonisolated(unsafe) private static let googleSize = try! NSRegularExpression(pattern: #"=w(\d+)-h(\d+)"#)

    private static func matches(_ regex: NSRegularExpression, _ s: String) -> Bool {
        regex.firstMatch(in: s, range: NSRange(s.startIndex..., in: s)) != nil
    }
    // Spotify: размер зашит в id картинки — обложки 640 → 300 → 64, исполнители 640 → 320 → 160
    private static let spotify: [(String, [(Int, String)])] = [
        ("ab67616d0000b273", [(64, "ab67616d00004851"), (300, "ab67616d00001e02")]),
        ("ab6761610000e5eb", [(160, "ab6761610000f178"), (320, "ab67616100005174")]),
    ]

    /// Ссылка на обложку для блока в `px` пикселей картинки (уже с плотностью — `neededPx`). Переписывается только
    /// самая крупная копия, которую отдают провайдеры Sonar (500 / 400 / 640): меньшую не трогаем.
    static func sized(_ url: String, px: Int) -> String {
        guard url.hasPrefix("https://"), px > 0 else { return url }
        if matches(scHost, url) {
            guard let name = scSizes.first(where: { $0.0 >= px })?.1 else { return url }
            return scName.stringByReplacingMatches(in: url, range: NSRange(url.startIndex..., in: url), withTemplate: "-\(name)$1$2")
        }
        if url.hasPrefix("https://avatars.yandex.net/") {
            guard let s = yandexSizes.first(where: { $0 >= px }) else { return url }
            return url.replacingOccurrences(of: #"/400x400$"#, with: "/\(s)x\(s)", options: .regularExpression)
        }
        if matches(googleHost, url) {
            guard let s = googleSizes.first(where: { $0 >= px }),
                  let match = googleSize.firstMatch(in: url, range: NSRange(url.startIndex..., in: url)),
                  let wRange = Range(match.range(at: 1), in: url), let w = Int(url[wRange]), w > s,
                  let whole = Range(match.range, in: url)
            else { return url }
            // только уменьшаем: w544 → w120, но не w60 → w120
            return url.replacingCharacters(in: whole, with: "=w\(s)-h\(s)")
        }
        if url.hasPrefix("https://i.scdn.co/image/") {
            for (big, sizes) in spotify where url.contains(big) {
                guard let id = sizes.first(where: { $0.0 >= px })?.1 else { return url }
                return url.replacingOccurrences(of: big, with: id)
            }
        }
        return url
    }
}
