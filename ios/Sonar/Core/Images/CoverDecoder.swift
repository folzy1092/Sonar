import ImageIO
import UIKit

/// Одна очередь для декодирования. В памяти одновременно не разворачиваем оригиналы
/// предыдущей и следующей обложек, пока пользователь быстро переключает треки.
actor CoverDecoder {
    static let shared = CoverDecoder()
    static let backdropPixels = 192
    static let artworkPixels = 1024

    func image(_ data: Data?, px: Int, maximum: Int = 2048) -> UIImage? {
        guard !Task.isCancelled, let data, !data.isEmpty, px > 0, maximum > 0 else { return nil }
        return autoreleasepool {
            let flags = [kCGImageSourceShouldCache: false] as CFDictionary
            guard let source = CGImageSourceCreateWithData(data as CFData, flags),
                  let info = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
                  let width = info[kCGImagePropertyPixelWidth] as? Int,
                  let height = info[kCGImagePropertyPixelHeight] as? Int,
                  min(width, height) > 0 else { return nil }
            // Для scaledToFill нужна короткая сторона px. Длинную ограничиваем,
            // чтобы узкая панорама не заняла весь бюджет декодированных обложек.
            let longest = max(width, height)
            let target = ceil(Double(px) * Double(longest) / Double(min(width, height)))
            let size = Int(min(Double(min(longest, maximum)), target))
            let options: [CFString: Any] = [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceShouldCacheImmediately: true,
                kCGImageSourceThumbnailMaxPixelSize: size
            ]
            guard !Task.isCancelled,
                  let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary),
                  !Task.isCancelled else { return nil }
            return UIImage(cgImage: image)
        }
    }
}
