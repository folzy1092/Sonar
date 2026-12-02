import Foundation

/// Ссылки установки на устройстве — маршрут «Semi Local», как в IPA Hub / Feather (порт ShadowInstallLinks):
/// IPA лежит на `http://127.0.0.1:PORT/sonar.ipa` (без DNS и без TLS на устройстве), а `itms-services`
/// требует https-манифест с доверенным сертификатом. Манифест по параметрам запроса собирает свой сервер
/// (`GET /api/updates/manifest.plist`, API.md §8), он лёг — `api.palera.in/genPlist` (тот же запрос), и последним —
/// статичный plist из репо. Safari открывает страницу `/install`, она передаёт ссылку в iOS.
/// Маршрут через `*.backloop.dev` не переносим: его сертификат отозван 2026-07-31.
/// Только Foundation — покрыт тестами.
enum InstallLinks {
    static let loopback = "127.0.0.1"
    /// Свой манифест (2026-12-02): сервер принимает `fetchurl` только с 127.0.0.1 или своих `/downloads/`.
    static let serverManifestBase = "\(UpdateFeed.server)/api/updates/manifest.plist"
    /// Чужой сервис с тем же запросом — когда свой сервер недоступен.
    static let externalManifestBase = "https://api.palera.in/genPlist"
    /// Последний запасной манифест (palera лежала 2026-11-19 — Cloudflare 521): статичные plist в репо
    /// `updates/ios-install/<порт>.plist`, отдаёт raw.githubusercontent.com (https, доверенный сертификат).
    /// Статичный — значит, порт постоянный и bundle id только наш.
    static let fixedPorts: [UInt16] = [47231, 47232, 47233]
    static let fallbackBundleId = "com.folzy.sonar"
    static let fallbackManifestBase = "https://raw.githubusercontent.com/folzy1092/Sonar/main/updates/ios-install/"
    static let payloadPath = "/sonar.ipa"
    static let pagePath = "/install"

    /// RFC 3986 unreserved, только ASCII: `CharacterSet.alphanumerics` пропустил бы и не-ASCII буквы.
    static let unreserved = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")

    static func encode(_ value: String) -> String {
        value.addingPercentEncoding(withAllowedCharacters: unreserved) ?? ""
    }

    static func payloadURL(port: UInt16) -> URL {
        URL(string: "http://\(loopback):\(port)\(payloadPath)")!
    }

    static func pageURL(port: UInt16) -> URL {
        URL(string: "http://\(loopback):\(port)\(pagePath)")!
    }

    /// palera.in вставляет значения в plist без XML-экранирования (свой сервер экранирует, но запрос у них общий) — в названии оставляем только то,
    /// что экранировать не нужно.
    static func plainTitle(_ title: String) -> String {
        let allowed = Set("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789 .-_()")
        let cleaned = String(title.filter { allowed.contains($0) }).split(separator: " ").joined(separator: " ")
        return cleaned.isEmpty ? "Sonar" : cleaned
    }

    /// Те же символы, что `BUNDLE_RE` в server/sonar/api/updates.py (без `_`): иначе свой сервер ответит 400.
    static func isPlainToken(_ value: String) -> Bool {
        let allowed = Set("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789.-")
        return !value.isEmpty && value.allSatisfy { allowed.contains($0) }
    }

    /// `<база>?bundleid=…&name=…&version=…&fetchurl=…` — один запрос и для своего сервера, и для palera.
    static func manifestURL(base: String, bundleId: String, bundleVersion: String, title: String, payload: URL) -> URL? {
        guard isPlainToken(bundleId), isPlainToken(bundleVersion) else { return nil }
        let query = [
            ("bundleid", bundleId),
            ("name", plainTitle(title)),
            ("version", bundleVersion),
            ("fetchurl", payload.absoluteString),
        ].map { "\($0.0)=\(encode($0.1))" }.joined(separator: "&")
        return URL(string: base + "?" + query)
    }

    static func serverManifestURL(bundleId: String, bundleVersion: String, title: String, payload: URL) -> URL? {
        manifestURL(base: serverManifestBase, bundleId: bundleId, bundleVersion: bundleVersion, title: title, payload: payload)
    }

