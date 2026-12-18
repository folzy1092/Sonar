import CryptoKit
import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

enum SignedUpdateError: Error, Equatable, Sendable {
    case invalidKeys, invalidManifest, invalidSignature, invalidContext, expired, replay, invalidArtifact
}

/// Проверенные данные выпуска. Не использовать непроверенный URL из старого фида.
struct VerifiedSignedUpdate: Sendable, Equatable {
    let build: Int
    let artifactID: String
    let publishedAt: Int
    let size: Int
    let sha256: String
    let pinned: Bool
    let mandatory: Bool
    let channel: String
    let audience: String
    let revision: Int
    let expiresAt: Int
    let downloadURL: URL
    /// Текст для показа. Решение об установке от него не зависит.
    let releaseNotes: String

    fileprivate init(build: Int, claims: SignedUpdateVerifier.Claims) {
        self.build = build
        artifactID = claims.artifactID
        publishedAt = claims.publishedAt
        size = claims.size
        sha256 = claims.sha256
        pinned = claims.pinned
        mandatory = claims.mandatory
        channel = claims.channel
        audience = claims.audience
        revision = claims.revision
        expiresAt = claims.expiresAt
        downloadURL = claims.downloadURL
        releaseNotes = claims.releaseNotes
    }

    /// Файл проверяется до распаковки и переподписи. Вызывать на задаче вне главного потока.
    func verifyIPA(at url: URL) throws {
        try ArtifactDigest.verify(at: url, size: size, sha256: sha256)
    }
}

/// Размер и SHA-256 скачанного файла, потоково (IPA до 200 МБ в память не читается). Общая для подписанного
/// сервером пути и сборок с GitHub (`GitHubBuild.verifyIPA`). nonisolated, без состояния.
enum ArtifactDigest {
    nonisolated static func verify(at url: URL, size: Int, sha256: String) throws {
        guard url.isFileURL, let file = try? FileHandle(forReadingFrom: url) else {
            throw SignedUpdateError.invalidArtifact
        }
        defer { try? file.close() }
        var digest = SHA256()
        var count = 0
        while true {
            try Task.checkCancellation()
            let chunk: Data
            do {
                guard let next = try file.read(upToCount: 1024 * 1024) else { break }
                chunk = next
            } catch {
                throw SignedUpdateError.invalidArtifact
            }
            if chunk.isEmpty { break }
            count += chunk.count
            guard count <= size else { throw SignedUpdateError.invalidArtifact }
            digest.update(data: chunk)
        }
        guard count == size, digest.finalize().map({ String(format: "%02x", $0) }).joined() == sha256 else {
            throw SignedUpdateError.invalidArtifact
        }
    }
}

/// Правила решения, у которого срок мог кончиться, пока качался и готовился файл. Чистые функции, без состояния.
/// Менять в обоих местах: Android `SignedUpdate.kt` `SignedDecisionRules`, Windows `signed_updates.rs` / `update-core.ts`.
enum SignedDecisionRules {
    nonisolated static func isExpired(_ decision: VerifiedSignedUpdate, nowMS: Int) -> Bool {
        decision.expiresAt <= nowMS
    }

    /// Тот же файл: артефакт, SHA-256 и размер совпали (ревизия, срок и ссылка у свежего решения могут быть другими).
    nonisolated static func sameArtifact(_ downloaded: VerifiedSignedUpdate, _ fresh: VerifiedSignedUpdate) -> Bool {
        downloaded.artifactID == fresh.artifactID && downloaded.sha256 == fresh.sha256 && downloaded.size == fresh.size
    }

    /// Свежее решение для скачанного файла; nil — решения нет или оно про другой файл (отменено или заменено).
    nonisolated static func renewed(_ downloaded: VerifiedSignedUpdate, fresh: VerifiedSignedUpdate?) -> VerifiedSignedUpdate? {
        guard let fresh, sameArtifact(downloaded, fresh) else { return nil }
        return fresh
    }
}

/// Compact JWS EdDSA (RFC 7515/8037). Поля и форматы совпадают с server/sonar/update_signing.py.
struct SignedUpdateVerifier: Sendable {
    private let artifactKeys: [String: Data]
    private let decisionKeys: [String: Data]
    private let origin: URLComponents
    private static let channels = ["release", "beta", "dev"]
    private static let names = ["windows": "Sonar-setup.exe", "ios": "Sonar.ipa", "android": "Sonar.apk"]
    private static let maxInteger = 9_007_199_254_740_991

