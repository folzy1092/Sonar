import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
#if canImport(Photos)
import Photos
#endif

/// Скачать обложку трека, плейлиста, альбома или аватар исполнителя (решение владельца 2026-11-29, `docs/COVER_SAVE.md`):
/// сначала крупная копия, не ответила картинкой — исходная ссылка; сохраняем в «Фото» (только добавление).
/// Правила крупной копии — **те же, что на ПК (`windows/src/lib/cover-save.ts` `coverCandidates`), менять в обоих местах**
/// (и на Android — `android/.../core/share/CoverSave.kt`).
enum CoverSave {
    /// Ссылки по порядку: крупная копия (если сервис её даёт) → исходная. Пусто — картинки нет.
    static func candidates(_ url: String?) -> [String] {
        guard let src = url?.trimmingCharacters(in: .whitespacesAndNewlines), src.hasPrefix("https://") else { return [] }
        guard let big = biggest(src), big != src else { return [src] }
        return [big, src]
    }

    /// Замена первого совпадения — как `replace` без `/g` на ПК.
    private static func replacing(_ s: String, _ pattern: String, _ template: String) -> String {
        guard let re = try? NSRegularExpression(pattern: pattern),
              let match = re.firstMatch(in: s, range: NSRange(s.startIndex..., in: s)),
              let range = Range(match.range, in: s) else { return s }
        let replacement = re.replacementString(for: match, in: s, offset: 0, template: template)
        return s.replacingCharacters(in: range, with: replacement)
    }

    private static func biggest(_ url: String) -> String? {
        if url.contains(".sndcdn.com/") {
            // SoundCloud: …-t500x500.jpg / -large / -crop → -original (может оказаться png)
            return replacing(url, #"-(?:t\d+x\d+|large|crop|small|badge|tiny|mini|original)(\.\w+)(\?.*)?$"#, "-original$1")
        }
        if url.contains("avatars.yandex.net/") {
            return replacing(url, #"/(?:%%|\d+x\d+)$"#, "/1000x1000")
        }
        if url.contains("googleusercontent.com/") || url.contains("ggpht.com/") {
            return replacing(replacing(url, #"=w\d+-h\d+"#, "=w1200-h1200"), #"=s\d+(-|$)"#, "=s1200$1")
        }
        if url.contains("i.ytimg.com/vi/") {
            return replacing(url, #"/(?:default|mqdefault|hqdefault|sddefault)\.jpg"#, "/maxresdefault.jpg")
        }
        if url.contains("i.scdn.co/image/") {
            return replacing(replacing(url, "ab67616d0000(?:4851|1e02)", "ab67616d0000b273"),
                             "ab676161(?:0000f178|00005174)", "ab6761610000e5eb")
        }
        return nil
    }

    /// Картинка ли это (JPEG, PNG, WebP, HEIC) — по первым байтам; HTML с ошибкой не сохраняем.
    static func isImage(_ data: Data) -> Bool {
        let b = [UInt8](data.prefix(12))
        if b.starts(with: [0xFF, 0xD8, 0xFF]) { return true }
        if b.starts(with: [0x89, 0x50, 0x4E, 0x47]) { return true }
        if b.count >= 12, b[0 ..< 4] == [0x52, 0x49, 0x46, 0x46], b[8 ..< 12] == [0x57, 0x45, 0x42, 0x50] { return true }
        if b.count >= 12, b[4 ..< 8] == [0x66, 0x74, 0x79, 0x70] { return true } // ftyp — HEIC / AVIF
        return false
    }

    /// Больше — не обложка.
    static let maxBytes = 25 * 1024 * 1024

    /// Первая из ссылок, что ответила картинкой. Сеть — через `Net.configuration` (сторож офлайна).
    static func download(_ urls: [String]) async -> Data? {
        let session = URLSession(configuration: Net.configuration())
        defer { session.finishTasksAndInvalidate() }
        for link in urls.prefix(4) {
            guard let url = URL(string: link),
                  let (data, response) = try? await session.data(from: url),
                  (response as? HTTPURLResponse)?.statusCode == 200,
                  data.count <= maxBytes, isImage(data) else { continue }
            return data
        }
        return nil
    }

    enum Outcome: Equatable, Sendable {
        case saved, noPicture, failed, denied
    }

    #if canImport(Photos)
    /// Скачать и положить в «Фото». Ссылки в журнал не пишем — в них бывают подписи доступа.
    static func saveToPhotos(_ url: String?) async -> Outcome {
        let urls = candidates(url)
        guard !urls.isEmpty else { return .noPicture }
        guard await mayAdd() else { return .denied }
        guard let data = await download(urls) else {
            CrashLog.warn("обложка: ни одна из \(urls.count) ссылок не ответила картинкой")
            return .failed
        }
        return await add(data)
    }

    /// Готовая картинка (карточка строк) — в «Фото», только добавление. Разрешение
    /// может открыть системный диалог; проверяем исходный запрос после него и в транзакции.
    @MainActor
    static func addToPhotos(_ data: Data, current: @escaping @MainActor @Sendable () -> Bool) async -> Outcome {
        guard !Task.isCancelled, current() else { return .failed }
        guard await mayAdd() else { return .denied }
        guard !Task.isCancelled, current() else { return .failed }
        return await addGuarded(data, current: current)
    }

    private static func addGuarded(_ data: Data, current: @escaping @MainActor @Sendable () -> Bool) async -> Outcome {
        let admission = PhotoWriteAdmission()
        return await withTaskCancellationHandler {
            do {
                try await PHPhotoLibrary.shared().performChanges { @Sendable in
                    // Photos runs this closure outside the awaiting task. Ask the live MainActor
                    // identity synchronously, then admit exactly one new asset on the Photos queue.
                    let accepted: Bool
                    if Thread.isMainThread {
                        accepted = MainActor.assumeIsolated { admission.admit(current: current()) }
                    } else {
                        accepted = DispatchQueue.main.sync {
                            MainActor.assumeIsolated { admission.admit(current: current()) }
                        }
                    }
                    guard accepted else { return }
                    PHAssetCreationRequest.forAsset().addResource(with: .photo, data: data, options: nil)
                }
                return admission.wasAdmitted ? .saved : .failed
            } catch {
                CrashLog.warn("картинка: «Фото» не приняли её")
                return .failed
            }
        } onCancel: {
            admission.cancel()
        }
    }

    private static func mayAdd() async -> Bool {
        let status = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
        return status == .authorized || status == .limited
    }

    private static func add(_ data: Data) async -> Outcome {
        do {
            try await PHPhotoLibrary.shared().performChanges {
                PHAssetCreationRequest.forAsset().addResource(with: .photo, data: data, options: nil)
            }
            return .saved
        } catch {
            CrashLog.warn("картинка: «Фото» не приняли её")
            return .failed
        }
    }
    #endif
}


/// Cancellation of an awaiting sheet must also reach the Photos transaction callback.
/// The one accepted entry is the final admission point, not a promise of cancellable OS commits.
final class PhotoWriteAdmission: @unchecked Sendable {
    private let lock = NSLock()
    private var cancelled = false
    private var admitted = false

    func cancel() { lock.withLock { cancelled = true } }

    func admit(current: Bool) -> Bool {
        lock.withLock {
            guard current, !cancelled, !admitted else { return false }
            admitted = true
            return true
        }
    }

    var wasAdmitted: Bool { lock.withLock { admitted } }
}
