import Foundation

// Коррекция наушников AutoEq (docs/PACK_2.md §2) — зеркало `windows/src/player/headphones.ts`: проверка ответа сервера,
// подпись, отклик для графика; правила менять в обоих местах, общий пример — `windows/src/player/headphones.fixture.json`.
// Звучит в `AudioTap` отдельной ступенью ДО своего эквалайзера: предусиление → полосы (`Biquad` — те же формулы RBJ, что у
// Web Audio; полки — с наклоном S = 1, Q не задаётся). В `AVAudioUnitEQ` не уходит: звук плеера идёт через свой обработчик
// (MTAudioProcessingTap), как эквалайзер, тон и реверб. На HLS-потоках обработчик не стоит — коррекции там не слышно.

struct HeadphoneFilter: Codable, Hashable, Sendable {
    enum Kind: String, Codable, Sendable {
        case pk = "PK", lsc = "LSC", hsc = "HSC"
    }

    let type: Kind
    let fc: Double
    let q: Double
    let gainDb: Double

    enum CodingKeys: String, CodingKey {
        case type, fc, q
        case gainDb = "gain_db"
    }
}

/// Настройка `audio.headphones` (только этот телефон): модель и её коррекция.
struct HeadphoneProfile: Codable, Hashable, Sendable {
    let id: String
    let name: String
    /// Кто мерил: oratory1990, crinacle, Rtings…
    let source: String
    let form: String?
    let preampDb: Double
    let filters: [HeadphoneFilter]

    enum CodingKeys: String, CodingKey {
        case id, name, source, form, filters
        case preampDb = "preamp_db"
    }
}

/// Строка поиска `GET /api/eq/headphones?q=`.
struct HeadphoneHit: Codable, Hashable, Sendable, Identifiable {
    let id: String
    let name: String
    let source: String
    let form: String
}

enum HeadphoneEQ {
    static let key = "audio.headphones"
    static let onKey = "audio.headphones_on"
    static let maxFilters = 20
    static let caption = "Коррекция AutoEq · измерения {source}"

    /// Ответ сервера или сохранённая строка → профиль; что-то не так (числа вне разумного, нет фильтров) — nil.
    static func parse(_ data: Data) -> HeadphoneProfile? {
        guard let json = try? JSONValue(data: data) else { return nil }
        return parse(json)
    }

    static func parse(_ json: JSONValue) -> HeadphoneProfile? {
        func num(_ v: JSONValue, _ range: ClosedRange<Double>) -> Double? {
            guard let x = v.number, x.isFinite, range.contains(x) else { return nil }
            return x
        }
        guard let id = json["id"].string, let name = json["name"].string, let source = json["source"].string,
              let preamp = num(json["preamp_db"], -30 ... 10), let list = json["filters"].array else { return nil }
        var filters: [HeadphoneFilter] = []
        for f in list.prefix(maxFilters) {
            guard let type = f["type"].string.flatMap(HeadphoneFilter.Kind.init(rawValue:)),
                  let fc = num(f["fc"], 10 ... 24000), let q = num(f["q"], 0.05 ... 20),
                  let gain = num(f["gain_db"], -30 ... 30) else { return nil }
            filters.append(HeadphoneFilter(type: type, fc: fc, q: q, gainDb: gain))
        }
        guard !filters.isEmpty else { return nil }
        return HeadphoneProfile(id: id, name: name, source: source, form: json["form"].string, preampDb: preamp, filters: filters)
    }

    /// Из настройки (строка JSON, как `ArtistPrefs`); пусто или битое — nil.
    static func stored(_ raw: String) -> HeadphoneProfile? {
        guard !raw.isEmpty, let data = raw.data(using: .utf8) else { return nil }
        return parse(data)
    }

    static func encode(_ profile: HeadphoneProfile?) -> String {
        guard let profile, let data = try? JSONEncoder().encode(profile) else { return "" }
        return String(decoding: data, as: UTF8.self)
    }

    /// Полосы для обработчика; выше 98 % половины частоты дискретизации — без фильтра (как у эквалайзера).
    static func biquads(_ profile: HeadphoneProfile, sampleRate: Double) -> [Biquad] {
        profile.filters.map { biquad($0, sampleRate: sampleRate, guardNyquist: true) }
    }

    private static func biquad(_ f: HeadphoneFilter, sampleRate: Double, guardNyquist: Bool) -> Biquad {
        if guardNyquist, f.fc >= sampleRate * 0.5 * 0.98 { return .identity }
        switch f.type {
        case .pk: return .peaking(frequency: f.fc, gainDb: f.gainDb, q: f.q, sampleRate: sampleRate)
        case .lsc: return .lowShelf(frequency: f.fc, gainDb: f.gainDb, sampleRate: sampleRate)
        case .hsc: return .highShelf(frequency: f.fc, gainDb: f.gainDb, sampleRate: sampleRate)
        }
    }

    /// Множитель предусиления.
    static func preampGain(_ profile: HeadphoneProfile) -> Double {
        pow(10, profile.preampDb / 20)
    }

    /// Отклик всей коррекции (предусиление + фильтры), дБ, на частотах `freqs` — график и тест с ПК.
    static func responseDb(_ profile: HeadphoneProfile, freqs: [Double], sampleRate: Double = 48000) -> [Double] {
        let filters = profile.filters.map { biquad($0, sampleRate: sampleRate, guardNyquist: false) }
        return freqs.map { f in profile.preampDb + filters.reduce(0) { $0 + $1.responseDb(at: f, sampleRate: sampleRate) } }
    }

    /// n частот от lo до hi равномерно по логарифму — ось графика.
    static func logFreqs(_ n: Int, lo: Double = 20, hi: Double = 20000) -> [Double] {
        guard n >= 2 else { return [lo] }
        return (0 ..< n).map { lo * pow(hi / lo, Double($0) / Double(n - 1)) }
    }

    /// Подпись формы модели (ключ перевода).
    static func formTitle(_ form: String?) -> String? {
        switch form {
        case "over-ear": "Полноразмерные"
        case "in-ear": "Внутриканальные"
        case "earbud": "Вкладыши"
        default: nil
        }
    }
}

/// Запросы к серверу Sonar за базой AutoEq (без входа). Текст ошибки — русский ключ: экран переводит его `t()`.
struct HeadphoneClient: Sendable {
    var base: URL
    var session = URLSession(configuration: Net.configuration())

    func search(_ query: String) async throws -> [HeadphoneHit] {
        var components = URLComponents(url: base.appending(path: "eq/headphones"), resolvingAgainstBaseURL: false)
        components?.queryItems = [URLQueryItem(name: "q", value: String(query.prefix(80)))]
        guard let url = components?.url else { return [] }
        let data = try await get(url)
        let json = try JSONValue(data: data)
        return (json["items"].array ?? []).compactMap { $0.decode(HeadphoneHit.self) }
    }

    func profile(_ id: String) async throws -> HeadphoneProfile {
        let data = try await get(base.appending(path: "eq/headphones").appending(path: id))
        guard let profile = HeadphoneEQ.parse(data) else {
            throw ServiceError(message: "Коррекция для этой модели не разобралась")
        }
        return profile
    }

    private func get(_ url: URL) async throws -> Data {
        let (data, response) = try await session.data(from: url)
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        guard status == 200 else {
            let message = (try? JSONValue(data: data))?["error"]["message"].string
            throw ServiceError(message: message ?? "Сервер Sonar не отвечает — попробуй позже")
        }
        return data
    }
}
