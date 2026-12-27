import Foundation

/// Один лист на весь плеер. SwiftUI обнуляет ссылку до окончания закрытия.
struct PlayerDialogs {
    enum Source: Hashable {
        case devices, queue, footer, sound, speed, chip, track, lyrics, add
    }

    enum Content {
        case devices, queue, sound, speed, setMap
        case track(TrackMenuItem)
        case lyrics(Track)
        case card(LyricCardRequest)
        case add(Track)
    }

    struct Route: Identifiable {
        let id = UUID()
        let content: Content
    }

    var route: Route?
    private(set) var source: Source?
    var busy: Bool { source != nil }

    mutating func present(_ content: Content, from source: Source) -> Bool {
        guard !busy else { return false }
        self.source = source
        route = Route(content: content)
        return true
    }

    mutating func close(_ id: UUID) -> Bool {
        guard route?.id == id else { return false }
        route = nil
        return true
    }

    mutating func dismissed() -> Source? {
        guard route == nil else { return nil }
        defer { source = nil }
        return source
    }
}
