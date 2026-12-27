import Foundation
import Observation

/// «Сейчас играет» на сервере (SERVER_PROMPT этап 5, API.md §5 и §7) — порт `now_push.rs` ПК: снимок плеера уходит
/// `PUT /player/state` (legacy) или `/player/stream/state` вместе с названием трека, из этого сервер собирает `GET /oauth/now`.
/// **Тело и повторы менять во всех местах: Windows, iOS, Android** (`android/.../core/account/NowPush.kt`).
enum NowPush {
    /// Очередь серверу — окном вокруг текущего трека: длинная волна иначе не влезет в 64 КБ `PlayerState`.
    static let queueBefore = 50
    static let queueMax = 200

    /// Что показать в `/oauth/now`: таблицу `tracks` на сервере наполняют только серверные записи и синк.
    /// Неизвестные обложка и длина не уходят вовсе (nil), а не пустой строкой и нулём — бот покажет «не знаю», а не «0:00».
    struct Meta: Encodable, Equatable, Sendable {
        var title: String
        var artist: String
        var coverURL: String?
        var durationMs: Int?
        /// Альбом — для чарта альбомов на сервере (charts.py); пустой не шлём.
        var album: AlbumRef? = nil
        /// Каноническая ссылка выбранного трека на его сервисе — только `https://` и только та, что дал сервис
        /// (`Track.url`); из id адрес не собираем. Как `https_url` в `now_push.rs`.
        var url: String? = nil

        enum CodingKeys: String, CodingKey {
            case title, artist, album, url
            case coverURL = "cover_url"
            case durationMs = "duration_ms"
        }
    }

    /// Звук идёт с другого сервиса (резерв): `source` — префикс ref замены (`sc|ym|yt|sp|vk`), `url` — https-ссылка
    /// трека-замены, если известна. Как `played` в `now_push.rs`; без резерва в теле нет вовсе.
    struct Played: Encodable, Equatable, Sendable {
        var source: String
        var url: String? = nil
    }

    /// `PlayerState` из API.md §5 (+ необязательные `track` и `played`).
    struct State: Encodable, Equatable, Sendable {
        var deviceId: String
        var ref: String?
        var context: String?
        var isPlaying: Bool
        var positionMs: Int
        var queue: [String]
        var queueIndex: Int?
        /// Вся длина очереди — другое устройство напишет «и ещё N треков» про то, что в окно не влезло.
        var queueTotal: Int = 0
        var shuffle: Bool
        var repeatMode: String
        var clientTs: Int
        var track: Meta?
        var played: Played? = nil

        enum CodingKeys: String, CodingKey {
            case ref, context, queue, shuffle, track, played
            case deviceId = "device_id"
            case isPlaying = "is_playing"
            case positionMs = "position_ms"
            case queueIndex = "queue_index"
            case queueTotal = "queue_total"
            case repeatMode = "repeat"
            case clientTs = "client_ts"
        }
    }

    /// Снимок плеера → тело. Ничего не играет (`nil` или битый снимок) — `ref` пустой, сервер покажет «остановлено».
    /// `playerDurationMs` — длина, которую узнал сам плеер: у перенесённого трека в карточке её может не быть.
    /// `playedAlias` — ref трека-замены, если звук идёт с другого сервиса (плеер знает это из `FallbackVia`), и её
    /// ссылка, если известна; без замены `played` в теле нет.
    static func state(_ snap: PlaybackSnapshot?, isPlaying: Bool, deviceId: String, now: Date,
                      playerDurationMs: Int = 0, playedAlias: (ref: String, url: String?)? = nil) -> State {
        let ts = Int(now.timeIntervalSince1970 * 1000)
        guard let snap, let current = snap.current else {
            return State(deviceId: deviceId, ref: nil, context: nil, isPlaying: false, positionMs: 0, queue: [],
                         queueIndex: nil, shuffle: false, repeatMode: RepeatMode.off.rawValue, clientTs: ts, track: nil)
        }
        let refs = snap.order.compactMap { snap.tracks.indices.contains($0) ? snap.tracks[$0].ref : nil }
        let start = max(0, snap.pos - queueBefore)
        let window = Array(refs[start ..< min(refs.count, start + queueMax)])
        return State(deviceId: deviceId, ref: current.ref, context: snap.context.isEmpty ? nil : snap.context,
                     isPlaying: isPlaying, positionMs: max(0, Int(snap.position * 1000)), queue: window,
                     queueIndex: snap.pos - start, queueTotal: refs.count, shuffle: snap.shuffle, repeatMode: snap.repeatMode.rawValue,
                     clientTs: ts,
                     track: meta(current, playerDurationMs: playerDurationMs),
                     played: playedAlias.flatMap { played(aliasRef: $0.ref, url: $0.url) })
    }

