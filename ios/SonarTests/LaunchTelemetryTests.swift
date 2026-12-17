import Foundation
import XCTest
@testable import Sonar

/// Статистика запусков и сбоев (API.md §5ж, v2): чистые правила очереди, отпечаток, исходы, ответ сервера — без сети и диска.
final class LaunchTelemetryTests: XCTestCase {
    private typealias LT = LaunchTelemetry
    private let now: Int64 = 2_000_000_000_000
    private let day: Int64 = 24 * 60 * 60 * 1_000
    private let sampleHash = String(repeating: "a", count: 64)
    private var counter = 0

    private func uid(_ n: Int) -> String { String(format: "00000000-0000-4000-8000-%012d", n) }

    private func meta(build: String = "1442") -> LT.Metadata {
        LT.Metadata(app_version: "1.0.1", build_id: build, channel: .release, os_major: 18, device_family: .iphone)
    }

    private func event(id: Int, observation: Int = 1, kind: LT.Kind = .start, started: Int64? = nil, at: Int64? = nil,
                       category: LT.Category? = nil, fingerprint: String? = nil) -> LT.Event {
        let start = started ?? now
        return LT.Event(event_id: uid(id), observation_id: uid(observation), kind: kind, occurred_at: at ?? start,
                        observation_started_at: start, platform: "ios", app_version: "1.0.1", build_id: "1442",
                        channel: .release, os_major: 18, device_family: .iphone, category: category, fingerprint: fingerprint)
    }

    private func crashEvent(id: Int, observation: Int, started: Int64? = nil) -> LT.Event {
        event(id: id, observation: observation, kind: .crash, started: started, category: .native, fingerprint: sampleHash)
    }

    private func nextID() -> String {
        counter += 1
        return uid(900 + counter)
    }

    // MARK: - Схема события

    func testEventsFollowServerSchema() {
        XCTAssertTrue(LT.valid(event(id: 1), now: now))
        XCTAssertFalse(LT.valid(LT.Event(event_id: "x", observation_id: uid(1), kind: .start, occurred_at: now,
                                         observation_started_at: now, platform: "ios", app_version: "1.0.1", build_id: "1",
                                         channel: .release, os_major: 18, device_family: .iphone, category: nil, fingerprint: nil),
                                now: now))
        XCTAssertFalse(LT.valid(LT.Event(event_id: uid(1), observation_id: uid(1), kind: .start, occurred_at: now,
                                         observation_started_at: now, platform: "windows", app_version: "1.0.1", build_id: "1",
                                         channel: .release, os_major: 18, device_family: .iphone, category: nil, fingerprint: nil),
                                now: now))
        for version in ["1", "1.2.3.4.5", "1234567890.2", "1.0-beta"] {
            let bad = LT.Event(event_id: uid(1), observation_id: uid(1), kind: .start, occurred_at: now, observation_started_at: now,
                               platform: "ios", app_version: version, build_id: "1", channel: .release, os_major: 18,
                               device_family: .iphone, category: nil, fingerprint: nil)
            XCTAssertFalse(LT.valid(bad, now: now), version)
        }
        let badBuild = LT.Event(event_id: uid(1), observation_id: uid(1), kind: .start, occurred_at: now, observation_started_at: now,
                                platform: "ios", app_version: "1.0.1", build_id: "1a", channel: .release, os_major: 18,
                                device_family: .iphone, category: nil, fingerprint: nil)
        XCTAssertFalse(LT.valid(badBuild, now: now))
        XCTAssertFalse(LT.valid(event(id: 1, kind: .crash), now: now))
        XCTAssertFalse(LT.valid(event(id: 1, category: .fatal), now: now))
        XCTAssertFalse(LT.valid(event(id: 1, kind: .crash, category: .fatal, fingerprint: "ABC"), now: now))
        XCTAssertTrue(LT.valid(crashEvent(id: 1, observation: 1), now: now))
    }

