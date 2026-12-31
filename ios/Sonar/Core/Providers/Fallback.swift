import Foundation

// Резервный сервис (docs/NEXT_PROMPT.md, этап 4; Windows — `services/fallback.rs`, `lib/fallback.ts`):
// свой поток трека не играет — тот же трек ищется в других сервисах по порядку `audio.fallback_order`
// и играет оттуда. Сверка строгая (`TrackMatch`): не нашлось точно того же — лучше не играть ничего,
// чем чужой ремикс. «SoundCloud через Яндекс» (`audio.sc_via_yandex`) — тот же механизм, Яндекс первым.
// **Правила менять во всех местах: iOS, Windows, Android** (`android/.../core/providers/Fallback.kt`).

/// Почему трек играет не со своего сервиса (`Reason` в `providers/unplayable.rs`).
enum FallbackReason: String, Sendable, Codable {
    /// Трека на сервисе нет (`available: false`, нет потока, сервис не подключён).
    case unavailable
    /// Только отрывок: превью / `policy: SNIP` SoundCloud, превью вместо полного трека Яндекса.
    case preview
    /// Сервис играет только с подпиской (Spotify без Premium — на iPhone всегда).
    case premium
    /// Поток не открылся и после повтора.
    case failed
    /// Не беда, а настройка: «SoundCloud через Яндекс».
    case preferred
    /// Выбор пользователя: «Играть из» у этого трека (`TrackSourcePlan`).
    case pinned
}

/// Можно ли уходить в резерв (FIXES Э5в §3, правила — как `may_fall_back` в `providers/unplayable.rs` на ПК):
/// недоступность, отрывок, подписка — сразу; сбой потока — только со второй неудачной попытки и не из-за сети.
enum FallbackGate {
    static func allows(_ reason: FallbackReason, attempts: Int, network: Bool) -> Bool {
        reason == .failed ? attempts >= 2 && !network : true
    }

    /// Прежняя замена ещё играет при новом запросе потока: после сбоя — только внутри того же запуска (`broken` /
    /// `fresh` — повторы плеера), новый запуск сначала пробует свой поток. Как `keeps_route` на ПК.
    static func keepsRoute(_ reason: FallbackReason, retry: Bool) -> Bool {
        retry || reason != .failed
    }

    /// Не подменять отсутствие доказательств отказом конкретного трека/сервиса.
    static func keepsCurrent(_ error: Error) -> Bool {
        isNetwork(error) || error is SoundCloudRepair.VerificationPending || ServiceErrorText.isCancellation(error)
    }

    /// ResourceDenied already includes the original request and a fresh replay. It may fall back
    /// to another service, but neither a stale-metadata retry nor ownStream should replay it again.
    static func mayRetryOwn(_ error: Error) -> Bool {
        !keepsCurrent(error) && !(error is SoundCloudRepair.ResourceDenied) && !(error is SoundCloudRepair.PublicAdmissionDenied)
    }

    /// Таймаут или нет связи — это «повторить», а не другой сервис.
    static func isNetwork(_ error: Error) -> Bool {
        ServiceErrorText.networkLine(error) != nil
    }
}

/// «Свой поток не играет» с причиной. Текст — прежний: его видят журнал и тост. `preview` — отрывок,
/// который можно сыграть, если замены нет.
struct Unplayable: LocalizedError, Sendable {
    let reason: FallbackReason
    let message: String
    var preview: StreamSource?

    var errorDescription: String? { message }

    /// Причина ошибки потока: своя у `Unplayable`, остальное — «не открылся».
    static func reason(of error: Error) -> FallbackReason {
        (error as? Unplayable)?.reason ?? .failed
    }

    /// Отрывок из ошибки, если он есть.
    static func preview(of error: Error) -> StreamSource? {
        (error as? Unplayable)?.preview
    }
}

/// Трек играет не со своего сервиса: что играет (`ref`), откуда, вместо какого сервиса и почему.
struct FallbackVia: Equatable, Sendable {
    let ref: String
    let service: ServiceID
    let from: ServiceID
    let reason: FallbackReason
    /// Ссылка карточки замены из поиска; может быть nil. Из id адрес не строим.
    var url: String? = nil

