import Foundation
import Observation

/// Локальный выбор на время входа. В профиль с настройками и синхронизацию не попадает.
@MainActor @Observable
final class WaveSourceChoice {
    static let shared = WaveSourceChoice()
    private(set) var service: Service?
    private(set) var revision: UInt64 = 0

    func select(_ value: Service?) {
        guard value != service else { return }
        service = value
        revision &+= 1
    }

    func reset() {
        service = nil
        revision &+= 1
    }
}

/// «Никогда» и временная просьба используют те же варианты имени, что контроль повторов.
/// Перезалив с другим ref, исполнитель в названии и совместная запись тоже проверяются.
struct WaveArtistRule: Sendable {
    private let keys: Set<String>

    init(_ artists: Set<String>) {
        keys = Set(artists.map(TitleSplit.fold).filter { !$0.isEmpty })
    }

    func excludes(_ track: Track) -> Bool {
        !keys.isEmpty && !WaveRepeats.keys(track).all.isDisjoint(with: keys)
    }

    static func principal(_ track: Track) -> String? {
        if track.ref.hasPrefix("sc:") || track.ref.hasPrefix("yt:") {
            let parsed = TitleSplit.searchPair(artist: track.artist, title: track.title)
            let key = TitleSplit.fold(parsed.artist)
            if !key.isEmpty, key != TitleSplit.fold(track.artist) { return key }
        }
        return WaveRepeats.keys(track).strong.first
    }
}

/// Обратная связь живёт до конца этой волны. Повторный выбор и запоздавшее
/// «Отменить» проверяются независимо для каждого исполнителя.
struct WaveFeedback: Sendable {
    struct Ticket: Sendable {
        let artist: String
        let id: UUID
    }
    private var tokens: [String: UUID] = [:]
    private(set) var revision: UInt64 = 0
    var artists: Set<String> { Set(tokens.keys) }

    mutating func reduce(_ track: Track) -> Ticket? {
        guard let key = WaveArtistRule.principal(track), tokens[key] == nil else { return nil }
        let ticket = Ticket(artist: key, id: UUID())
        tokens[key] = ticket.id
        revision &+= 1
        return ticket
    }

    mutating func undo(_ ticket: Ticket) -> Bool {
        guard tokens[ticket.artist] == ticket.id else { return false }
        tokens.removeValue(forKey: ticket.artist)
        revision &+= 1
        return true
    }
}

/// Решение по индексам очереди. Одинаковый ref, поставленный вручную, остаётся.
struct WaveUpcomingEdit: Sendable {
    let before: [Int]
    let after: [Int]
    let removed: [Int]
    let position: Int

    init(order: [Int], pos: Int, automatic: Set<Int>, hold: Bool, excluding: (Int) -> Bool) {
        position = pos
        before = order
        let first = pos + (hold ? 2 : 1)
        var kept: [Int] = [], removed: [Int] = []
        for (row, slot) in order.enumerated() {
            if row >= first, automatic.contains(slot), excluding(slot) {
                removed.append(slot)
            } else {
                kept.append(slot)
            }
        }
        self.removed = removed
        after = kept
    }

    /// Разрешаем только приписку в конец. Новые ручные перестановки и уже
    /// принятый переход важнее точного возврата, сам запрет снимается всегда.
    func restored(order: [Int], pos: Int, hold: Bool, allowed: (Int) -> Bool) -> [Int]? {
        guard !removed.isEmpty, pos == position, order.starts(with: after),
              Set(order).isDisjoint(with: removed), removed.allSatisfy(allowed) else { return nil }
        let result = before + order.dropFirst(after.count)
        if hold, result.dropFirst(pos + 1).first != order.dropFirst(pos + 1).first { return nil }
        return result
    }
}