    /// `https://`-ссылка или nil: сервер всё равно отбросит остальное, а клиентский мусор — лишние байты.
    static func httpsURL(_ url: String?) -> String? {
        url.flatMap { $0.hasPrefix("https://") ? $0 : nil }
    }

    /// `played` для замены: сервис — префикс ref (тот же ключ, что у сервисов); не трек сервиса — nil.
    static func played(aliasRef: String, url: String?) -> Played? {
        guard let parsed = ServiceRegistry.parse(ref: aliasRef), parsed.kind == .track else { return nil }
        return Played(source: parsed.info.id.rawValue, url: httpsURL(url))
    }

    /// Карточка трека для сервера: длина — из трека, иначе из плеера, иначе не шлём; пустая обложка — не шлём.
    static func meta(_ track: Track, playerDurationMs: Int) -> Meta {
        let duration = track.durationMs > 0 ? track.durationMs : playerDurationMs
        let cover = track.coverURL.flatMap { $0.isEmpty ? nil : $0 }
        let album = track.album.flatMap { a in
            a.ref.isEmpty || a.title.trimmingCharacters(in: .whitespaces).isEmpty ? nil : a
        }
        return Meta(title: track.title, artist: track.artist, coverURL: cover, durationMs: duration > 0 ? duration : nil,
                    album: album, url: httpsURL(track.url))
    }
}

/// Как уходит «сейчас играет» — для «Системы» и журнала (IOS_COMPACT Б2): когда ушло в последний раз и что мешает.
/// Ни токена, ни тела здесь нет.
struct NowPushStatus: Equatable, Sendable {
    var lastOK: Date?
    var lastError: String?
    var lastErrorAt: Date?
    /// Сколько попыток подряд не ушло (0 — всё ушло).
    var failures = 0

    /// Подпись для «Общее → Синхронизация»; ничего не отправляли — nil (строки нет).
    @MainActor
    func line(time: (Date) -> String) -> String? {
        if failures > 0, let reason = lastError {
            guard let ok = lastOK else { return t("Не уходит: {reason}", ["reason": t(reason)]) }
            return t("Не уходит: {reason} · последний раз в {time}", ["reason": t(reason), "time": time(ok)])
        }
        return lastOK.map { t("Отправлено в {time}", ["time": time($0)]) }
    }
}

/// Состояние отправки на главном акторе — его показывает «Общее → Синхронизация».
@MainActor
@Observable
final class NowPushMonitor {
    static let shared = NowPushMonitor()
    var status = NowPushStatus()
}