    struct Claims: Sendable {
        let artifactID: String
        let publishedAt: Int
        let size: Int
        let sha256: String
        let pinned: Bool
        let mandatory: Bool
        let channel: String
        let audience: String
        let revision: Int
        let expiresAt: Int
        let downloadURL: URL
        let releaseNotes: String
    }

    init(artifactKeys: [String], decisionKeys: [String], downloadOrigin: String = "https://try-sonar.ru") throws {
        self.artifactKeys = try Self.keys(artifactKeys)
        self.decisionKeys = try Self.keys(decisionKeys)
        guard Set(self.artifactKeys.keys).isDisjoint(with: self.decisionKeys.keys),
              let origin = URLComponents(string: downloadOrigin), origin.scheme == "https",
              origin.host != nil, origin.user == nil, origin.password == nil, origin.query == nil, origin.fragment == nil,
              origin.path.isEmpty || origin.path == "/" else { throw SignedUpdateError.invalidKeys }
        self.origin = origin
    }

    /// Оба пустых списка сохраняют совместимость переходной сборки. Частичная конфигурация закрывает путь обновления.
    static func configuration(bundle: Bundle = .main) throws -> SignedUpdateVerifier? {
        func setting(_ name: String) -> String {
            (bundle.object(forInfoDictionaryKey: name) as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        }
        let artifactKeys = setting("SonarUpdateCIPublicKeys")
        let decisionKeys = setting("SonarUpdateDecisionPublicKeys")
        if artifactKeys.isEmpty && decisionKeys.isEmpty { return nil }
        return try SignedUpdateVerifier(artifactKeys: artifactKeys.components(separatedBy: ","),
                                        decisionKeys: decisionKeys.components(separatedBy: ","))
    }

    private static func keys(_ configured: [String]) throws -> [String: Data] {
        guard !configured.isEmpty else { throw SignedUpdateError.invalidKeys }
        var keys: [String: Data] = [:]
        for encoded in configured {
            guard let raw = decodeBase64URL(encoded.trimmingCharacters(in: .whitespacesAndNewlines)),
                  raw.count == 32, (try? Curve25519.Signing.PublicKey(rawRepresentation: raw)) != nil else {
                throw SignedUpdateError.invalidKeys
            }
            let kid = encodeBase64URL(Data(SHA256.hash(data: raw)))
            guard keys.updateValue(raw, forKey: kid) == nil else { throw SignedUpdateError.invalidKeys }
        }
        return keys
    }

    static func nowMS() -> Int { Int(Date().timeIntervalSince1970 * 1000) }

    static func audience(accountID: String?, channel: String, installedBuild: Int) -> String {
        let subject = accountID.map { "account:\($0)" } ?? "guest"
        let scope = "sonar-update-v1\0\(subject)\0ios\0\(channel)\0\(installedBuild)"
        return SHA256.hash(data: Data(scope.utf8)).map { String(format: "%02x", $0) }.joined()
    }

    func verify(_ data: Data, accountID: String?, channel: String, installedBuild: Int,
                nowMS: Int = SignedUpdateVerifier.nowMS()) throws -> VerifiedSignedUpdate {
        guard installedBuild > 0 else { throw SignedUpdateError.invalidContext }
        let claims = try verifyClaims(
            data, expectedPlatform: "ios", expectedChannel: channel,
            expectedAudience: Self.audience(accountID: accountID, channel: channel, installedBuild: installedBuild),
            nowMS: nowMS
        )
        guard let build = Int(claims.artifactID.dropFirst("ios-build-".count)), build > 0 else {
            throw SignedUpdateError.invalidManifest
        }
        return VerifiedSignedUpdate(build: build, claims: claims)
    }

    /// Общая проверка применяется к одним и тем же тестовым векторам всех платформ.
    func verifyClaims(_ data: Data, expectedPlatform: String, expectedChannel: String,
                      expectedAudience: String, nowMS: Int) throws -> Claims {
        guard data.count <= 131072,
              let envelope = try? JWSObject.parse(data),
              Set(envelope.keys).isSubset(of: ["artifact", "decision", "notes"]),
              case let .string(artifactToken) = envelope["artifact"],
              case let .string(decisionToken) = envelope["decision"] else { throw SignedUpdateError.invalidManifest }
        let artifact = try Self.verifyToken(artifactToken, type: "sonar-artifact+jws", keys: artifactKeys)
        let decision = try Self.verifyToken(decisionToken, type: "sonar-decision+jws", keys: decisionKeys)
        guard Set(artifact.keys) == ["platform", "id", "published_at", "size", "sha256"],
              Set(decision.keys) == ["platform", "artifact_id", "sha256", "channel", "audience", "mode", "mandatory",
                                     "revision", "expires_at", "url"],
              case let .string(tag) = artifact["id"], tag.utf8.count <= 96,
              case let .integer(publishedAt) = artifact["published_at"],
              case let .integer(size) = artifact["size"], size <= 200 * 1024 * 1024,
              case let .string(sha256) = artifact["sha256"],
              sha256.range(of: #"\A[0-9a-f]{64}\z"#, options: .regularExpression) != nil,
              case let .string(mode) = decision["mode"], mode == "normal" || mode == "pinned",
              case let .bool(mandatory) = decision["mandatory"],
              case let .integer(revision) = decision["revision"],
              case let .integer(expiresAt) = decision["expires_at"],
              case let .string(rawURL) = decision["url"] else { throw SignedUpdateError.invalidManifest }
        guard let name = Self.names[expectedPlatform],
              Self.validTag(tag, platform: expectedPlatform),
              artifact["platform"] == .string(expectedPlatform), decision["platform"] == .string(expectedPlatform),
              decision["artifact_id"] == .string(tag), decision["sha256"] == .string(sha256),
              decision["channel"] == .string(expectedChannel), decision["audience"] == .string(expectedAudience),
              expectedAudience.range(of: #"\A[A-Za-z0-9._:-]{1,128}\z"#, options: .regularExpression) != nil else {
            throw SignedUpdateError.invalidContext
        }
        guard expiresAt > nowMS else { throw SignedUpdateError.expired }
        let url = try validatedDownloadURL(rawURL, tag: tag, file: name, requestedChannel: expectedChannel)
        let releaseNotes: String
        if case let .string(notes) = envelope["notes"] { releaseNotes = notes }
        else { releaseNotes = "" }
        return Claims(artifactID: tag, publishedAt: publishedAt, size: size, sha256: sha256,
                      pinned: mode == "pinned", mandatory: mandatory, channel: expectedChannel,
                      audience: expectedAudience, revision: revision, expiresAt: expiresAt, downloadURL: url,
                      releaseNotes: releaseNotes)
    }

    private static func validTag(_ tag: String, platform: String) -> Bool {
        let pattern = platform == "windows"
            ? #"\Awindows-v[0-9]+\.[0-9]+\.[0-9]+[0-9A-Za-z.+-]{0,32}\z"#
            : "\\A\(platform)-build-[0-9]{1,9}\\z"
        return tag.range(of: pattern, options: .regularExpression) != nil
    }

    private func validatedDownloadURL(_ raw: String, tag: String, file: String, requestedChannel: String) throws -> URL {
        guard raw.hasPrefix("https://"), raw.utf8.count <= 2048,
              raw.utf8.allSatisfy({ (33...126).contains($0) }), !raw.contains("\\"), !raw.contains("#"),
              let url = URL(string: raw, encodingInvalidCharacters: false),
              let parts = URLComponents(url: url, resolvingAgainstBaseURL: false),
              parts.percentEncodedHost?.lowercased() == origin.percentEncodedHost?.lowercased(),
              (parts.port ?? 443) == (origin.port ?? 443), parts.user == nil, parts.password == nil,
              let requestedRank = Self.channels.firstIndex(of: requestedChannel) else { throw SignedUpdateError.invalidContext }
        let path = parts.percentEncodedPath.split(separator: "/", omittingEmptySubsequences: false)
        guard path.count == 5, path[0].isEmpty, path[1] == "downloads", path[3] == tag, path[4] == file,
              let fileRank = Self.channels.firstIndex(of: String(path[2])), fileRank <= requestedRank else {
            throw SignedUpdateError.invalidContext
        }
        return url
    }

    /// Подпись и заголовок JWS, подписанного ключом РЕШЕНИЙ, для данных другого типа (флаги функций,
    /// `RemoteFlags.swift`): тот же набор ключей, что у решений об обновлении, и своё `typ`. Тип решения под чужое
    /// `typ` не проходит. Содержимое (поля, значения) разбирает вызывающий; на обновления метод не влияет.
    func decisionPayload(_ token: String, type: String) throws -> Data {
        try Self.verifiedPayload(token, type: type, keys: decisionKeys)
    }

    private static func verifyToken(_ token: String, type: String, keys: [String: Data]) throws -> [String: JWSObject.Value] {
        try JWSObject.parse(verifiedPayload(token, type: type, keys: keys))
    }

    /// Проверка подписи и заголовка; результат — тело (payload) как есть.
    private static func verifiedPayload(_ token: String, type: String, keys: [String: Data]) throws -> Data {
        guard token.utf8.count <= 8192 else { throw SignedUpdateError.invalidManifest }
        let parts = token.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 3, let protected = decodeBase64URL(String(parts[0])),
              let payload = decodeBase64URL(String(parts[1])), let signature = decodeBase64URL(String(parts[2])),
              signature.count == 64 else { throw SignedUpdateError.invalidManifest }
        let header = try JWSObject.parse(protected)
        guard Set(header.keys) == ["alg", "kid", "typ"], header["alg"] == .string("EdDSA"), header["typ"] == .string(type),
              case let .string(kid) = header["kid"], let raw = keys[kid],
              let key = try? Curve25519.Signing.PublicKey(rawRepresentation: raw),
              key.isValidSignature(signature, for: Data("\(parts[0]).\(parts[1])".utf8)) else {
            throw SignedUpdateError.invalidSignature
        }
        return payload
    }

    private static func encodeBase64URL(_ data: Data) -> String {
        data.base64EncodedString().replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }

    static func decodeBase64URL(_ string: String) -> Data? {
        guard !string.isEmpty,
              string.utf8.allSatisfy({ (65...90).contains($0) || (97...122).contains($0) || (48...57).contains($0)
                  || $0 == 45 || $0 == 95 }) else { return nil }
        let base64 = string.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        let padded = base64 + String(repeating: "=", count: (4 - base64.utf8.count % 4) % 4)
        guard let data = Data(base64Encoded: padded), encodeBase64URL(data) == string else { return nil }
        return data
    }

    /// В подписываемых объектах только скаляры. Дубли имён и числа с дробью не принимаются.
    private struct JWSObject {
        enum Value: Equatable {
            case string(String), integer(Int), bool(Bool)
        }

        private let bytes: [UInt8]
        private var position = 0

        static func parse(_ data: Data) throws -> [String: Value] {
            var parser = JWSObject(bytes: Array(data))
            return try parser.object()
        }

        private var next: UInt8? { position < bytes.count ? bytes[position] : nil }

        private mutating func skipSpace() {
            while let next, [9, 10, 13, 32].contains(next) { position += 1 }
        }

        private mutating func consume(_ byte: UInt8) -> Bool {
            skipSpace()
            guard next == byte else { return false }
            position += 1
            return true
        }

        private mutating func string() throws -> String {
            guard consume(34) else { throw SignedUpdateError.invalidManifest }
            let start = position - 1
            while let next {
                position += 1
                if next == 92 {
                    if position < bytes.count { position += 1 }
                } else if next == 34 {
                    guard let value = try? JSONDecoder().decode(String.self, from: Data(bytes[start..<position])) else {
                        throw SignedUpdateError.invalidManifest
                    }
                    return value
                }
            }
            throw SignedUpdateError.invalidManifest
        }

        private mutating func value() throws -> Value {
            skipSpace()
            if next == 34 { return .string(try string()) }
            let start = position
            while let next, (48...57).contains(next) || (97...122).contains(next) { position += 1 }
            let text = String(decoding: bytes[start..<position], as: UTF8.self)
            if text == "true" { return .bool(true) }
            if text == "false" { return .bool(false) }
            guard let number = Int(text), number > 0, number <= SignedUpdateVerifier.maxInteger,
                  String(number) == text else { throw SignedUpdateError.invalidManifest }
            return .integer(number)
        }

        private mutating func object() throws -> [String: Value] {
            guard consume(123) else { throw SignedUpdateError.invalidManifest }
            var values: [String: Value] = [:]
            repeat {
                let name = try string()
                guard values[name] == nil, consume(58) else { throw SignedUpdateError.invalidManifest }
                values[name] = try value()
            } while consume(44)
            guard consume(125) else { throw SignedUpdateError.invalidManifest }
            skipSpace()
            guard next == nil else { throw SignedUpdateError.invalidManifest }
            return values
        }
    }
}

/// Подпись CI для канала «Только мне» (`sonar-artifact.jws` рядом с `Sonar.ipa` в релизе GitHub,
/// docs/UPDATE_SIGNING.md): решение сервера не нужно, но если ключи CI вшиты, файл без подписи не ставится.
extension SignedUpdateVerifier {
    /// Ключи CI из Info.plist (`SonarUpdateCIPublicKeys`); nil — не вшиты (сборка без ключей).
    static func ciPublicKeys(bundle: Bundle = .main) -> [String]? {
        let raw = (bundle.object(forInfoDictionaryKey: "SonarUpdateCIPublicKeys") as? String ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard !raw.isEmpty else { return nil }
        return raw.components(separatedBy: ",")
    }

    /// Подпись и поля артефакта: платформа, тег, размер и SHA-256 должны совпасть с ассетом GitHub.
    static func verifyCIArtifact(_ token: String, ciKeys: [String], platform: String, tag: String,
                                 size: Int, sha256: String) throws {
        let artifact = try verifyToken(token, type: "sonar-artifact+jws", keys: keys(ciKeys))
        guard Set(artifact.keys) == ["platform", "id", "published_at", "size", "sha256"],
              case .integer(_) = artifact["published_at"] else { throw SignedUpdateError.invalidManifest }
        guard validTag(tag, platform: platform), artifact["platform"] == .string(platform), artifact["id"] == .string(tag),
              artifact["size"] == .integer(size), artifact["sha256"] == .string(sha256.lowercased()) else {
            throw SignedUpdateError.invalidContext
        }
    }
}

/// Память последнего решения в каждой области. Одинаковая ревизия допускает новый срок и ссылку на тот же файл.
@MainActor
final class SignedUpdateReplayStore {
    static let shared = SignedUpdateReplayStore()
    private let defaults: UserDefaults

    private struct Receipt: Codable, Equatable {
        let revision: Int
        let artifactID: String
        let publishedAt: Int
        let size: Int
        let sha256: String
        let pinned: Bool
        let mandatory: Bool
    }

    init(defaults: UserDefaults = .standard) { self.defaults = defaults }

    func accept(_ update: VerifiedSignedUpdate, accountID: String?, channel: String, installedBuild: Int,
                nowMS: Int = SignedUpdateVerifier.nowMS()) throws {
        guard installedBuild > 0, update.channel == channel,
              update.audience == SignedUpdateVerifier.audience(accountID: accountID, channel: channel,
                                                               installedBuild: installedBuild) else {
            throw SignedUpdateError.invalidContext
        }
        guard update.expiresAt > nowMS else { throw SignedUpdateError.expired }
        let receipt = Receipt(revision: update.revision, artifactID: update.artifactID, publishedAt: update.publishedAt,
                              size: update.size, sha256: update.sha256, pinned: update.pinned, mandatory: update.mandatory)
        let key = "sonar.update.decision.v1.\(update.audience)"
        if let stored = defaults.object(forKey: key) {
            guard let data = stored as? Data, let previous = try? JSONDecoder().decode(Receipt.self, from: data),
                  receipt.revision >= previous.revision else { throw SignedUpdateError.replay }
            if receipt.revision == previous.revision {
                guard receipt == previous else { throw SignedUpdateError.replay }
                return
            }
        }
        defaults.set(try JSONEncoder().encode(receipt), forKey: key)
    }
}

/// Временная ссылка действительна только на исходном адресе. Не переносить её или авторизацию на редирект.
final class SignedUpdateRedirectPolicy: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping @Sendable (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}
