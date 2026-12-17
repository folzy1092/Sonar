import Foundation

// Контракт добровольной статистики запусков. Отдельно от журнала сбоев и статистики Mix.
// Модель пока не подключена к приложению: создание и отправка требуют отдельного согласия.
// Значения Sendable; изменение и хранение экземпляра отвечает вызывающая служба.
enum LaunchTelemetry {
    static let maxEvents = 100
    static let maxAge: Int64 = 14 * 24 * 60 * 60 * 1_000
    static let maxFuture: Int64 = 60 * 60 * 1_000
    static let maxDuration: Int64 = 7 * 24 * 60 * 60 * 1_000
    static let maxStoredBytes = 200_000

    enum Kind: String, Codable, Sendable { case start, clean, crash }
    enum Category: String, Codable, Sendable { case native, managed, fatal, other }
    enum Channel: String, Codable, Sendable { case release, beta, dev }
    enum Family: String, Codable, Sendable { case iphone, ipad, other }

    struct Event: Codable, Equatable, Sendable {
        let event_id: String
        let observation_id: String
        let installation_id: String
        let kind: Kind
        let occurred_at: Int64
        let observation_started_at: Int64
        let platform: String
        let app_version: String
        let build_id: String
        let channel: Channel
        let os_major: Int
        let device_family: Family
        let category: Category?
        let fingerprint: String?

        func valid(now: Int64) -> Bool {
            guard LaunchTelemetry.uuid(event_id), LaunchTelemetry.uuid(observation_id),
                  LaunchTelemetry.uuid(installation_id),
                  occurred_at >= now - LaunchTelemetry.maxAge, occurred_at <= now + LaunchTelemetry.maxFuture,
                  platform == "ios", LaunchTelemetry.version(app_version), LaunchTelemetry.build(build_id),
                  (0...999).contains(os_major) else { return false }
            let (duration, overflow) = occurred_at.subtractingReportingOverflow(observation_started_at)
            guard !overflow, duration >= 0, duration <= LaunchTelemetry.maxDuration,
                  kind != .start || duration == 0 else { return false }
            if kind == .crash {
                guard category != nil, let fingerprint else { return false }
                return LaunchTelemetry.matches(fingerprint, #"^[0-9a-f]{64}$"#)
            }
            return category == nil && fingerprint == nil
        }
    }

    struct Identity: Codable, Equatable, Sendable {
        let build_id: String
        let installation_id: String
        let created_at: Int64
    }

    struct Queue: Codable, Equatable, Sendable {
        private(set) var v = 1
        private(set) var identity: Identity?
        private(set) var events: [Event] = []

        /// Отключённое согласие не восстанавливает ни псевдоним, ни очередь с диска.
        static func restore(_ data: Data?, consent: Bool, now: Int64) -> Queue {
            guard consent, let data, data.count <= LaunchTelemetry.maxStoredBytes,
                  var queue = try? JSONDecoder().decode(Queue.self, from: data), queue.v == 1 else { return Queue() }
            var ids = Set<String>()
            queue.events = Array(queue.events.filter { $0.valid(now: now) && ids.insert($0.event_id).inserted }
                .suffix(LaunchTelemetry.maxEvents))
            if let identity = queue.identity,
               !(LaunchTelemetry.build(identity.build_id) && LaunchTelemetry.uuid(identity.installation_id)
                 && identity.created_at <= now && now - identity.created_at < LaunchTelemetry.maxAge) {
                queue.identity = nil
            }
            return queue
        }

        /// Новый псевдоним для новой сборки или по истечении 14 суток.
        mutating func identity(for buildID: String, consent: Bool, now: Int64,
                               makeUUID: () -> String = { UUID().uuidString.lowercased() }) -> Identity? {
            guard consent else { clear(); return nil }
            guard LaunchTelemetry.build(buildID) else { return nil }
            if let identity, identity.build_id == buildID, identity.created_at <= now,
               now - identity.created_at < LaunchTelemetry.maxAge { return identity }
            let id = makeUUID()
            guard LaunchTelemetry.uuid(id) else { return nil }
            let next = Identity(build_id: buildID, installation_id: id, created_at: now)
            identity = next
            return next
        }

        @discardableResult
        mutating func append(_ event: Event, consent: Bool, now: Int64) -> Bool {
            guard consent else { clear(); return false }
            guard event.valid(now: now), !events.contains(where: { $0.event_id == event.event_id }) else { return false }
            events = Array((events.filter { $0.valid(now: now) } + [event]).suffix(LaunchTelemetry.maxEvents))
            return true
        }

        /// Офлайн никогда не возвращает пачку для отправки. Повторный запуск оставляет её на диске.
        func batch(consent: Bool, online: Bool, now: Int64) -> Batch? {
            guard consent, online else { return nil }
            let eligible = Array(events.filter { $0.valid(now: now) }.prefix(50))
            return eligible.isEmpty ? nil : Batch(events: eligible)
        }

        /// Вызывается только после подтверждения 204; новые события не затрагиваются.
        mutating func acknowledge(_ ids: Set<String>) { events.removeAll { ids.contains($0.event_id) } }
        mutating func clear() { self = Queue() }
    }

    struct Batch: Encodable, Sendable {
        let v = 1
        let events: [Event]
    }

    private static func matches(_ value: String, _ pattern: String) -> Bool {
        guard let range = value.range(of: pattern, options: .regularExpression) else { return false }
        return range.lowerBound == value.startIndex && range.upperBound == value.endIndex
    }
    private static func uuid(_ value: String) -> Bool {
        matches(value, #"^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$"#)
    }
    private static func version(_ value: String) -> Bool {
        matches(value, #"^[0-9]{1,9}(\.[0-9]{1,9}){1,3}$"#)
    }
    private static func build(_ value: String) -> Bool {
        matches(value, #"^[0-9]{1,20}$"#)
    }
}
