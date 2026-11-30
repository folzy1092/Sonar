import Foundation

/// Перевод и транслитерация текста с сервера Sonar (docs/PACK_2.md §3, `POST /lyrics/translate`, вход обязателен) — порт
/// `windows/src/lyrics/core/translate.ts`, менять в обоих местах: на сервер — только строки с текстом, ответ раскладывается
/// по номерам строк обратно. Ответ хранится на телефоне (`LyricsTranslateCache`) — в офлайне показывается сохранённый.
enum LyricsTranslate {
    struct ServerLine: Codable, Equatable, Sendable {
        let tr: String
        let translit: String?
    }

    struct ServerResult: Codable, Equatable, Sendable {
        let lines: [ServerLine]
        let same: Bool
    }

    /// Строки для запроса и где они стоят в тексте. Пустые и из одних пробелов — мимо.
    static func compact(_ lines: [String]) -> (sent: [String], at: [Int]) {
        var sent: [String] = []
        var at: [Int] = []
        for (i, text) in lines.enumerated() {
            let s = text.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !s.isEmpty else { continue }
            sent.append(s)
            at.append(i)
        }
        return (sent, at)
    }

    /// Ответ → по строкам текста (та же длина); ответ не той длины — nil (не тот текст).
    static func expand(_ r: ServerResult, at: [Int], total: Int) -> (tr: [String], translit: [String?])? {
        guard r.lines.count == at.count else { return nil }
        var tr = [String](repeating: "", count: total)
        var translit = [String?](repeating: nil, count: total)
        for (k, line) in r.lines.enumerated() where at[k] < total {
            tr[at[k]] = line.tr
            let tl = line.translit?.trimmingCharacters(in: .whitespaces) ?? ""
            translit[at[k]] = tl.isEmpty ? nil : line.translit
        }
        return (tr, translit)
    }

    /// Запрос к серверу. 503 «перевод выключен» — `ServiceError("translate_off")`.
    static func request(base: URL, token: String, ref: String, lang: String, lines: [String],
                        session: URLSession = URLSession(configuration: Net.configuration())) async throws -> ServerResult {
        var request = URLRequest(url: base.appending(path: "lyrics/translate"), timeoutInterval: 45)
        request.httpMethod = "POST"
        request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try JSONSerialization.data(withJSONObject: ["ref": ref, "lang": lang, "lines": lines])
        let (data, response) = try await session.data(for: request)
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        guard status == 200 else {
            let code = (try? JSONValue(data: data))?["error"]["code"].string ?? "http_\(status)"
            throw ServiceError(message: code)
        }
        return try JSONDecoder().decode(ServerResult.self, from: data)
    }
}

/// Сохранённые ответы сервера: файл на трек и язык в Caches (как кэш текстов — переживает перезапуск, офлайн читает его).
struct LyricsTranslateCache: Sendable {
    let dir: URL

    init(dir: URL? = nil) {
        self.dir = dir ?? (FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first ?? FileManager.default.temporaryDirectory)
            .appendingPathComponent("lyrics-translations", isDirectory: true)
    }

    /// Файл — трек, язык и отпечаток отправленных строк: текст сменился (даже той же длины) — другой файл, чужой
    /// перевод не показывается (ПК стирает переводы при новом тексте — `put_lyrics`).
    private func file(_ ref: String, _ lang: String, _ lines: [String]) -> URL {
        let safe = "\(ref)|\(lang)".unicodeScalars.map { CharacterSet.alphanumerics.contains($0) ? String($0) : "_" }.joined()
        return dir.appendingPathComponent("\(safe)-\(Self.fingerprint(lines)).json")
    }

    /// FNV-1a 64 по строкам: стабилен между запусками (`hashValue` Swift — нет).
    static func fingerprint(_ lines: [String]) -> String {
        var h: UInt64 = 0xcbf2_9ce4_8422_2325
        for byte in lines.joined(separator: "\n").utf8 {
            h ^= UInt64(byte)
            h = h &* 0x100_0000_01b3
        }
        return String(h, radix: 16)
    }

    /// Сохранённый ответ для этих отправленных строк; другого текста — nil.
    func load(_ ref: String, _ lang: String, lines: [String]) -> LyricsTranslate.ServerResult? {
        guard let data = try? Data(contentsOf: file(ref, lang, lines)),
              let r = try? JSONDecoder().decode(LyricsTranslate.ServerResult.self, from: data), r.lines.count == lines.count else { return nil }
        return r
    }

    func save(_ r: LyricsTranslate.ServerResult, _ ref: String, _ lang: String, lines: [String]) {
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        if let data = try? JSONEncoder().encode(r) { try? data.write(to: file(ref, lang, lines), options: .atomic) }
    }
}
