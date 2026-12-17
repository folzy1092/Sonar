import Foundation

/// «Авто похожие», как в SoundCloud: любая очередь не обрывается — когда до конца меньше трёх треков,
/// в конец дописываются похожие (от последнего трека и от случайного из твоей части очереди, чтобы
/// продолжение держалось темы). Порт `windows/src/player/autoplay.svelte.ts`; тумблер —
/// `general.similar_autoplay`.
enum Autoplay {
    /// Догружать, когда до конца очереди осталось меньше стольких треков.
    static let left = 3
    /// Сколько похожих дописывать за раз.
    static let batch = 10
    /// Последний трек очереди: дописать ещё раз, когда до его конца осталось столько секунд (IOS_COMPACT Б1) —
    /// чтобы к подгрузке следующего (за 30 с) он уже был в очереди, даже если первая попытка при старте трека
    /// упала по сети.
    static let lastCallSec: Double = 60
    /// Не чаще, чем раз в столько секунд, — тик плеера идёт 4 раза в секунду.
    static let retrySec: Double = 15

    /// Пора ли дописать очередь с тика: играет последний трек (дальше пусто) и до конца ≤ 60 с.
    static func needsLastCall(left: Int, remaining: Double) -> Bool {
        left <= 0 && remaining > 0 && remaining <= lastCallSec
    }

    /// Ключ записи для автоплея; зеркало в `windows/src/player/autoplay.svelte.ts`.
    /// Сравниваем полные имена и названия: суффиксы ремиксов, версии и знаки не выкидываем.
    private struct Recording {
        struct Key: Hashable {
            let artist: String
            let title: String
        }

        let key: Key
        let duration: Int
        let service: ServiceID
        // nil — явно подписанный перезалив, а не независимо подтверждённое имя артиста.
        let artistRef: String?

        func matches(_ other: Recording) -> Bool {
            guard abs(duration - other.duration) <= TrackMatch.maxDurationDiffMs else { return false }
            switch (artistRef, other.artistRef) {
            case (nil, nil): return false
            case let (a?, b?): return service != other.service || a == b
            default: return true
            }
        }

        private static let creditSeparator = Pattern(#"\s+[-–—]\s+"#)

        private static func normalized(_ s: String) -> String {
            s.precomposedStringWithCanonicalMapping.lowercased().split(whereSeparator: \.isWhitespace).joined(separator: " ")
        }

        static func keys(for track: Track) -> [Recording] {
            guard track.durationMs > 0, let source = ServiceRegistry.parse(ref: track.ref),
                  source.kind == .track, source.info.implemented, source.info.id != .local,
                  let artist = track.artists.first, let credit = ServiceRegistry.parse(ref: artist.ref),
                  credit.kind == .artist, credit.info.id == source.info.id,
                  !artist.ref.hasSuffix(":"), !artist.ref.hasSuffix(":0")
            else { return [] }
            let name = normalized(artist.name)
            let title = normalized(track.title)
            guard !name.isEmpty, !title.isEmpty else { return [] }
            let service = source.info.id

            var result = [Recording(key: Key(artist: name, title: title), duration: track.durationMs,
                                    service: service, artistRef: artist.ref)]
            if service == .sc {
                // Только один явный «Артист — Трек». Такой разбор должен подтвердить другой трек
                // с полным совпадением имени и названия, два предположения друг друга не подтверждают.
                let parts = creditSeparator.split(title)
                if parts.count == 2, !parts[0].isEmpty, !parts[1].isEmpty {
                    result.append(Recording(key: Key(artist: parts[0], title: parts[1]), duration: track.durationMs,
                                            service: service, artistRef: nil))
                }
            }
            return result
        }
    }

    /// Похожие для продолжения: списки от разных сидов чередуются; без треков из очереди, 👎, артистов
    /// «Никогда» (`never`), недоступных и повторов; не больше n.
    /// Дубли записи отсеиваем только из новых похожих, не из самой очереди.
    static func freshSimilar(_ lists: [[Track]], inQueue: [Track], disliked: (String) -> Bool, limit n: Int,
                             never: (Track) -> Bool = { _ in false }) -> [Track] {
        var seen = Set(inQueue.map(\.ref))
        var recordings: [Recording.Key: [Recording]] = [:]
        for track in inQueue where track.available {
            for key in Recording.keys(for: track) { recordings[key.key, default: []].append(key) }
        }
        var out: [Track] = []
        let longest = lists.map(\.count).max() ?? 0
        for i in 0 ..< longest where out.count < n {
            for list in lists where i < list.count {
                let track = list[i]
                if !track.available || disliked(track.ref) || seen.contains(track.ref) || never(track) { continue }
                let keys = Recording.keys(for: track)
                if keys.contains(where: { key in recordings[key.key]?.contains(where: key.matches) == true }) { continue }
                seen.insert(track.ref)
                for key in keys { recordings[key.key, default: []].append(key) }
                out.append(track)
                if out.count >= n { break }
            }
        }
        return out
    }

    /// Сиды: последний трек очереди и случайный из твоей (не автоплейной) части.
    static func seeds(_ queue: [Track], auto: Set<String>, random: () -> Double = { Double.random(in: 0 ..< 1) }) -> [Track] {
        guard let last = queue.last else { return [] }
        let own = queue.filter { !auto.contains($0.ref) && $0.ref != last.ref }
        guard !own.isEmpty else { return [last] }
        return [last, own[Int(random() * Double(own.count))]]
    }

    /// Где в «Далее» кончается твоя очередь и начинаются похожие автоплея: номер первого похожего
    /// (нет похожих — `upcoming.count`). Порт `queueView` ПК: похожие идут сплошным хвостом.
    static func autoStart(_ upcoming: [Track], auto: Set<String>) -> Int {
        upcoming.firstIndex { auto.contains($0.ref) } ?? upcoming.count
    }

    /// Где в уже сыгранном (`history` и текущий последним) пошли похожие: номер первого похожего, но
    /// только если до него есть что-то твоё — иначе чертой отделять не от чего.
    static func playedBoundary(_ played: [Track], auto: Set<String>) -> Int? {
        guard let first = played.firstIndex(where: { auto.contains($0.ref) }), first > 0 else { return nil }
        return first
    }
}