    func testTimeWindows() {
        // старт не раньше 14 суток; из будущего — не дальше 5 минут
        XCTAssertTrue(LT.valid(event(id: 1, started: now - LT.maxAge), now: now))
        XCTAssertFalse(LT.valid(event(id: 1, started: now - LT.maxAge - 1), now: now))
        XCTAssertTrue(LT.valid(event(id: 1, started: now + LT.maxFuture), now: now))
        XCTAssertFalse(LT.valid(event(id: 1, started: now + LT.maxFuture + 1), now: now))
        // исход — не позже 7 суток после старта, не раньше старта; у start времена равны
        XCTAssertTrue(LT.valid(event(id: 1, kind: .clean, started: now - 7 * day, at: now), now: now))
        XCTAssertFalse(LT.valid(event(id: 1, kind: .clean, started: now - 7 * day - 1, at: now), now: now))
        XCTAssertFalse(LT.valid(event(id: 1, kind: .clean, started: now, at: now - 1), now: now))
        XCTAssertFalse(LT.valid(event(id: 1, kind: .start, started: now - 1, at: now), now: now))
        XCTAssertFalse(LT.valid(event(id: 1, kind: .clean, started: Int64.min, at: now), now: now))
    }

    func testJSONHasOnlyContractFields() throws {
        let start = try JSONSerialization.jsonObject(with: JSONEncoder().encode(event(id: 1))) as? [String: Any] ?? [:]
        XCTAssertEqual(Set(start.keys), ["event_id", "observation_id", "kind", "occurred_at", "observation_started_at",
                                         "platform", "app_version", "build_id", "channel", "os_major", "device_family"])
        XCTAssertNil(start["installation_id"])
        let crash = try JSONSerialization.jsonObject(with: JSONEncoder().encode(crashEvent(id: 2, observation: 1))) as? [String: Any] ?? [:]
        XCTAssertEqual(crash["category"] as? String, "native")
        XCTAssertEqual((crash["fingerprint"] as? String)?.count, 64)
        let body = try JSONSerialization.jsonObject(with: JSONEncoder().encode(LT.Batch(events: [event(id: 1)]))) as? [String: Any] ?? [:]
        XCTAssertEqual(body["v"] as? Int, 2)
        XCTAssertEqual(Set(body.keys), ["v", "events"])
    }

    // MARK: - Вытеснение и очередь

    func testEvictionRemovesWholeOldestObservation() {
        // 51 наблюдение по два события: переполнение на два — уходит самое старое целиком
        var events: [LT.Event] = []
        for n in 1...51 {
            let started = now - Int64(60 - n) * 1_000
            events.append(event(id: n * 2, observation: n, started: started))
            events.append(event(id: n * 2 + 1, observation: n, kind: .clean, started: started, at: started + 5))
        }
        let kept = LT.evict(events)
        XCTAssertEqual(kept.count, 100)
        XCTAssertFalse(kept.contains { $0.observation_id == uid(1) })
        XCTAssertTrue(kept.contains { $0.observation_id == uid(2) })
        XCTAssertEqual(Set(kept.map(\.observation_id)).count, 50)
    }

    func testEvictionKeepsCrashedObservationsLast() {
        var events: [LT.Event] = [event(id: 1, observation: 1, started: now - 100_000),
                                  crashEvent(id: 2, observation: 1, started: now - 100_000)]
        for n in 2...60 { events.append(event(id: 100 + n, observation: n, started: now - Int64(n) * 1_000)) }
        let kept = LT.evict(events)
        // всё влезает: ничего не вытеснено
        XCTAssertEqual(kept.count, events.count)
        // теперь переполнение — сбойное самое старое наблюдение остаётся, уходят чистые
        for n in 61...120 { events.append(event(id: 100 + n, observation: n, started: now - Int64(n) * 1_000)) }
        let evicted = LT.evict(events)
        XCTAssertEqual(evicted.count, 100)
        XCTAssertTrue(evicted.contains { $0.observation_id == uid(1) && $0.kind == .crash })
        XCTAssertFalse(evicted.contains { $0.observation_id == uid(120) })
        XCTAssertFalse(evicted.contains { $0.observation_id == uid(119) })
    }

    func testEvictionOnlyCrashedDropsOldestCrashed() {
        var events: [LT.Event] = []
        for n in 1...101 { events.append(crashEvent(id: n, observation: n, started: now - Int64(200 - n) * 1_000)) }
        let kept = LT.evict(events)
        XCTAssertEqual(kept.count, 100)
        XCTAssertFalse(kept.contains { $0.observation_id == uid(1) })
    }

    func testEqualTimesDropFirstQueued() {
        var events: [LT.Event] = []
        for n in 1...101 { events.append(event(id: n, observation: n, started: now)) }
        let kept = LT.evict(events)
        XCTAssertFalse(kept.contains { $0.observation_id == uid(1) })
        XCTAssertTrue(kept.contains { $0.observation_id == uid(101) })
    }