/// Отправка по одной: пока идёт запрос, новые состояния копятся, и уходит только последнее — старое не перетрёт новое.
/// Не ушло (нет сети, 429, 5xx) — повтор того же, самого свежего состояния через 5 / 15 / 30 / 60 с, пока не уйдёт
/// или не придёт новое: на паузе снимков нет, и без повтора сервер держал бы прошлое состояние часами (Б2). Ожидание
/// повтора — под фоновой задачей (в фоне iOS даёт ~30 с, дальше задача закрывается сама). Новое состояние уходит сразу,
/// не дожидаясь повтора. Офлайн-режим и состояние старше `staleMs` не повторяются: старое перетёрло бы живое состояние
/// с другого устройства.
actor NowPusher {
    static let shared = NowPusher()
    static let retryDelays: [Double] = [5, 15, 30, 60]
    /// Состояние старше этого не повторяем (мс).
    static let staleMs = 5 * 60 * 1000

    typealias Send = @Sendable (NowPush.State) async throws -> Void
    /// Ждать секунды; отменили — бросить.
    typealias Sleep = @Sendable (Double) async throws -> Void
    /// Открыть фоновую задачу, вернуть «закрыть».
    typealias Hold = @Sendable () async -> @Sendable () async -> Void

    private let sleep: Sleep
    private let hold: Hold
    private let clock: @Sendable () -> Date
    private let publish: @Sendable (NowPushStatus) -> Void
    private let offline: @Sendable () -> Bool

    private var pending: (NowPush.State, Send)?
    private var sending = false
    private var attempt = 0
    private var retry: Task<Void, Never>?
    /// Номер ждущего повтора: проснулся не тот (его уже сменили) — молчит.
    private var retryId = 0
    private(set) var status = NowPushStatus()

    private struct Scope: Equatable {
        let base: URL
        let token: String? // Только сравнение текущей сессии в памяти, не выводим и не сохраняем.
    }

    private struct StreamGeneration: Decodable, Sendable { let generation: Int64 }

    private struct OpenStream: Encodable, Sendable {
        let expectedGeneration: Int64
        let nonce: String
        enum CodingKeys: String, CodingKey {
            case expectedGeneration = "expected_generation", nonce
        }
    }

    private enum StreamStage {
        case probe, opening(OpenStream), active(Int64), legacy, replaced
    }

    private var scope: Scope?
    private var streamStage: StreamStage = .probe
    private var latestCaptureSequence: Int64 = 0

    init(sleep: @escaping Sleep = { try await Task.sleep(nanoseconds: UInt64($0 * 1_000_000_000)) },
         hold: @escaping Hold = NowPusher.backgroundHold,
         clock: @escaping @Sendable () -> Date = { Date() },
         publish: @escaping @Sendable (NowPushStatus) -> Void = { status in
             Task { @MainActor in NowPushMonitor.shared.status = status }
         },
         offline: @escaping @Sendable () -> Bool = { OfflineFlag.isOn }) {
        self.sleep = sleep
        self.hold = hold
        self.clock = clock
        self.publish = publish
        self.offline = offline
    }

    static let backgroundHold: Hold = {
        let token = await MainActor.run { BackgroundHold.shared.begin("now push") }
        return { await MainActor.run { BackgroundHold.shared.end(token) } }
    }

    /// Погасить отложенные отправки прошлого сеанса. Более новый кадр,
    /// уже принятый актором, всегда принадлежит последующему прослушиванию.
    func cancelPending(through sequence: Int64) {
        guard latestCaptureSequence < sequence else { return }
        latestCaptureSequence = sequence
        retryId += 1
        retry?.cancel()
        retry = nil
        pending = nil
        attempt = 0
    }

    func submit(_ state: NowPush.State, client: APIClient, captureSequence: Int64? = nil) async {
        guard let sequence = captureSequence else {
            await submit(state) { try await client.call("PUT", "player/state", body: $0) }
            return
        }
        // Задачи в очереди акторов не гарантируют порядок запуска. Не даём старому захвату вытеснить новый.
        guard sequence > latestCaptureSequence else { return }
        latestCaptureSequence = sequence
        await submit(state) { next in try await self.sendOrdered(next, sequence: sequence, client: client) }
    }

    private func sendOrdered(_ state: NowPush.State, sequence: Int64, client: APIClient) async throws {
        let currentScope = Scope(base: client.base, token: client.token)
        if scope != currentScope {
            scope = currentScope
            streamStage = .probe
        }
        if case .probe = streamStage {
            do {
                let info: StreamGeneration = try await client.send("GET", "player/stream")
                let nonce = UUID().uuidString.lowercased().replacingOccurrences(of: "-", with: "")
                streamStage = .opening(OpenStream(expectedGeneration: info.generation, nonce: nonce))
            } catch let error as APIError where error.status == 404 {
                streamStage = .legacy  // только явное отсутствие протокола при первом GET
            }
        }
        guard sequence == latestCaptureSequence else { return }  // пока шёл запрос, сняли более новый кадр
        do {
            if case let .opening(open) = streamStage {
                let info: StreamGeneration = try await client.send("POST", "player/stream", body: open)
                streamStage = .active(info.generation)
            }
            guard sequence == latestCaptureSequence else { return }
            switch streamStage {
            case let .active(generation):
                _ = try await client.data("PUT", "player/stream/state", headers: [
                    ("X-Sonar-Player-Generation", String(generation)), ("X-Sonar-Player-Seq", String(sequence)),
                ], body: state)
            case .legacy:
                try await client.call("PUT", "player/state", body: state)
            case .replaced:
                throw APIError(status: 409, code: "player_stream_conflict", message: "Поток плеера уже сменился")
            case .probe, .opening:
                throw APIError(status: 200, code: "bad_response", message: "Сервер не открыл поток плеера")
            }
        } catch let error as APIError where error.code == "player_stream_conflict" {
            streamStage = .replaced  // старый отправитель не может перехватить поколение обратно
            throw error
        }
    }

    func submit(_ state: NowPush.State, send: @escaping Send) async {
        pending = (state, send)
        // новое состояние — сразу, ждущий повтор больше не нужен
        retry?.cancel()
        retry = nil
        await drain()
    }

    /// Ждёт ли повтор — для тестов.
    var isRetrying: Bool { retry != nil }

    private func drain() async {
        guard !sending else { return }
        sending = true
        defer { sending = false }
        while let (next, send) = pending {
            pending = nil
            let capture = latestCaptureSequence
            do {
                try await send(next)
                succeeded()
            } catch {
                guard capture == latestCaptureSequence else { continue }
                failed(error)
                guard Self.retryable(error) else { continue }
                // пока шёл запрос, пришло новое — уйдёт следующим шагом цикла; нет — повтор этого же
                guard pending == nil else { continue }
                // офлайн или состояние уже старое — не повторяем: новое придёт само со следующим снимком
                guard !offline(), !isStale(next) else { continue }
                pending = (next, send)
                scheduleRetry()
                return
            }
        }
    }

    private func scheduleRetry() {
        let delay = Self.retryDelays[min(attempt, Self.retryDelays.count - 1)]
        attempt += 1
        retryId += 1
        let id = retryId
        retry = Task { [sleep, hold] in
            let release = await hold()
            do {
                try await sleep(delay)
            } catch {
                await release()
                return
            }
            await self.retryNow(id)
            await release()
        }
    }

    private func retryNow(_ id: Int) async {
        // отменённый или сменённый другим повтор не шлёт: его состояние уже ушло или ушло новое
        guard id == retryId, retry?.isCancelled == false else { return }
        retry = nil
        if offline() || pending.map({ isStale($0.0) }) == true {
            pending = nil
            return
        }
        await drain()
    }

    private func isStale(_ state: NowPush.State) -> Bool {
        Int(clock().timeIntervalSince1970 * 1000) - state.clientTs > Self.staleMs
    }

    private func succeeded() {
        if status.failures > 0 {
            CrashLog.note("«сейчас играет» ушло после \(status.failures + 1) попыток")
        }
        attempt = 0
        status.lastOK = clock()
        status.failures = 0
        publish(status)
    }

    private func failed(_ error: Error) {
        let reason = Self.describe(error)
        // первая неудача подряд и смена причины — в журнал; каждую попытку не пишем
        if status.failures == 0 || status.lastError != reason {
            let next = Self.retryable(error) ? Self.retryDelays[min(attempt, Self.retryDelays.count - 1)] : nil
            CrashLog.warn("«сейчас играет» не ушло: \(reason)" + (next.map { ", повтор через \(Int($0)) с" } ?? ""))
        }
        status.failures += 1
        status.lastError = reason
        status.lastErrorAt = clock()
        publish(status)
    }

    /// Повторять ли: нет сети, лимит, сервер лёг. 401 и прочие отказы — нет (выход из аккаунта ловит синк).
    static func retryable(_ error: Error) -> Bool {
        guard let api = error as? APIError else { return true }
        return api.code == "network" || api.status == 429 || api.status >= 500
    }

    /// Причина коротко: «таймаут, -1001», «HTTP 429» — без адреса, токена и тела.
    static func describe(_ error: Error) -> String {
        guard let api = error as? APIError else { return String(describing: type(of: error)) }
        if api.code == "network" { return api.detail ?? "нет связи" }
        return "HTTP \(api.status)"
    }
}