    /// Другая редакция на том же сервисе («Цензурить треки»). Загрузка по исходному ref принесёт не её, а оригинал.
    var isEdition: Bool { service == from }
}

/// Настройки резерва для ядра: включено ли и порядок сервисов.
struct FallbackSettings: Equatable, Sendable {
    var enabled = true
    var order = FallbackPlan.defaultOrder
}

extension FallbackSettings {
    /// Из значений настроек `audio.fallback` и `audio.fallback_order`.
    init(enabled: Bool, saved: String?) {
        self.init(enabled: enabled, order: FallbackPlan.order(saved))
    }
}

/// Чистая логика резерва: порядок по реестру, кандидаты, текст тоста. Без сети — под XCTest.
enum FallbackPlan {
    static let enabledKey = "audio.fallback"
    /// Порядок — id через запятую (`yt,ym,sc`): `SettingValue` без массивов; на ПК — массив JSON, переводит
    /// `SettingsSyncAdapter` (`json`, `parse`).
    static let orderKey = "audio.fallback_order"

    /// Может быть резервом: работает в Sonar, ищет и отдаёт поток (Spotify без потока и локальные файлы — нет).
    static func canBackUp(_ info: ServiceInfo) -> Bool {
        info.implemented && info.caps.search && info.caps.stream
    }

    /// Порядок по умолчанию — порядок реестра.
    static var defaultOrder: [ServiceID] {
        ServiceRegistry.all.filter(canBackUp).map(\.id)
    }

    /// Сохранённый порядок (id или ключи через запятую) → список: неизвестные и повторы — прочь, забытые
    /// сервисы — в конец в порядке реестра (новый сервис сам встаёт в очередь). Как `parse_order` в Rust.
    static func order(_ saved: String?) -> [ServiceID] {
        var out: [ServiceID] = []
        for key in ids(saved ?? "") {
            if let info = ServiceRegistry.byKey(key), canBackUp(info), !out.contains(info.id) { out.append(info.id) }
        }
        return out + defaultOrder.filter { !out.contains($0) }
    }

    /// Список → строка настройки.
    static func encode(_ order: [ServiceID]) -> String {
        order.map(\.rawValue).joined(separator: ",")
    }

    /// Строка настройки → массив, как пишет ПК. Незнакомые id остаются: у другого устройства сервисов может быть больше.
    static func json(_ saved: String) -> JSONValue {
        .array(ids(saved).map(JSONValue.string))
    }

    /// Пришедший порядок → строка настройки: массив (ПК) или строка (телефон прежней версии); остальное — nil.
    static func parse(_ value: JSONValue) -> String? {
        switch value {
        case let .array(items):
            return items.compactMap { if case let .string(id) = $0 { id } else { nil } }.joined(separator: ",")
        case let .string(saved): return saved
        default: return nil
        }
    }

    private static func ids(_ saved: String) -> [String] {
        saved.split(separator: ",").map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
    }

    /// Где искать замену: по порядку, без исходного сервиса и уже не сработавших.
    static func candidates(order: [ServiceID], from: ServiceID, skip: [ServiceID]) -> [ServiceID] {
        order.filter { $0 != from && !skip.contains($0) }
    }

    /// Новый список, где элемент `from` сдвинут на `offset` (кнопки ↑ ↓ в настройках).
    static func moved<T>(_ list: [T], from: Int, by offset: Int) -> [T] {
        let to = from + offset
        guard list.indices.contains(from), list.indices.contains(to), from != to else { return list }
        var next = list
        next.insert(next.remove(at: from), at: to)
        return next
    }

    /// Плашка качества: «MP3 320 · Яндекс Музыка».
    static func labeled(_ source: StreamSource, _ service: ServiceID) -> StreamSource {
        let name = ServiceRegistry.info(service).name
        switch source {
        case let .file(url, quality): return .file(url: url, quality: "\(quality) · \(name)")
        case let .hls(url, quality): return .hls(url: url, quality: "\(quality) · \(name)")
        }
    }