    func testPruneDropsInvalidAndDuplicates() {
        let old = event(id: 1, observation: 1, started: now - LT.maxAge - 1)
        let kept = LT.pruneEvents([old, event(id: 2, observation: 2), event(id: 2, observation: 2), event(id: 3, observation: 3, kind: .crash)],
                                  now: now)
        XCTAssertEqual(kept.map(\.event_id), [uid(2)])
    }

    func testEnqueueTracksOpenObservations() {
        var queue = LT.Queue()
        queue = LT.enqueue(queue, event(id: 1, observation: 1), now: now) ?? queue
        XCTAssertEqual(queue.open.map(\.observation_id), [uid(1)])
        XCTAssertNil(LT.enqueue(queue, event(id: 1, observation: 1), now: now), "тот же event_id")
        let outcome = event(id: 2, observation: 1, kind: .clean, started: now, at: now + 10)
        queue = LT.enqueue(queue, outcome, now: now + 10) ?? queue
        XCTAssertTrue(queue.open.isEmpty)
        XCTAssertEqual(queue.events.count, 2)
    }

    func testOpenObservationsExpireAfterSevenDaysAndAreBounded() {
        var open: [LT.Event] = []
        for n in 1...25 { open.append(event(id: n, observation: n, started: now - Int64(n) * 1_000)) }
        open.append(event(id: 99, observation: 99, started: now - 7 * day - 1))
        let pruned = LT.pruneOpen(open, events: [], now: now)
        XCTAssertEqual(pruned.count, LT.maxOpenObservations)
        XCTAssertFalse(pruned.contains { $0.observation_id == uid(99) })
        XCTAssertFalse(pruned.contains { $0.observation_id == uid(25) }, "самые старые уходят")
    }

    func testAcknowledgeKeepsNewEvents() {
        let queue = LT.Queue(events: [event(id: 1, observation: 1), event(id: 2, observation: 2), event(id: 3, observation: 3)], open: [])
        let next = LT.acknowledge(queue, ids: [uid(1), uid(2)])
        XCTAssertEqual(next.events.map(\.event_id), [uid(3)])
    }

    // MARK: - Пачки

    func testBatchHasAtMostFiftyEvents() {
        let events = (1...80).map { event(id: $0, observation: $0) }
        let batch = LT.takeBatch(events)
        XCTAssertEqual(batch.count, 50)
        XCTAssertEqual(batch.first?.event_id, uid(1))
        XCTAssertLessThanOrEqual(LT.batchBytes(batch), LT.maxBatchBytes)
    }

    func testBatchHasAtMost32KiB() {
        // события с раздутым полем — настоящие короче, но граница должна держаться при любом размере
        let fat = (1...40).map { n in
            LT.Event(event_id: uid(n), observation_id: uid(n), kind: .start, occurred_at: now, observation_started_at: now,
                     platform: "ios", app_version: String(repeating: "1", count: 2_000), build_id: "1", channel: .release,
                     os_major: 18, device_family: .iphone, category: nil, fingerprint: nil)
        }
        let batch = LT.takeBatch(fat)
        XCTAssertGreaterThan(batch.count, 0)
        XCTAssertLessThan(batch.count, 40)
        XCTAssertLessThanOrEqual(LT.batchBytes(batch), 32 * 1_024)
        XCTAssertGreaterThan(LT.batchBytes(Array(fat.prefix(batch.count + 1))), 32 * 1_024)
        XCTAssertTrue(LT.takeBatch([]).isEmpty)
    }

    // MARK: - Файл очереди

    func testQueueRoundTripAndRejectsOldVersion() throws {
        let queue = LT.Queue(events: [event(id: 1, observation: 1)], open: [event(id: 1, observation: 1)])
        let data = try XCTUnwrap(LT.encodeQueue(queue))
        XCTAssertEqual(LT.parseQueue(data, consent: true, now: now), queue)
        XCTAssertEqual(LT.parseQueue(data, consent: false, now: now), LT.Queue(), "без согласия ничего не восстанавливаем")
        // прежняя очередь v1 с псевдонимом установки — выбрасывается целиком
        let v1 = """
        {"v":1,"identity":{"build_id":"1442","installation_id":"\(uid(7))","created_at":\(now)},"events":[]}
        """
        XCTAssertEqual(LT.parseQueue(Data(v1.utf8), consent: true, now: now), LT.Queue())
        XCTAssertEqual(LT.parseQueue(Data("не json".utf8), consent: true, now: now), LT.Queue())
        XCTAssertEqual(LT.parseQueue(nil, consent: true, now: now), LT.Queue())
        XCTAssertEqual(LT.parseQueue(Data(count: LT.maxStoredBytes + 1), consent: true, now: now), LT.Queue())
    }

