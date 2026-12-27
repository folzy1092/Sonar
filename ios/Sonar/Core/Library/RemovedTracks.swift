import Foundation
import Observation

/// Треки, которые SoundCloud удалил (HTTP 404 на потоке) — часто по жалобе правообладателя. Строка
/// трека подписана значком, чтобы не думали, что сломался Sonar. Помнится на устройстве; заиграл — метка снимается.
@Observable
@MainActor
final class RemovedTracks {
    static let shared = RemovedTracks()
    private static let key = "sonar.removed_tracks"
    private static let limit = 500

    private(set) var refs: Set<String>
    private var order: [String]

    init(defaults: UserDefaults = .standard) {
        // @Observable: читать `order` до инициализации всех полей нельзя — через локальную
        let saved = defaults.stringArray(forKey: Self.key) ?? []
        order = saved
        refs = Set(saved)
        self.defaults = defaults
    }

    private let defaults: UserDefaults

    /// Ошибка потока — «трек удалён» (текст `ServiceError.http`, 404 у SoundCloud).
    nonisolated static func isRemoved(ref: String, error: Error) -> Bool {
        guard ref.hasPrefix("sc:"), let error = error as? ServiceError else { return false }
        if error.httpStatus != nil || error.httpService != nil {
            return error.httpStatus == 404 && error.httpService == "SoundCloud"
        }
        return error.message.hasPrefix("SoundCloud: ") && error.message.hasSuffix("(HTTP 404)")
    }

    struct Broken {
        let count: Int
        let allowed: [Track]
        let excluded: Int

        init(tracks: [Track], removed: Set<String>, indices: Set<Int>?) {
            var refs = Set<String>(), admitted = [Track]()
            var held = 0
            for (i, track) in tracks.enumerated() where track.ref.hasPrefix("sc:") && removed.contains(track.ref) {
                refs.insert(track.ref)
                if indices?.contains(i) == false { held += 1 }
                else { admitted.append(track) }
            }
            count = refs.count
            allowed = admitted
            excluded = held
        }
    }

    func mark(_ ref: String, _ on: Bool) {
        guard refs.contains(ref) != on else { return }
        if on {
            order.append(ref)
            if order.count > Self.limit { order.removeFirst(order.count - Self.limit) }
        } else {
            order.removeAll { $0 == ref }
        }
        refs = Set(order)
        defaults.set(order, forKey: Self.key)
    }
}
