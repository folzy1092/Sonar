import Foundation

// «Проверка сервисов» (как Windows `Core::check_services`, `services.rs`): у каждого подключённого сервиса —
// обычный поиск одной строки (ключ, сеть и сам сервис разом), потом свежая ссылка на поток первого найденного трека
// (шаг «поток», FIXES Э5в §3 п. 4: API может быть жив, а поток нет), все параллельно, не дольше 15 с на сервис.
// Не подключённые не трогаем. Чистая логика: поиск приходит снаружи — в приложении `MusicCore` / `SpotifyCore`,
// в тестах — заглушка.

/// Итог проверки одного сервиса.
struct ServiceCheck: Sendable, Equatable, Identifiable {
    let service: ServiceID
    let ok: Bool
    /// Сколько шёл ответ (или до тайм-аута), мс.
    let ms: Int
    /// Текст ошибки сервиса; у тайм-аута — nil, его показывает `timedOut`.
    let error: String?
    var timedOut = false
    /// Шаг «поток»: nil — не проверяли (поиск упал, пусто, сервис сам не играет); false — поиск жив, а поток нет,
    /// текст — в `error`.
    var stream: Bool? = nil

    var id: ServiceID { service }
}

enum ServiceChecker {
    /// Строка, которую ищет каждый сервис (та же, что на ПК).
    static let query = "music"
    static let timeout: Duration = .seconds(15)
    /// Сколько треков поиска пробует шаг «поток» (как `CHECK_STREAM_TRIES` на ПК).
    static let streamTries = 3

    /// Сервис не ответил вовремя.
    struct Timeout: Error {}

    /// Итог по двум шагам: ошибка поиска, иначе ошибка потока (`stream` — шаг потока, nil — его не было).
    /// Правила — как `check_verdict` на ПК (`services.rs`).
    static func verdict(search: String?, stream: (ok: Bool, error: String?)?) -> (ok: Bool, error: String?, stream: Bool?) {
        if let search { return (false, search, nil) }
        guard let stream else { return (true, nil, nil) }
        return stream.ok ? (true, nil, true) : (false, stream.error, false)
    }

    /// Проверить подключённые: порядок — как в реестре (`ServiceRegistry`), не как пришли ответы.
    /// `search` — поиск, отдаёт ref треков для шага «поток» (пусто — поток не проверяем); `stream` — ссылка на поток.
    static func run(
        connected: Set<ServiceID>,
        timeout: Duration = timeout,
        search: @escaping @Sendable (ServiceID) async throws -> [String],
        stream: @escaping @Sendable (String) async throws -> Void = { _ in }
    ) async -> [ServiceCheck] {
        let order = ServiceRegistry.implemented.map(\.id).filter(connected.contains)
        return await withTaskGroup(of: (Int, ServiceCheck).self) { group in
            for (i, id) in order.enumerated() {
                group.addTask { (i, await check(id, timeout: timeout, search: search, stream: stream)) }
            }
            var out = [ServiceCheck?](repeating: nil, count: order.count)
            for await (i, result) in group { out[i] = result }
            return out.compactMap { $0 }
        }
    }

    /// Один сервис: поиск и поток наперегонки с таймером, время — с начала поиска.
    static func check(
        _ id: ServiceID,
        timeout: Duration,
        search: @escaping @Sendable (ServiceID) async throws -> [String],
        stream: @escaping @Sendable (String) async throws -> Void = { _ in }
    ) async -> ServiceCheck {
        let clock = ContinuousClock()
        let started = clock.now
        let elapsed = { Int((clock.now - started) / .milliseconds(1)) }
        do {
            // шаг потока: nil — не проверяли; ошибка потока не роняет проверку, а идёт в итог
            let step: StreamStep? = try await withThrowingTaskGroup(of: StreamStep?.self) { group in
                group.addTask {
                    // сбой — только когда сервис не отдал звук (`.failed`); отрывок, трек без прав или без подписки —
                    // свойство трека, берём следующий; все такие — шага нет (как ПК)
                    for ref in try await search(id) {
                        do {
                            try await stream(ref)
                            return StreamStep(ok: true, error: nil)
                        } catch let error where Unplayable.reason(of: error) == .failed {
                            return StreamStep(ok: false, error: error.localizedDescription)
                        } catch {
                            continue
                        }
                    }
                    return nil
                }
                group.addTask {
                    try await Task.sleep(for: timeout)
                    throw Timeout()
                }
                // первый закончивший решает; второго отменяем (URLSession и sleep отмену слышат)
                defer { group.cancelAll() }
                return try await group.next() ?? nil
            }
            let v = verdict(search: nil, stream: step.map { ($0.ok, $0.error) })
            return ServiceCheck(service: id, ok: v.ok, ms: elapsed(), error: v.error, stream: v.stream)
        } catch is Timeout {
            return ServiceCheck(service: id, ok: false, ms: elapsed(), error: nil, timedOut: true)
        } catch {
            return ServiceCheck(service: id, ok: false, ms: elapsed(), error: error.localizedDescription)
        }
    }

    private struct StreamStep: Sendable {
        let ok: Bool
        let error: String?
    }

    /// «0.4» — секунды с одной цифрой после точки, как на ПК.
    static func seconds(_ ms: Int) -> String {
        String(format: "%.1f", Double(ms) / 1000)
    }
}