    func testParseSkipsBrokenElementsAndDropsExtraFields() throws {
        let good = String(decoding: try JSONEncoder().encode(event(id: 1, observation: 1)), as: UTF8.self)
        let withExtra = good.dropLast() + #","installation_id":"\#(uid(5))","name":"секрет"}"#
        let raw = #"{"v":2,"events":[\#(withExtra),{"kind":"boom"},5]}"#
        let queue = LT.parseQueue(Data(raw.utf8), consent: true, now: now)
        XCTAssertEqual(queue.events.count, 1)
        let again = String(decoding: LT.encodeQueue(queue) ?? Data(), as: UTF8.self)
        XCTAssertFalse(again.contains("installation_id"))
        XCTAssertFalse(again.contains("секрет"))
    }

    // MARK: - Метаданные

    func testMetadataNeedsBuildNumber() {
        let ok = LT.metadata(shortVersion: "1.0.1", bundleVersion: "1442", channel: "beta", osMajor: 18, machine: "iPhone16,1")
        XCTAssertEqual(ok, LT.Metadata(app_version: "1.0.1", build_id: "1442", channel: .beta, os_major: 18, device_family: .iphone))
        XCTAssertNil(LT.metadata(shortVersion: "1.0.1", bundleVersion: nil, channel: "release", osMajor: 18, machine: "iPhone16,1"))
        XCTAssertNil(LT.metadata(shortVersion: "1.0.1", bundleVersion: "0", channel: "release", osMajor: 18, machine: "iPhone16,1"))
        XCTAssertNil(LT.metadata(shortVersion: "1.0.1", bundleVersion: "000", channel: "release", osMajor: 18, machine: "iPhone16,1"))
        // локальная сборка: CURRENT_PROJECT_VERSION по умолчанию «1» — ничего не собираем
        XCTAssertNil(LT.metadata(shortVersion: "1.0.1", bundleVersion: "1", channel: "release", osMajor: 18, machine: "iPhone16,1"))
        XCTAssertNil(LT.metadata(shortVersion: "1.0.1", bundleVersion: "0001", channel: "release", osMajor: 18, machine: "iPhone16,1"))
        XCTAssertEqual(LT.metadata(shortVersion: "1.0.1", bundleVersion: "2", channel: "release", osMajor: 18, machine: "iPhone16,1")?.build_id, "2")
        XCTAssertEqual(LT.metadata(shortVersion: "1.0.1", bundleVersion: "10", channel: "release", osMajor: 18, machine: "iPhone16,1")?.build_id, "10")
        XCTAssertNil(LT.metadata(shortVersion: "1.0.1", bundleVersion: "12b", channel: "release", osMajor: 18, machine: "iPhone16,1"))
        XCTAssertNil(LT.metadata(shortVersion: "1", bundleVersion: "1442", channel: "release", osMajor: 18, machine: "iPhone16,1"))
        XCTAssertNil(LT.metadata(shortVersion: nil, bundleVersion: "1442", channel: "release", osMajor: 18, machine: "iPhone16,1"))
        XCTAssertEqual(LT.metadata(shortVersion: "1.0.1", bundleVersion: "7", channel: "что-то", osMajor: 17, machine: "iPad14,3")?.channel, .release)
        XCTAssertEqual(LT.family(machine: "iPad14,3"), .ipad)
        XCTAssertEqual(LT.family(machine: "iPhone15,2"), .iphone)
        XCTAssertEqual(LT.family(machine: "iPod9,1"), .other)
        XCTAssertEqual(LT.family(machine: "arm64"), .other)
    }

    // MARK: - Отпечаток