    static func externalManifestURL(bundleId: String, bundleVersion: String, title: String, payload: URL) -> URL? {
        manifestURL(base: externalManifestBase, bundleId: bundleId, bundleVersion: bundleVersion, title: title, payload: payload)
    }

    /// Запасные манифесты по порядку, когда свой сервер не ответил: palera, потом plist из репо (если порт постоянный).
    static func reserveManifests(bundleId: String, bundleVersion: String, title: String, port: UInt16) -> [Reserve] {
        let payload = payloadURL(port: port)
        return [
            externalManifestURL(bundleId: bundleId, bundleVersion: bundleVersion, title: title, payload: payload)
                .map { Reserve(kind: .external, manifest: $0, timeout: 5) },
            fallbackManifestURL(bundleId: bundleId, port: port).map { Reserve(kind: .repo, manifest: $0, timeout: 8) },
        ].compactMap { $0 }
    }

    struct Reserve: Equatable {
        enum Kind: Equatable { case external, repo }
        let kind: Kind
        let manifest: URL
        let timeout: TimeInterval
    }

    /// Манифест из репо для этого порта; nil — порт не постоянный или bundle id не наш.
    static func fallbackManifestURL(bundleId: String, port: UInt16) -> URL? {
        guard bundleId == fallbackBundleId, fixedPorts.contains(port) else { return nil }
        return URL(string: fallbackManifestBase + "\(port).plist")
    }

    static func itmsURL(manifest: URL) -> URL? {
        let encoded = encode(manifest.absoluteString)
        guard !encoded.isEmpty else { return nil }
        return URL(string: "itms-services://?action=download-manifest&url=" + encoded)
    }

    /// Почему манифест не годится (коротко, для строки диагностики); nil — это plist для нашей IPA.
    static func manifestProblem(data: Data?, statusCode: Int?, error: Error?, payload: URL) -> String? {
        if let error {
            switch (error as? URLError)?.code {
            case .timedOut?: return "нет ответа"
            case .notConnectedToInternet?, .networkConnectionLost?: return "нет интернета"
            case .cannotFindHost?, .dnsLookupFailed?: return "DNS"
            case .secureConnectionFailed?, .serverCertificateUntrusted?, .serverCertificateHasBadDate?,
                 .serverCertificateNotYetValid?, .serverCertificateHasUnknownRoot?, .clientCertificateRejected?:
                return "TLS"
            case let code?: return "ошибка \(code.rawValue)"
            case nil: return "ошибка"
            }
        }
        guard let statusCode else { return "нет ответа" }
        guard statusCode == 200 else { return "HTTP \(statusCode)" }
        let body = data.map { String(decoding: $0, as: UTF8.self) } ?? ""
        guard body.contains("software-package"), body.contains(payload.absoluteString) else { return "неверный ответ" }
        return nil
    }

    /// Страница `/install`: Safari идёт по скрипту, кнопка — на случай второй попытки руками.
    static func installPage(itms: URL) -> String {
        // ссылка — ASCII с процентами: ни кавычек, ни угловых скобок; в атрибуте экранируем только &
        let link = itms.absoluteString
        let attribute = link.replacingOccurrences(of: "&", with: "&amp;")
        return """
        <!doctype html>
        <html lang="ru"><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <title>Sonar</title>
        <style>body{margin:0;padding:24vh 24px 0;background:#09090a;color:#fff;font:17px -apple-system,sans-serif;text-align:center}h1{font-size:24px;margin:0 0 12px}p{margin:0 0 28px;opacity:.6}div{opacity:.6}a{display:inline-block;margin-top:18px;padding:14px 28px;border-radius:999px;background:#f58c9e;color:#09090a;text-decoration:none;font-weight:600}</style>
        </head><body>
        <h1>Нажми «Открыть», потом «Установить»</h1>
        <p>Сначала окно «Открыть в iTunes?», за ним — системное «Установить Sonar?». Не сворачивай Sonar, пока не нажмёшь «Установить».</p>
        <div>Если окно установки не появилось:</div>
        <a href="\(attribute)">Установить Sonar</a>
        <script>window.location="\(link)"</script>
        </body></html>
        """
    }
}