    /// Тост «Играет из YouTube Music — в SoundCloud недоступен». «SoundCloud через Яндекс» — настройка,
    /// а не беда: без тоста (nil). Ключи — те же русские строки, что на ПК (`lib/fallback.ts`).
    static func toast(_ via: FallbackVia?, lang: Lang) -> String? {
        guard let via, via.reason != .preferred, via.reason != .pinned else { return nil }
        let params = [
            "to": I18n.translate(ServiceRegistry.info(via.service).name, lang: lang),
            "from": I18n.translate(ServiceRegistry.info(via.from).nameIn, lang: lang),
        ]
        if via.reason == .failed {
            // сервис живой, просто не отдал звук — не «недоступен»
            let named = ["to": params["to"] ?? "", "from": I18n.translate(ServiceRegistry.info(via.from).name, lang: lang)]
            return I18n.translate("Играет из {to}: {from} не отдал поток", lang: lang, params: named)
        }
        let key = switch via.reason {
        case .preview: "Играет из {to} — в {from} только отрывок"
        case .premium: "Играет из {to} — в {from} нужна подписка"
        default: "Играет из {to} — в {from} недоступен"
        }
        return I18n.translate(key, lang: lang, params: params)
    }

    @MainActor
    static func toast(_ via: FallbackVia?) -> String? {
        toast(via, lang: currentLang())
    }
}

/// Подпись «играет с SoundCloud» у трека, чей звук взят у двойника в другом сервисе (`served` — `FallbackVia.service`
/// текущего потока): Spotify всегда, остальные — когда свой сервис не отдал трек. Источник ещё не найден или играет свой
/// сервис — nil: подпись не нужна. Зеркало `playsFromService` / `playsFromLabel` в `lib/fallback.ts`.
enum PlaysFrom {
    static func service(ref: String, served: ServiceID?) -> ServiceID? {
        // любой трек из резерва, не только Spotify (владелец 2026-12-07); зеркало `playsFromService` в lib/fallback.ts
        guard let own = ServiceRegistry.service(of: ref), let served, served != own else { return nil }
        return served
    }

    static func label(ref: String, served: ServiceID?, lang: Lang) -> String? {
        guard let id = service(ref: ref, served: served) else { return nil }
        return I18n.translate("играет с {service}", lang: lang, params: ["service": I18n.translate(ServiceRegistry.info(id).name, lang: lang)])
    }
}

/// Всплывашка резерва — разовое уведомление, а не постоянная деталь (TASTE_ROOMS_PROMPT §5): одна на трек,
/// держится 4 с. Повторная загрузка того же трека (свежая ссылка, попытка попроще) молчит; трек без резерва
/// сбрасывает память — вернулись к треку с резервом, скажем снова. Зеркало `fallbackNotice` в `lib/fallback.ts`.
enum FallbackNotice {
    /// Сколько держится всплывашка резерва.
    static let seconds: Double = 4
    /// Остальные сообщения плеера — как обычный тост (`Router.say`).
    static let otherSeconds: Double = 2.6

    /// Что сказать на поток трека `ref`: текст (nil — молчать) и новая память `shown` — трек, для которого уже сказали.
    static func next(_ via: FallbackVia?, ref: String, shown: String?, lang: Lang) -> (text: String?, shown: String?) {
        if ref == shown { return (nil, shown) }
        let text = FallbackPlan.toast(via, lang: lang)
        return (text, text == nil ? nil : ref)
    }

    /// У тоста резерва есть «Вернуть» — только после сбоя своего потока: сервис живой, можно попробовать ещё раз
    /// (FIXES Э5в §3). Зеркало `canReturn` в `lib/fallback.ts`.
    static func canReturn(_ via: FallbackVia?) -> Bool {
        via?.reason == .failed
    }

    /// Сколько держать сообщение плеера: всплывашка резерва (`note` — её последний текст) — 4 с, остальное — 2.6 с.
    static func seconds(for message: String, note: String?) -> Double {
        message == note ? seconds : otherSeconds
    }
}

extension ServiceInfo {
    /// Название после «в»: «в Яндекс Музыке», «в SoundCloud» (как `nameIn` в `lib/services.ts`).
    var nameIn: String {
        switch id {
        case .ym: "Яндекс Музыке"
        case .vk: "VK Музыке"
        case .local: "локальных файлах"
        case .sc, .yt, .sp: name
        }
    }
}