    func testFingerprintMatchesContract() {
        let native = LT.CrashSignature(category: .native, type: "SIGSEGV", frames: [])
        XCTAssertEqual(LT.fingerprint(native), "3c1fd69c8dd38042d1fe09fe9e4dbf37361e28341e7f7c53eb49a5a95b7eb56b")
        let managed = LT.CrashSignature(category: .managed, type: "NSInvalidArgumentException",
                                        frames: ["Sonar::Foo.bar()", "Sonar::Baz.qux()"])
        XCTAssertEqual(LT.fingerprint(managed), "70264c58c553b03967c233ad422981d60905aa37d2146d9c3646ab56af3e456c")
        XCTAssertEqual(LT.fingerprint(managed), LT.fingerprint(managed))
        XCTAssertEqual(LT.fingerprint(managed).count, 64)
        let frames = (1...9).map { "Sonar::f\($0)" }
        let capped = LT.fingerprint(LT.CrashSignature(category: .native, type: "SIGABRT", frames: frames))
        XCTAssertEqual(capped, LT.fingerprint(LT.CrashSignature(category: .native, type: "SIGABRT", frames: Array(frames.prefix(5)))))
    }

    func testSignalMarkerGivesNativeTypeOnlyWithoutSymbols() {
        var marker = CrashMarker()
        marker.signal = 11
        marker.frames = [0x1_0000_1234, 0x1_0000_5678]
        // адреса без имён — кадров нет
        let signature = LT.signature(marker: marker, stack: ["Sonar + 0x1234", "Sonar + 0x5678", "0x1a2b3c4d5"])
        XCTAssertEqual(signature, LT.CrashSignature(category: .native, type: "SIGSEGV", frames: []))
        marker.signal = 99
        XCTAssertEqual(LT.signature(marker: marker, stack: []).type, "SIG99")
    }

    func testSignalMarkerTakesOwnNamedFramesWithoutAddresses() {
        var marker = CrashMarker()
        marker.signal = 5
        let stack = [
            "Sonar + 0x10  Sonar sonarSignalHandler + 12",
            "libsystem_platform.dylib _sigtramp + 56  (0x1a2b3c4d5)",
            "Sonar + 0x1a2b  Sonar $s5Sonar6PlayerC4playyyF + 44",
            "Sonar + 0x1a3c  Sonar $s5Sonar5QueueC4nextAA5TrackVSgyF + 8",
            "Sonar + 0x1a4d",
            "Sonar + 0x1a5e  Sonar mainThing + 1",
            "Sonar + 0x1a5f  Sonar f3 + 1", "Sonar + 0x1a60  Sonar f4 + 1", "Sonar + 0x1a61  Sonar f5 + 1",
            "Sonar + 0x1a62  Sonar f6 + 1",
        ]
        let signature = LT.signature(marker: marker, stack: stack)
        XCTAssertEqual(signature.category, .native)
        XCTAssertEqual(signature.type, "SIGTRAP")
        XCTAssertEqual(signature.frames.count, 5)
        XCTAssertEqual(signature.frames.first, "Sonar::$s5Sonar6PlayerC4playyyF")
        XCTAssertFalse(signature.frames.contains { $0.contains("sonarSignalHandler") })
        XCTAssertFalse(signature.frames.contains { $0.contains("0x") || $0.contains(" + ") })
        XCTAssertEqual(signature.frames.last, "Sonar::f4")
    }

    func testExceptionMarkerIsManagedAndIgnoresReason() {
        var marker = CrashMarker()
        marker.signal = 6
        marker.exceptionName = "NSInvalidArgumentException"
        marker.exceptionReason = "-[__NSArrayM objectAtIndex:]: index 3 beyond bounds for user /Users/ivan/secret.mp3"
        marker.exceptionSymbols = [
            "0   CoreFoundation                      0x00000001804f8a5c __exceptionPreprocess + 164",
            "1   libobjc.A.dylib                     0x000000018005c000 objc_exception_throw + 88",
            "2   Sonar                               0x0000000104a1b2c4 $s5Sonar5QueueC4nextyyF + 120",
            "3   Sonar                               0x0000000104a1b999 -[Foo bar:] + 16",
            "4   Sonar                               0x0000000104a1c000 0x0000000104a1c000 + 4",
            "5   Sonar                               0x0000000104a1d000 /Users/ivan/Sonar/Player.swift + 4",
        ]
        let signature = LT.signature(marker: marker, stack: ["Sonar + 0x1  Sonar ignored + 1"])
        XCTAssertEqual(signature.category, .managed)
        XCTAssertEqual(signature.type, "NSInvalidArgumentException")
        XCTAssertEqual(signature.frames, ["Sonar::$s5Sonar5QueueC4nextyyF", "Sonar::-[Foo bar:]"])
        marker.exceptionName = "Что-то пошло не так: /Users/ivan"
        XCTAssertEqual(LT.signature(marker: marker, stack: []).type, "NSException")
    }

    func testMetricKitTakesOnlyWhatMarkerCannotCatch() {
        var watchdog = MetricCrash()
        watchdog.signal = 9
        watchdog.terminationReason = "Namespace RUNNINGBOARD, Code 0x8badf00d"
        XCTAssertEqual(LT.signature(metric: watchdog), LT.CrashSignature(category: .fatal, type: "watchdog", frames: []))

        var other = MetricCrash()
        other.exceptionType = 3
        XCTAssertEqual(LT.signature(metric: other), LT.CrashSignature(category: .other, type: "EXC_3", frames: []))
        XCTAssertEqual(LT.signature(metric: MetricCrash())?.type, "unknown")
        var zeroSignal = MetricCrash()
        zeroSignal.signal = 0
        XCTAssertEqual(LT.signature(metric: zeroSignal)?.category, .other)

        // сигнал и исключение закрывает crash.marker — из MetricKit их не берём
        var exception = MetricCrash()
        exception.signal = 6
        exception.exceptionReason = "NSRangeException: индекс 4 за границами /private/var/mobile/секрет"
        XCTAssertNil(LT.signature(metric: exception))
        var native = MetricCrash()
        native.signal = 11
        XCTAssertNil(LT.signature(metric: native))
        var textOnly = MetricCrash()
        textOnly.exceptionReason = "просто текст сообщения без имени"
        XCTAssertNil(LT.signature(metric: textOnly))
    }

    func testMetricKitSignalAndExceptionGiveNothing() throws {
        let start = event(id: 1, observation: 1, started: now - 2 * day)
        let current = event(id: 2, observation: 2, started: now - 1_000)
        var queue = LT.Queue()
        for item in [start, current] { queue = try XCTUnwrap(LT.enqueue(queue, item, now: now)) }
        var native = MetricCrash()
        native.signal = 11
        var exception = MetricCrash()
        exception.exceptionReason = "NSRangeException: индекс"
        for crash in [native, exception] {
            XCTAssertNil(LT.metricCandidate(queue, crash: crash, fromMs: now - 3 * day, toMs: now, current: uid(2)))
        }
        let next = LT.applyMetric(queue, crashes: [native, exception], fromMs: now - 3 * day, toMs: now, current: uid(2), now: now) { self.nextID() }
        XCTAssertEqual(next, queue, "дубля сбоя нет")
    }

    // MARK: - Исходы

    func testOutcomeEventKeepsStartFieldsAndChecksWindow() throws {
        let start = event(id: 1, observation: 1, started: now - 1_000)
        let clean = try XCTUnwrap(LT.outcomeEvent(start, LT.Outcome(kind: .clean, occurredAt: now - 500), eventID: uid(2), now: now))
        XCTAssertEqual(clean.kind, .clean)
        XCTAssertEqual(clean.observation_id, start.observation_id)
        XCTAssertEqual(clean.observation_started_at, start.observation_started_at)
        XCTAssertEqual(clean.build_id, start.build_id)
        XCTAssertTrue(LT.valid(clean, now: now))
        XCTAssertNil(LT.outcomeEvent(start, LT.Outcome(kind: .clean, occurredAt: start.observation_started_at - 1), eventID: uid(2), now: now))
        XCTAssertNil(LT.outcomeEvent(start, LT.Outcome(kind: .clean, occurredAt: now + LT.maxFuture + 1), eventID: uid(2), now: now))
        XCTAssertNil(LT.outcomeEvent(start, LT.Outcome(kind: .crash, occurredAt: now), eventID: uid(2), now: now), "у сбоя нет категории")
        let late = LT.Outcome(kind: .crash, occurredAt: start.observation_started_at + LT.maxOutcomeDelay + 1, category: .native, fingerprint: sampleHash)
        XCTAssertNil(LT.outcomeEvent(start, late, eventID: uid(2), now: now + 8 * day))
        // просроченное наблюдение (старше 7 суток) исхода не получает
        let old = event(id: 5, observation: 5, started: now - 7 * day - 1)
        XCTAssertNil(LT.outcomeEvent(old, LT.Outcome(kind: .clean, occurredAt: now), eventID: uid(6), now: now))
        // исход на границе окна
        let edge = event(id: 7, observation: 7, started: now - 7 * day)
        XCTAssertNotNil(LT.outcomeEvent(edge, LT.Outcome(kind: .clean, occurredAt: now), eventID: uid(8), now: now))
        XCTAssertNil(LT.outcomeEvent(clean, LT.Outcome(kind: .clean, occurredAt: now), eventID: uid(9), now: now), "не старт")
    }

    func testPreviousOutcomeCrashBeatsCleanAndNothingStaysOpen() throws {
        let marker = LT.Marker(observation_id: uid(1), started_at: now - 10_000, outcome: "clean", outcome_at: now - 5_000)
        var crashMarker = CrashMarker()
        crashMarker.signal = 11
        crashMarker.time = Date(timeIntervalSince1970: Double(now - 3_000) / 1_000)
        let crash = PreviousLaunchCrash(marker: crashMarker, stack: [])
        let withCrash = try XCTUnwrap(LT.previousOutcome(marker: marker, crash: crash, now: now))
        XCTAssertEqual(withCrash.kind, .crash)
        XCTAssertEqual(withCrash.occurredAt, now - 3_000)
        XCTAssertEqual(withCrash.category, .native)
        XCTAssertEqual(withCrash.fingerprint?.count, 64)
        let clean = try XCTUnwrap(LT.previousOutcome(marker: marker, crash: nil, now: now))
        XCTAssertEqual(clean, LT.Outcome(kind: .clean, occurredAt: now - 5_000))
        let open = LT.Marker(observation_id: uid(1), started_at: now - 10_000, outcome: nil, outcome_at: nil)
        XCTAssertNil(LT.previousOutcome(marker: open, crash: nil, now: now))
        // время сбоя вне окна подтягивается к границам
        crashMarker.time = Date(timeIntervalSince1970: Double(now - 99_000) / 1_000)
        XCTAssertEqual(LT.previousOutcome(marker: open, crash: PreviousLaunchCrash(marker: crashMarker, stack: []), now: now)?.occurredAt,
                       now - 10_000)
    }

    func testFinishPreviousNeedsItsStartAndOnlyOneOutcome() throws {
        let start = event(id: 1, observation: 1, started: now - 10_000)
        let marker = LT.Marker(observation_id: uid(1), started_at: now - 10_000, outcome: "clean", outcome_at: now - 9_000)
        let outcome = LT.Outcome(kind: .clean, occurredAt: now - 9_000)
        let queue = try XCTUnwrap(LT.enqueue(LT.Queue(), start, now: now))
        let done = try XCTUnwrap(LT.finishPrevious(queue, marker: marker, outcome: outcome, eventID: uid(2), now: now))
        XCTAssertEqual(done.events.map(\.kind), [.start, .clean])
        XCTAssertTrue(done.open.isEmpty)
        XCTAssertNil(LT.finishPrevious(done, marker: marker, outcome: outcome, eventID: uid(3), now: now), "второй исход не нужен")
        XCTAssertNil(LT.finishPrevious(LT.Queue(), marker: marker, outcome: outcome, eventID: uid(4), now: now), "старта нет")
        let other = LT.Marker(observation_id: uid(1), started_at: now - 9_999, outcome: "clean", outcome_at: nil)
        XCTAssertNil(LT.finishPrevious(queue, marker: other, outcome: outcome, eventID: uid(5), now: now), "другое время старта")
        // старт уже отправлен и снят из очереди: находим его среди открытых
        let sent = LT.acknowledge(queue, ids: [uid(1)])
        XCTAssertTrue(sent.events.isEmpty)
        let late = try XCTUnwrap(LT.finishPrevious(sent, marker: marker, outcome: outcome, eventID: uid(6), now: now))
        XCTAssertEqual(late.events.map(\.kind), [.clean])
    }

    func testMarkerCoding() throws {
        let marker = LT.Marker(observation_id: uid(1), started_at: now, outcome: "clean", outcome_at: now + 1)
        XCTAssertEqual(LT.decodeMarker(LT.encodeMarker(marker)), marker)
        XCTAssertNil(LT.decodeMarker(Data(#"{"observation_id":"x","started_at":1}"#.utf8)))
        XCTAssertNil(LT.decodeMarker(Data(#"{"observation_id":"\#(uid(1))","started_at":1,"outcome":"crash"}"#.utf8)))
        XCTAssertNil(LT.decodeMarker(nil))
    }

    // MARK: - Поздний отчёт MetricKit

    func testMetricKitClosesLatestOpenObservationOfSameBuild() throws {
        let older = event(id: 1, observation: 1, started: now - 3 * day)
        let target = event(id: 2, observation: 2, started: now - 2 * day)
        let current = event(id: 3, observation: 3, started: now - 1_000)
        var queue = LT.Queue()
        for item in [older, target, current] { queue = try XCTUnwrap(LT.enqueue(queue, item, now: now)) }
        var crash = MetricCrash()
        crash.terminationReason = "Code 0x8badf00d"
        crash.appBuild = "1442"
        crash.appVersion = "1.0.1"
        let from = now - 2 * day + 60_000
        let to = now - day
        let next = LT.applyMetric(queue, crashes: [crash], fromMs: from, toMs: to, current: uid(3), now: now) { self.nextID() }
        let crashes = next.events.filter { $0.kind == .crash }
        XCTAssertEqual(crashes.count, 1)
        XCTAssertEqual(crashes.first?.observation_id, uid(2))
        XCTAssertEqual(crashes.first?.category, .fatal)
        XCTAssertEqual(crashes.first?.occurred_at, to)
        XCTAssertFalse(next.open.contains { $0.observation_id == uid(2) })
        XCTAssertTrue(next.open.contains { $0.observation_id == uid(3) }, "текущее наблюдение не трогаем")
        // второй такой же сбой достаётся следующему незакрытому
        let two = LT.applyMetric(queue, crashes: [crash, crash], fromMs: from, toMs: to, current: uid(3), now: now) { self.nextID() }
        XCTAssertEqual(Set(two.events.filter { $0.kind == .crash }.map(\.observation_id)), [uid(1), uid(2)])
    }

    func testMetricKitIgnoresOtherBuildsAndWindowsBeforeStart() throws {
        let start = event(id: 1, observation: 1, started: now - 2 * day)
        let current = event(id: 2, observation: 2, started: now - 1_000)
        var queue = LT.Queue()
        for item in [start, current] { queue = try XCTUnwrap(LT.enqueue(queue, item, now: now)) }
        var crash = MetricCrash()
        crash.exceptionType = 6
        crash.appBuild = "1441"
        XCTAssertNil(LT.metricCandidate(queue, crash: crash, fromMs: now - day, toMs: now, current: uid(2)), "другая сборка")
        crash.appBuild = nil
        XCTAssertNotNil(LT.metricCandidate(queue, crash: crash, fromMs: now - 3 * day, toMs: now, current: uid(2)))
        // окно сбоя кончилось до старта наблюдения
        XCTAssertNil(LT.metricCandidate(queue, crash: crash, fromMs: now - 4 * day, toMs: now - 3 * day, current: uid(2)))
        // окно кончилось до старта более позднего наблюдения — сбой принадлежит прежнему
        let later = event(id: 3, observation: 3, started: now - day)
        let both = try XCTUnwrap(LT.enqueue(queue, later, now: now))
        XCTAssertEqual(LT.metricCandidate(both, crash: crash, fromMs: now - 3 * day, toMs: now - 2 * day + 1_000, current: uid(2))?.observation_id,
                       uid(1))
        XCTAssertEqual(LT.metricCandidate(both, crash: crash, fromMs: now - day, toMs: now, current: uid(2))?.observation_id, uid(3))
        // нет незакрытых — нечего закрывать
        XCTAssertEqual(LT.applyMetric(LT.Queue(), crashes: [crash], fromMs: 0, toMs: now, current: nil, now: now) { self.nextID() }, LT.Queue())
    }

    // MARK: - Ответ сервера

    func testServerResponseAcknowledgement() {
        let batch = [event(id: 1, observation: 1), event(id: 2, observation: 2)]
        let all: Set<String> = [uid(1), uid(2)]
        // 200 с rejected снимает пачку целиком
        XCTAssertEqual(LT.acknowledgedIDs(batch: batch, status: 200), all)
        XCTAssertEqual(LT.acknowledgedIDs(batch: batch, status: 204), all)
        for status in [400, 413, 422] { XCTAssertEqual(LT.acknowledgedIDs(batch: batch, status: status), all, "\(status)") }
        for status in [0, 401, 403, 404, 429, 500, 502, 503] {
            XCTAssertTrue(LT.acknowledgedIDs(batch: batch, status: status).isEmpty, "\(status)")
        }
        let response = LT.parseResponse(Data(#"{"accepted":1,"rejected":["\#(uid(2))","n0"]}"#.utf8))
        XCTAssertEqual(response, LT.Response(accepted: 1, rejected: [uid(2), "n0"]))
        XCTAssertNil(LT.parseResponse(Data("ok".utf8)))
    }
}
