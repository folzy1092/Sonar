import CryptoKit
import Foundation
import XCTest
@testable import Sonar

// Дистанционное отключение функций на iPhone (docs/RELIABILITY_7.md п. 6): общие векторы `updates/flags-vectors.json`
// (все случаи и последовательности), правило ревизий, файл (порча, перепроверка), нет ключей, сроки, возврат функции,
// офлайн (ни одного запроса), расписание 30 минут. Менять в обоих местах: Windows `remote_flags.rs` и
// `remote-flags.svelte.test.ts`, Android — свой набор.

private let vectorsNow = 1_800_000_000_000

/// Файл с общими векторами.
private struct FlagVectors: Decodable {
    /// Имена выключенных функций по платформам.
    struct Disabled: Decodable {
        let windows: [String]
        let ios: [String]
        let android: [String]
    }

    struct Case: Decodable {
        let name: String
        let token: String
        let valid: Bool
        let revision: Int?
        let disabled_at_now: Disabled
    }

    struct Sequence: Decodable {
        let name: String
        let tokens: [String]
        let accepted_revision_after: Int
        let accepted_issued_at_after: Int
    }

    let now_ms: Int
    let known_flags: [String]
    let keys: [String: String]
    let cases: [Case]
    let sequences: [Sequence]

    static func load() throws -> FlagVectors {
        let path = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../updates/flags-vectors.json")
        return try JSONDecoder().decode(FlagVectors.self, from: Data(contentsOf: path))
    }
}

/// Ключ решений для токенов, которые тесты подписывают сами: детерминированный, чтобы тесты не зависели от случая.
private struct TestSigner {
    let key: Curve25519.Signing.PrivateKey
    let artifactKey: Curve25519.Signing.PrivateKey

    init(seed: UInt8 = 7) throws {
        key = try Curve25519.Signing.PrivateKey(rawRepresentation: Data(repeating: seed, count: 32))
        artifactKey = try Curve25519.Signing.PrivateKey(rawRepresentation: Data(repeating: seed &+ 100, count: 32))
    }

    var verifier: SignedUpdateVerifier {
        get throws {
            try SignedUpdateVerifier(
                artifactKeys: [Self.base64URL(artifactKey.publicKey.rawRepresentation)],
                decisionKeys: [Self.base64URL(key.publicKey.rawRepresentation)]
            )
        }
    }

    static func base64URL(_ data: Data) -> String {
        data.base64EncodedString().replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }

    /// Подписать произвольное тело (JSON-текст как есть) с заданным заголовком.
    func sign(body: String, type: String = "sonar-flags+jws", header: [String: String]? = nil,
              with signingKey: Curve25519.Signing.PrivateKey? = nil) throws -> String {
        let signingKey = signingKey ?? key
        let kid = Self.base64URL(Data(SHA256.hash(data: signingKey.publicKey.rawRepresentation)))
        let fields = header ?? ["alg": "EdDSA", "kid": kid, "typ": type]
        let headerData = try JSONSerialization.data(withJSONObject: fields, options: [.sortedKeys])
        let message = "\(Self.base64URL(headerData)).\(Self.base64URL(Data(body.utf8)))"
        let signature = try signingKey.signature(for: Data(message.utf8))
        return "\(message).\(Self.base64URL(signature))"
    }

    /// Токен по полям документа (`flags` — готовый JSON-текст).
    func token(revision: Int, issuedAt: Int? = nil, expiresAt: Int? = nil, flags: String? = nil) throws -> String {
        let issued = issuedAt ?? revision
        let expires = expiresAt ?? issued + 3_600_000
        let flagsText = flags ?? Self.blendFlag(until: issued + 1_800_000)
        return try sign(body: #"{"revision":\#(revision),"issued_at":\#(issued),"expires_at":\#(expires),"flags":\#(flagsText)}"#)
    }

    static func blendFlag(until: Int, platforms: String = #"["android","ios","windows"]"#) -> String {
        #"{"blend":{"platforms":\#(platforms),"until":\#(until)}}"#
    }
}

private func flagsTempDirectory() -> URL {
    URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("remote-flags-\(UUID().uuidString)")
}

private func flagsDisabled(_ document: RemoteFlagsDocument, platform: String, nowMS: Int, known: [String]) -> Bool {
    known.contains { document.isOff($0, platform: platform, nowMS: nowMS) }
}

private func disabledNames(_ document: RemoteFlagsDocument, platform: String, nowMS: Int, known: [String]) -> [String] {
    known.filter { document.isOff($0, platform: platform, nowMS: nowMS) }.sorted()
}

// MARK: - общие векторы и правила проверки

final class RemoteFlagsRulesTests: XCTestCase {
    func testAllSharedCases() throws {
        let vectors = try FlagVectors.load()
        let verifier = try SignedUpdateVerifier(
            artifactKeys: [TestSigner.base64URL(Data(repeating: 9, count: 32))],
            decisionKeys: Array(vectors.keys.values)
        )
        XCTAssertEqual(vectors.now_ms, vectorsNow)
        XCTAssertEqual(vectors.known_flags, RemoteFlags.known)
        XCTAssertGreaterThan(vectors.cases.count, 13) // набор растёт: не меньше, чем было, и все случаи проверяются ниже
        for item in vectors.cases {
            guard let document = try? RemoteFlagsRules.parse(item.token, verifier: verifier) else {
                XCTAssertFalse(item.valid, item.name)
                XCTAssertEqual(item.disabled_at_now.ios, [], item.name)
                continue
            }
            XCTAssertTrue(item.valid, item.name)
            XCTAssertEqual(document.revision, item.revision, item.name)
            for (platform, expected) in [("windows", item.disabled_at_now.windows), ("ios", item.disabled_at_now.ios),
                                         ("android", item.disabled_at_now.android)] {
                XCTAssertEqual(
                    disabledNames(document, platform: platform, nowMS: vectors.now_ms, known: vectors.known_flags),
                    expected.sorted(), "\(item.name) \(platform)"
                )
            }
        }
    }

    func testAllSharedSequences() throws {
        let vectors = try FlagVectors.load()
        let verifier = try SignedUpdateVerifier(
            artifactKeys: [TestSigner.base64URL(Data(repeating: 9, count: 32))],
            decisionKeys: Array(vectors.keys.values)
        )
        XCTAssertGreaterThan(vectors.sequences.count, 4)
        for sequence in vectors.sequences {
            let file = RemoteFlagsFile(directory: flagsTempDirectory())
            defer { try? FileManager.default.removeItem(at: file.directory) }
            var ledger = RemoteFlagsLedger()
            for token in sequence.tokens { _ = try? ledger.accept(token, file: file, verifier: verifier) }
            let expected = RemoteFlagsStamp(revision: sequence.accepted_revision_after,
                                            issuedAt: sequence.accepted_issued_at_after)
            XCTAssertEqual(ledger.seen, expected, sequence.name)
            // то же самое после перезапуска: файл содержит принятый последним и перепроверяется
            XCTAssertEqual(file.read(verifier: verifier)?.stamp, expected, sequence.name)
            var restarted = RemoteFlagsLedger()
            XCTAssertEqual(restarted.current(file: file, verifier: verifier)?.stamp, expected, sequence.name)
        }
    }

    func testValidTokenParses() throws {
        let signer = try TestSigner()
        let document = try RemoteFlagsRules.parse(try signer.token(revision: 5, issuedAt: 5, expiresAt: 100, flags:
            TestSigner.blendFlag(until: 50)), verifier: signer.verifier)
        XCTAssertEqual(document.revision, 5)
        XCTAssertEqual(document.flags["blend"], .init(platforms: ["android", "ios", "windows"], until: 50))
        XCTAssertTrue(document.isOff("blend", platform: "ios", nowMS: 49))
        XCTAssertFalse(document.isOff("blend", platform: "ios", nowMS: 50))
        XCTAssertFalse(document.isOff("blend", platform: "ios", nowMS: 100))
        XCTAssertFalse(document.isOff("other", platform: "ios", nowMS: 1))
    }

    func testSignatureProblemsAreRejected() throws {
        let signer = try TestSigner()
        let good = try signer.token(revision: 5)
        XCTAssertNoThrow(try RemoteFlagsRules.parse(good, verifier: signer.verifier))
        // подмена тела при прежней подписи
        let parts = good.split(separator: ".", omittingEmptySubsequences: false)
        let forged = TestSigner.base64URL(Data(#"{"revision":6,"issued_at":6,"expires_at":9,"flags":{}}"#.utf8))
        XCTAssertThrowsError(try RemoteFlagsRules.parse("\(parts[0]).\(forged).\(parts[2])", verifier: signer.verifier)) {
            XCTAssertEqual($0 as? RemoteFlagsError, .signature)
        }
        // чужой ключ (kid совпадает по форме, но ключа нет в наборе)
        let foreign = try TestSigner(seed: 21)
        XCTAssertThrowsError(try RemoteFlagsRules.parse(try foreign.token(revision: 5), verifier: signer.verifier)) {
            XCTAssertEqual($0 as? RemoteFlagsError, .signature)
        }
        // другой тип документа
        let wrongType = try signer.sign(body: #"{"revision":5,"issued_at":5,"expires_at":9,"flags":{}}"#, type: "sonar-decision+jws")
        XCTAssertThrowsError(try RemoteFlagsRules.parse(wrongType, verifier: signer.verifier)) {
            XCTAssertEqual($0 as? RemoteFlagsError, .signature)
        }
        // ключ артефактов не годится для флагов
        let byArtifact = try signer.sign(body: #"{"revision":5,"issued_at":5,"expires_at":9,"flags":{}}"#,
                                         with: signer.artifactKey)
        XCTAssertThrowsError(try RemoteFlagsRules.parse(byArtifact, verifier: signer.verifier)) {
            XCTAssertEqual($0 as? RemoteFlagsError, .signature)
        }
        // лишнее поле заголовка и неверный alg
        let kid = TestSigner.base64URL(Data(SHA256.hash(data: signer.key.publicKey.rawRepresentation)))
        let body = #"{"revision":5,"issued_at":5,"expires_at":9,"flags":{}}"#
        for header in [["alg": "EdDSA", "kid": kid, "typ": "sonar-flags+jws", "x": "1"],
                       ["alg": "none", "kid": kid, "typ": "sonar-flags+jws"],
                       ["alg": "EdDSA", "typ": "sonar-flags+jws"]] {
            XCTAssertThrowsError(try RemoteFlagsRules.parse(try signer.sign(body: body, header: header), verifier: signer.verifier)) {
                XCTAssertEqual($0 as? RemoteFlagsError, .signature, "\(header)")
            }
        }
        XCTAssertThrowsError(try RemoteFlagsRules.parse("a.b", verifier: signer.verifier))
        XCTAssertThrowsError(try RemoteFlagsRules.parse("", verifier: signer.verifier))
    }

    func testFormatViolationsSignedWithTrustedKeyAreRejected() throws {
        let signer = try TestSigner()
        let ok = #"{"blend":{"platforms":["ios"],"until":9}}"#
        let bad: [(String, String)] = [
            ("лишнее поле", #"{"revision":5,"issued_at":5,"expires_at":9,"flags":\#(ok),"x":1}"#),
            ("нет поля", #"{"revision":5,"issued_at":5,"flags":\#(ok)}"#),
            ("expires не позже issued", #"{"revision":5,"issued_at":9,"expires_at":9,"flags":\#(ok)}"#),
            ("ревизия 0", #"{"revision":0,"issued_at":5,"expires_at":9,"flags":\#(ok)}"#),
            ("ревизия выше 2^53-1", #"{"revision":9007199254740992,"issued_at":5,"expires_at":9,"flags":\#(ok)}"#),
            ("ревизия дробь", #"{"revision":5.5,"issued_at":5,"expires_at":9,"flags":\#(ok)}"#),
            ("ревизия строка", #"{"revision":"5","issued_at":5,"expires_at":9,"flags":\#(ok)}"#),
            ("ревизия отрицательная", #"{"revision":-5,"issued_at":5,"expires_at":9,"flags":\#(ok)}"#),
            ("ведущий ноль", #"{"revision":05,"issued_at":5,"expires_at":9,"flags":\#(ok)}"#),
            ("повтор имени поля", #"{"revision":5,"revision":6,"issued_at":5,"expires_at":9,"flags":\#(ok)}"#),
            ("повтор имени флага", #"{"revision":5,"issued_at":5,"expires_at":9,"flags":{"blend":{"platforms":["ios"],"until":9},"blend":{"platforms":["ios"],"until":9}}}"#),
            ("платформы не по порядку", #"{"revision":5,"issued_at":5,"expires_at":9,"flags":{"blend":{"platforms":["windows","ios"],"until":9}}}"#),
            ("платформы пусты", #"{"revision":5,"issued_at":5,"expires_at":9,"flags":{"blend":{"platforms":[],"until":9}}}"#),
            ("платформы с повтором", #"{"revision":5,"issued_at":5,"expires_at":9,"flags":{"blend":{"platforms":["ios","ios"],"until":9}}}"#),
            ("неизвестная платформа", #"{"revision":5,"issued_at":5,"expires_at":9,"flags":{"blend":{"platforms":["macos"],"until":9}}}"#),
            ("until нет", #"{"revision":5,"issued_at":5,"expires_at":9,"flags":{"blend":{"platforms":["ios"]}}}"#),
            ("until с лишним полем", #"{"revision":5,"issued_at":5,"expires_at":9,"flags":{"blend":{"platforms":["ios"],"until":9,"x":1}}}"#),
            ("имя с заглавной", #"{"revision":5,"issued_at":5,"expires_at":9,"flags":{"Blend":{"platforms":["ios"],"until":9}}}"#),
            ("имя с цифры", #"{"revision":5,"issued_at":5,"expires_at":9,"flags":{"1blend":{"platforms":["ios"],"until":9}}}"#),
            ("имя пустое", #"{"revision":5,"issued_at":5,"expires_at":9,"flags":{"":{"platforms":["ios"],"until":9}}}"#),
            ("имя длиннее 32", #"{"revision":5,"issued_at":5,"expires_at":9,"flags":{"\#(String(repeating: "a", count: 33))":{"platforms":["ios"],"until":9}}}"#),
            ("flags не объект", #"{"revision":5,"issued_at":5,"expires_at":9,"flags":[]}"#),
            ("true вместо числа", #"{"revision":true,"issued_at":5,"expires_at":9,"flags":{}}"#),
            ("мусор после объекта", #"{"revision":5,"issued_at":5,"expires_at":9,"flags":{}} x"#),
            ("не JSON", "not json"),
        ]
        for (name, body) in bad {
            XCTAssertThrowsError(try RemoteFlagsRules.parse(try signer.sign(body: body), verifier: signer.verifier), name) {
                XCTAssertEqual($0 as? RemoteFlagsError, .format, name)
            }
        }
    }

    func testFlagCountLimitIsThirtyTwo() throws {
        let signer = try TestSigner()
        func tokenWith(count: Int) throws -> String {
            let entries = (0 ..< count).map { #""f\#($0)":{"platforms":["ios"],"until":9}"# }.joined(separator: ",")
            return try signer.token(revision: 5, issuedAt: 5, expiresAt: 9, flags: "{\(entries)}")
        }
        let document = try RemoteFlagsRules.parse(try tokenWith(count: 32), verifier: signer.verifier)
        XCTAssertEqual(document.flags.count, 32)
        XCTAssertThrowsError(try RemoteFlagsRules.parse(try tokenWith(count: 33), verifier: signer.verifier)) {
            XCTAssertEqual($0 as? RemoteFlagsError, .format)
        }
    }

    func testNamePatternBoundaries() throws {
        let signer = try TestSigner()
        let longest = "a" + String(repeating: "z0_", count: 10) + "9" // 32 байта
        XCTAssertEqual(longest.utf8.count, 32)
        let document = try RemoteFlagsRules.parse(try signer.token(
            revision: 5, issuedAt: 5, expiresAt: 9, flags: #"{"\#(longest)":{"platforms":["ios"],"until":9}}"#
        ), verifier: signer.verifier)
        XCTAssertNotNil(document.flags[longest])
    }

    func testUnknownFlagIsValidButNotExposed() throws {
        let signer = try TestSigner()
        let document = try RemoteFlagsRules.parse(try signer.token(
            revision: 5, issuedAt: 5, expiresAt: 100, flags: #"{"future_thing":{"platforms":["ios"],"until":50}}"#
        ), verifier: signer.verifier)
        XCTAssertEqual(document.flags.count, 1)
        XCTAssertFalse(flagsDisabled(document, platform: "ios", nowMS: 10, known: RemoteFlags.known))
        // неизвестный флаг срок для пересчёта не ставит: ближайшее — только срок документа
        XCTAssertEqual(document.nextChange(known: RemoteFlags.known, platform: "ios", after: 10), 100)
    }

    func testNextChangeIsNearestExpiryOrUntilOfKnownFlag() throws {
        let document = RemoteFlagsDocument(
            revision: 1, issuedAt: 1, expiresAt: 100,
            flags: ["blend": .init(platforms: ["ios"], until: 60), "other": .init(platforms: ["ios"], until: 20)]
        )
        XCTAssertEqual(document.nextChange(known: ["blend"], platform: "ios", after: 10), 60)
        XCTAssertEqual(document.nextChange(known: ["blend"], platform: "ios", after: 60), 100)
        XCTAssertNil(document.nextChange(known: ["blend"], platform: "ios", after: 100))
        XCTAssertEqual(document.nextChange(known: ["blend"], platform: "windows", after: 10), 100)
    }

    func testStrictJSON() {
        func parse(_ text: String) -> StrictJSON.Value? { StrictJSON.parse(Data(text.utf8)) }
        XCTAssertEqual(parse(#"{"a":1,"b":[ "x", 2 ]}"#), .object(["a": .int(1), "b": .array([.string("x"), .int(2)])]))
        XCTAssertEqual(parse("0"), .int(0))
        XCTAssertNil(parse(#"{"a":1,"a":2}"#))
        for bad in ["true", "false", "null", "1.5", "-1", "1e3", "01", "[1,]", #"{"a":1,}"#, #"{"a"1}"#, "1 2", "", #"{"a":1"#,
                    #"["a"#, "99999999999999999999"] {
            XCTAssertNil(parse(bad), bad)
        }
        XCTAssertNil(parse(String(repeating: "[", count: 20) + String(repeating: "]", count: 20)))
        XCTAssertEqual(parse(#""é\n""#), .string("é\n"))
    }
}

// MARK: - файл и правило ревизий

final class RemoteFlagsFileTests: XCTestCase {
    private func make() throws -> (signer: TestSigner, verifier: SignedUpdateVerifier, file: RemoteFlagsFile) {
        let signer = try TestSigner()
        let file = RemoteFlagsFile(directory: flagsTempDirectory())
        addTeardownBlock { try? FileManager.default.removeItem(at: file.directory) }
        return (signer, try signer.verifier, file)
    }

    func testRoundTripAndReverification() throws {
        let (signer, verifier, file) = try make()
        XCTAssertNil(file.read(verifier: verifier))
        try file.write(try signer.token(revision: 5))
        XCTAssertEqual(file.read(verifier: verifier)?.revision, 5)
        // тот же файл под другим набором ключей не читается
        let other = try TestSigner(seed: 33).verifier
        XCTAssertNil(file.read(verifier: other))
    }

    func testCorruptionMeansNoFile() throws {
        let (signer, verifier, file) = try make()
        let good = try signer.token(revision: 5)
        try file.write(good)
        for broken in [String(good.dropLast(3)), good + "x", "", "мусор", String(repeating: "a", count: 20_000), good.replacingOccurrences(of: ".", with: "")] {
            try Data(broken.utf8).write(to: file.url)
            XCTAssertNil(file.read(verifier: verifier), String(broken.prefix(20)))
        }
        try Data([0xFF, 0xFE, 0x00]).write(to: file.url)
        XCTAssertNil(file.read(verifier: verifier))
        // перенос строки в конце — не порча
        try Data((good + "\n").utf8).write(to: file.url)
        XCTAssertEqual(file.read(verifier: verifier)?.revision, 5)
    }

    func testWriteIsAtomicAndReplaces() throws {
        let (signer, verifier, file) = try make()
        try file.write(try signer.token(revision: 5))
        try file.write(try signer.token(revision: 6))
        XCTAssertEqual(file.read(verifier: verifier)?.revision, 6)
        let names = try FileManager.default.contentsOfDirectory(atPath: file.directory.path)
        XCTAssertEqual(names, [RemoteFlagsFile.name])
    }

    func testLedgerRule() throws {
        let (signer, verifier, file) = try make()
        var ledger = RemoteFlagsLedger()
        XCTAssertNil(ledger.current(file: file, verifier: verifier))
        _ = try ledger.accept(try signer.token(revision: 5, issuedAt: 100), file: file, verifier: verifier)
        // младшая ревизия
        XCTAssertThrowsError(try ledger.accept(try signer.token(revision: 4, issuedAt: 999), file: file, verifier: verifier)) {
            XCTAssertEqual($0 as? RemoteFlagsError, .stale)
        }
        // та же ревизия, issued_at раньше
        XCTAssertThrowsError(try ledger.accept(try signer.token(revision: 5, issuedAt: 99), file: file, verifier: verifier)) {
            XCTAssertEqual($0 as? RemoteFlagsError, .stale)
        }
        // та же ревизия, issued_at позже или равен — принимается
        _ = try ledger.accept(try signer.token(revision: 5, issuedAt: 100), file: file, verifier: verifier)
        _ = try ledger.accept(try signer.token(revision: 5, issuedAt: 101), file: file, verifier: verifier)
        XCTAssertEqual(ledger.seen, RemoteFlagsStamp(revision: 5, issuedAt: 101))
        // непроходящий токен не меняет планку
        XCTAssertThrowsError(try ledger.accept("a.b.c", file: file, verifier: verifier))
        XCTAssertEqual(ledger.seen, RemoteFlagsStamp(revision: 5, issuedAt: 101))
    }

    func testExpiredDocumentIsStillAcceptedAsRevision() throws {
        let (signer, verifier, file) = try make()
        var ledger = RemoteFlagsLedger()
        // срок давно прошёл — на приём это не влияет
        let document = try ledger.accept(try signer.token(revision: 5, issuedAt: 5, expiresAt: 6), file: file, verifier: verifier)
        XCTAssertEqual(document.revision, 5)
        XCTAssertEqual(ledger.seen?.revision, 5)
    }

    func testCorruptionDoesNotLowerTheFloorInTheSameProcess() throws {
        let (signer, verifier, file) = try make()
        var ledger = RemoteFlagsLedger()
        _ = try ledger.accept(try signer.token(revision: 9), file: file, verifier: verifier)
        try Data("мусор".utf8).write(to: file.url)
        XCTAssertNil(ledger.current(file: file, verifier: verifier))
        XCTAssertThrowsError(try ledger.accept(try signer.token(revision: 8), file: file, verifier: verifier)) {
            XCTAssertEqual($0 as? RemoteFlagsError, .stale)
        }
        _ = try ledger.accept(try signer.token(revision: 10), file: file, verifier: verifier)
        XCTAssertEqual(ledger.seen?.revision, 10)
    }

    func testFloorFromFileAppliesToFreshLedger() throws {
        let (signer, verifier, file) = try make()
        try file.write(try signer.token(revision: 7))
        var fresh = RemoteFlagsLedger()
        XCTAssertThrowsError(try fresh.accept(try signer.token(revision: 6), file: file, verifier: verifier)) {
            XCTAssertEqual($0 as? RemoteFlagsError, .stale)
        }
        XCTAssertEqual(fresh.seen?.revision, 7)
    }

    func testMarkSurvivesTokenCorruptionAndRestart() throws {
        let (signer, verifier, file) = try make()
        var first = RemoteFlagsLedger()
        _ = try first.accept(try signer.token(revision: 5, issuedAt: 100), file: file, verifier: verifier)
        XCTAssertEqual(file.readMark(), RemoteFlagsStamp(revision: 5, issuedAt: 100))
        try Data("мусор".utf8).write(to: file.url)
        // «перезапуск»: новый экземпляр с тем же хранилищем
        var restarted = RemoteFlagsLedger()
        XCTAssertNil(restarted.current(file: file, verifier: verifier))
        XCTAssertEqual(restarted.seen, RemoteFlagsStamp(revision: 5, issuedAt: 100))
        XCTAssertThrowsError(try restarted.accept(try signer.token(revision: 4, issuedAt: 999), file: file, verifier: verifier)) {
            XCTAssertEqual($0 as? RemoteFlagsError, .stale)
        }
        XCTAssertThrowsError(try restarted.accept(try signer.token(revision: 5, issuedAt: 99), file: file, verifier: verifier)) {
            XCTAssertEqual($0 as? RemoteFlagsError, .stale)
        }
        // та же пара и новее — принимаются; без вызова `current` (свежий экземпляр сразу на `accept`) то же самое
        var cold = RemoteFlagsLedger()
        XCTAssertThrowsError(try cold.accept(try signer.token(revision: 4), file: file, verifier: verifier)) {
            XCTAssertEqual($0 as? RemoteFlagsError, .stale)
        }
        _ = try cold.accept(try signer.token(revision: 5, issuedAt: 100), file: file, verifier: verifier)
        _ = try cold.accept(try signer.token(revision: 5, issuedAt: 101), file: file, verifier: verifier)
        XCTAssertEqual(file.readMark(), RemoteFlagsStamp(revision: 5, issuedAt: 101))
    }

    func testCorruptOrMissingMarkFallsBackToToken() throws {
        let (signer, verifier, file) = try make()
        try file.write(try signer.token(revision: 7, issuedAt: 50))
        for broken in [nil, "", "мусор", "7", "7 50 1", "7  50", "07 50", "-7 50", "7 5.5", "0 50", "7 0",
                       "9007199254740992 50", String(repeating: "9", count: 100)] as [String?] {
            if let broken { try Data(broken.utf8).write(to: file.markURL) } else { try? FileManager.default.removeItem(at: file.markURL) }
            XCTAssertNil(file.readMark(), broken ?? "нет файла")
            var ledger = RemoteFlagsLedger()
            XCTAssertEqual(ledger.current(file: file, verifier: verifier)?.revision, 7, broken ?? "нет файла")
            XCTAssertEqual(ledger.seen, RemoteFlagsStamp(revision: 7, issuedAt: 50))
            XCTAssertThrowsError(try ledger.accept(try signer.token(revision: 6), file: file, verifier: verifier))
        }
        // и отметка, и токен испорчены — планки нет
        try Data("мусор".utf8).write(to: file.url)
        var empty = RemoteFlagsLedger()
        XCTAssertNil(empty.current(file: file, verifier: verifier))
        XCTAssertNil(empty.seen)
    }

    func testTokenOlderThanMarkDoesNotAct() throws {
        let (signer, verifier, file) = try make()
        try file.write(try signer.token(revision: 4))
        try file.writeMark(RemoteFlagsStamp(revision: 5, issuedAt: 5))
        var ledger = RemoteFlagsLedger()
        XCTAssertNil(ledger.current(file: file, verifier: verifier))
        XCTAssertEqual(ledger.seen, RemoteFlagsStamp(revision: 5, issuedAt: 5))
        // токен новее отметки (отметка не успела записаться) — действует и поднимает планку
        try file.write(try signer.token(revision: 6))
        var next = RemoteFlagsLedger()
        XCTAssertEqual(next.current(file: file, verifier: verifier)?.revision, 6)
        XCTAssertEqual(next.seen?.revision, 6)
    }

    func testWriteFailureStillAppliesAndKeepsFloor() throws {
        let (signer, verifier, _) = try make()
        // «каталог» — обычный файл: запись невозможна
        let blocker = flagsTempDirectory()
        try Data("x".utf8).write(to: blocker)
        addTeardownBlock { try? FileManager.default.removeItem(at: blocker) }
        let broken = RemoteFlagsFile(directory: blocker)
        var ledger = RemoteFlagsLedger()
        var failures = 0
        let document = try ledger.accept(try signer.token(revision: 5), file: broken, verifier: verifier) { _ in failures += 1 }
        XCTAssertEqual(document.revision, 5)
        XCTAssertEqual(failures, 1)
        XCTAssertThrowsError(try ledger.accept(try signer.token(revision: 4), file: broken, verifier: verifier))
    }

    func testTokenInConfig() throws {
        func data(_ text: String) -> Data { Data(text.utf8) }
        XCTAssertEqual(try RemoteFlags.token(inConfig: data(#"{"feature_flags":"a.b.c","x":1}"#)), "a.b.c")
        XCTAssertNil(try RemoteFlags.token(inConfig: data(#"{"x":1}"#)))
        XCTAssertNil(try RemoteFlags.token(inConfig: data(#"{"feature_flags":null}"#)))
        XCTAssertNil(try RemoteFlags.token(inConfig: data(#"{"feature_flags":5}"#)))
        XCTAssertThrowsError(try RemoteFlags.token(inConfig: data("[]")))
        XCTAssertThrowsError(try RemoteFlags.token(inConfig: data("мусор")))
        XCTAssertThrowsError(try RemoteFlags.token(inConfig: Data(repeating: 32, count: RemoteFlags.maxConfigBytes + 1)))
    }
}

// MARK: - живой класс: расписание, офлайн, ключи, сроки

/// Счётчик запросов и очередь ответов: `fetch` — `@Sendable`, поэтому состояние под замком.
private final class FetchScript: @unchecked Sendable {
    enum Reply {
        case token(String)
        case empty
        case fail
    }

    private let lock = NSLock()
    private var replies: [Reply] = []
    private var count = 0

    var calls: Int { lock.withLock { count } }

    func push(_ reply: Reply) { lock.withLock { replies.append(reply) } }

    func next() throws -> String? {
        let reply: Reply = lock.withLock {
            count += 1
            return replies.isEmpty ? .empty : replies.removeFirst()
        }
        switch reply {
        case .token(let token): return token
        case .empty: return nil
        case .fail: throw APIError(status: 500, code: "x", message: "сбой")
        }
    }
}

private final class ChangeFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var value = false
    var fired: Bool { lock.withLock { value } }
    func fire() { lock.withLock { value = true } }
}

@MainActor
private final class Clock {
    var ms = vectorsNow
    var offline = false
}

@MainActor
final class RemoteFlagsLiveTests: XCTestCase {
    private struct Rig {
        let flags: RemoteFlags
        let fetch: FetchScript
        let clock: Clock
        let signer: TestSigner
        let directory: URL
    }

    private func rig(keys: Bool = true, directory: URL? = nil, fetch: FetchScript = FetchScript(),
                    clock: Clock = Clock()) throws -> Rig {
        let signer = try TestSigner()
        let directory = directory ?? flagsTempDirectory()
        addTeardownBlock { try? FileManager.default.removeItem(at: directory) }
        let verifier = try keys ? signer.verifier : nil
        let flags = RemoteFlags(
            directory: directory, verifier: { verifier }, offline: { clock.offline }, now: { clock.ms },
            fetch: { try fetch.next() }
        )
        return Rig(flags: flags, fetch: fetch, clock: clock, signer: signer, directory: directory)
    }

    private func blendOff(revision: Int, until: Int? = nil, expires: Int? = nil, platforms: String = #"["android","ios","windows"]"#,
                          signer: TestSigner) throws -> String {
        try signer.token(revision: revision, issuedAt: vectorsNow - 1000, expiresAt: expires ?? vectorsNow + 3_600_000,
                         flags: TestSigner.blendFlag(until: until ?? vectorsNow + 3_000_000, platforms: platforms))
    }

    func testNothingIsOffWithoutDocument() throws {
        let r = try rig()
        XCTAssertFalse(r.flags.isOff(RemoteFlags.blend))
        XCTAssertNil(r.flags.document)
    }

    func testRefreshAcceptsDocumentAndTurnsBlendOff() async throws {
        let r = try rig()
        r.fetch.push(.token(try blendOff(revision: 5, signer: r.signer)))
        await r.flags.refresh()
        XCTAssertEqual(r.fetch.calls, 1)
        XCTAssertTrue(r.flags.isOff(RemoteFlags.blend))
        XCTAssertTrue(r.flags.isOff("blend", now: vectorsNow))
    }

    func testDocumentForOtherPlatformsDoesNotTouchIOS() async throws {
        let r = try rig()
        r.fetch.push(.token(try blendOff(revision: 5, platforms: #"["android","windows"]"#, signer: r.signer)))
        await r.flags.refresh()
        XCTAssertFalse(r.flags.isOff(RemoteFlags.blend))
        XCTAssertNotNil(r.flags.document)
    }

    func testIosOnlyDocument() async throws {
        let r = try rig()
        r.fetch.push(.token(try blendOff(revision: 5, platforms: #"["ios"]"#, signer: r.signer)))
        await r.flags.refresh()
        XCTAssertTrue(r.flags.isOff(RemoteFlags.blend))
    }

    func testUnknownFlagIsNotExposed() async throws {
        let r = try rig()
        r.fetch.push(.token(try r.signer.token(revision: 5, issuedAt: vectorsNow - 1, expiresAt: vectorsNow + 1000,
            flags: #"{"future_thing":{"platforms":["ios"],"until":\#(vectorsNow + 500)}}"#)))
        await r.flags.refresh()
        XCTAssertFalse(r.flags.isOff("future_thing"))
        XCTAssertFalse(r.flags.isOff(RemoteFlags.blend))
    }

    // MARK: срок и возврат функции

    func testUntilAndExpiryReturnTheFunction() async throws {
        let r = try rig()
        r.fetch.push(.token(try blendOff(revision: 5, until: vectorsNow + 1000, expires: vectorsNow + 5000, signer: r.signer)))
        await r.flags.refresh()
        XCTAssertTrue(r.flags.isOff("blend", now: vectorsNow))
        XCTAssertTrue(r.flags.isOff("blend", now: vectorsNow + 999))
        XCTAssertFalse(r.flags.isOff("blend", now: vectorsNow + 1000))
        XCTAssertFalse(r.flags.isOff("blend", now: vectorsNow + 4000))
        r.clock.ms = vectorsNow + 1000
        XCTAssertFalse(r.flags.isOff(RemoteFlags.blend))
    }

    func testDocumentExpiryReturnsTheFunctionEvenIfUntilIsLater() async throws {
        let r = try rig()
        r.fetch.push(.token(try blendOff(revision: 5, until: vectorsNow + 10_000, expires: vectorsNow + 2000, signer: r.signer)))
        await r.flags.refresh()
        XCTAssertTrue(r.flags.isOff("blend", now: vectorsNow + 1999))
        XCTAssertFalse(r.flags.isOff("blend", now: vectorsNow + 2000))
    }

    func testNewRevisionWithoutFlagReturnsTheFunction() async throws {
        let r = try rig()
        r.fetch.push(.token(try blendOff(revision: 5, signer: r.signer)))
        await r.flags.refresh()
        XCTAssertTrue(r.flags.isOff(RemoteFlags.blend))
        r.clock.ms += RemoteFlags.refreshEveryMs
        r.fetch.push(.token(try r.signer.token(revision: 6, issuedAt: vectorsNow, expiresAt: vectorsNow + 9_000_000, flags: "{}")))
        await r.flags.refresh()
        XCTAssertEqual(r.fetch.calls, 2)
        XCTAssertFalse(r.flags.isOff(RemoteFlags.blend))
        XCTAssertEqual(r.flags.document?.revision, 6)
    }

    func testTimerRefreshesObservableStateWhenUntilComes() async throws {
        let r = try rig()
        r.fetch.push(.token(try blendOff(revision: 5, until: vectorsNow + 80, signer: r.signer)))
        await r.flags.refresh()
        XCTAssertTrue(r.flags.isOff(RemoteFlags.blend))
        let changed = ChangeFlag()
        withObservationTracking { _ = r.flags.isOff(RemoteFlags.blend) } onChange: { changed.fire() }
        r.clock.ms = vectorsNow + 100
        try await Task.sleep(for: .milliseconds(400))
        XCTAssertTrue(changed.fired)
        XCTAssertFalse(r.flags.isOff(RemoteFlags.blend))
    }

    // MARK: ключи

    func testNoKeysMeansFlagsNeverWork() async throws {
        let signer = try TestSigner()
        let directory = flagsTempDirectory()
        // файл с валидным документом лежит, а ключей в сборке нет
        try RemoteFlagsFile(directory: directory).write(try blendOff(revision: 5, signer: signer))
        let r = try rig(keys: false, directory: directory)
        r.flags.load()
        r.fetch.push(.token(try blendOff(revision: 6, signer: signer)))
        await r.flags.refresh()
        r.flags.apply(try blendOff(revision: 7, signer: signer))
        XCTAssertNil(r.flags.document)
        XCTAssertFalse(r.flags.isOff(RemoteFlags.blend))
        XCTAssertEqual(r.fetch.calls, 0, "без ключей GET /config для флагов не уходит")
    }

    func testNoKeysMakesNoRequestsOnStart() async throws {
        let r = try rig(keys: false)
        r.fetch.push(.token(try blendOff(revision: 5, signer: r.signer)))
        r.flags.start()
        try await Task.sleep(for: .milliseconds(300))
        await r.flags.notifyOnline()
        r.flags.stop()
        XCTAssertEqual(r.fetch.calls, 0)
        XCTAssertNil(r.flags.document)
    }

    // MARK: хранение

    func testSavedDocumentWorksAfterRestartWithoutNetwork() async throws {
        let first = try rig()
        first.fetch.push(.token(try blendOff(revision: 5, signer: first.signer)))
        await first.flags.refresh()
        let second = try rig(directory: first.directory)
        second.flags.load()
        XCTAssertEqual(second.fetch.calls, 0)
        XCTAssertTrue(second.flags.isOff(RemoteFlags.blend))
        XCTAssertEqual(second.flags.document?.revision, 5)
    }

    func testCorruptedFileMeansNoDocumentAndOlderIsNeverAccepted() async throws {
        let r = try rig()
        r.flags.apply(try blendOff(revision: 9, signer: r.signer))
        XCTAssertTrue(r.flags.isOff(RemoteFlags.blend))
        try Data("мусор".utf8).write(to: RemoteFlagsFile(directory: r.directory).url)
        // младшая после порчи: не принимается, а старый документ из памяти не воскресает (файл — источник истины)
        r.flags.apply(try blendOff(revision: 8, signer: r.signer))
        XCTAssertNil(r.flags.document)
        XCTAssertFalse(r.flags.isOff(RemoteFlags.blend))
        // старшая — принимается
        r.flags.apply(try blendOff(revision: 10, signer: r.signer))
        XCTAssertEqual(r.flags.document?.revision, 10)
        XCTAssertTrue(r.flags.isOff(RemoteFlags.blend))
    }

    func testRestartAfterTokenCorruptionStillRejectsOlderRevision() async throws {
        let first = try rig()
        first.flags.apply(try blendOff(revision: 5, signer: first.signer))
        XCTAssertTrue(first.flags.isOff(RemoteFlags.blend))
        try Data("мусор".utf8).write(to: RemoteFlagsFile(directory: first.directory).url)
        // перезапуск: тот же каталог, новый экземпляр
        let second = try rig(directory: first.directory)
        second.flags.load()
        XCTAssertNil(second.flags.document)
        second.flags.apply(try blendOff(revision: 4, signer: second.signer))
        XCTAssertNil(second.flags.document)
        XCTAssertFalse(second.flags.isOff(RemoteFlags.blend))
        second.flags.apply(try blendOff(revision: 5, signer: second.signer))
        XCTAssertEqual(second.flags.document?.revision, 5)
        XCTAssertTrue(second.flags.isOff(RemoteFlags.blend))
    }

    func testCorruptedFileOnLaunchMeansNothingIsOff() throws {
        let signer = try TestSigner()
        let directory = flagsTempDirectory()
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        try Data("{}".utf8).write(to: RemoteFlagsFile(directory: directory).url)
        let r = try rig(directory: directory)
        r.flags.load()
        XCTAssertNil(r.flags.document)
        XCTAssertFalse(r.flags.isOff(RemoteFlags.blend))
        _ = signer
    }

    func testOlderRevisionKeepsCurrentDocument() async throws {
        let r = try rig()
        r.flags.apply(try blendOff(revision: 9, signer: r.signer))
        r.flags.apply(try blendOff(revision: 8, platforms: #"["windows"]"#, signer: r.signer))
        XCTAssertEqual(r.flags.document?.revision, 9)
        XCTAssertTrue(r.flags.isOff(RemoteFlags.blend))
    }

    func testBadTokenKeepsState() async throws {
        let r = try rig()
        r.flags.apply(try blendOff(revision: 9, signer: r.signer))
        let good = try blendOff(revision: 10, signer: r.signer)
        r.flags.apply(String(good.dropLast(4)) + "AAAA")
        r.flags.apply("мусор")
        r.flags.apply(try TestSigner(seed: 40).token(revision: 11))
        XCTAssertEqual(r.flags.document?.revision, 9)
    }

    // MARK: офлайн и расписание

    func testOfflineMakesNoRequests() async throws {
        let r = try rig()
        r.clock.offline = true
        r.fetch.push(.token(try blendOff(revision: 5, signer: r.signer)))
        await r.flags.refresh()
        await r.flags.notifyOnline()
        XCTAssertEqual(r.fetch.calls, 0)
        XCTAssertNil(r.flags.document)
    }

    func testStartOfflineMakesNoRequests() async throws {
        let r = try rig()
        r.clock.offline = true
        r.flags.start()
        try await Task.sleep(for: .milliseconds(300))
        r.flags.stop()
        XCTAssertEqual(r.fetch.calls, 0)
    }

    func testStartMakesOneRequestAtLaunchAndLoadsSavedDocument() async throws {
        let first = try rig()
        first.flags.apply(try blendOff(revision: 5, signer: first.signer))
        let r = try rig(directory: first.directory)
        r.fetch.push(.empty)
        r.flags.start()
        XCTAssertTrue(r.flags.isOff(RemoteFlags.blend), "сохранённый документ действует сразу, до ответа сети")
        for _ in 0 ..< 100 where r.fetch.calls == 0 { try await Task.sleep(for: .milliseconds(20)) }
        try await Task.sleep(for: .milliseconds(200))
        r.flags.stop()
        XCTAssertEqual(r.fetch.calls, 1)
    }

    func testRefreshIsLimitedToOncePerThirtyMinutes() async throws {
        let r = try rig()
        await r.flags.refresh()
        XCTAssertEqual(r.fetch.calls, 1)
        r.clock.ms += RemoteFlags.refreshEveryMs - 1
        await r.flags.refresh()
        XCTAssertEqual(r.fetch.calls, 1)
        r.clock.ms += 1
        await r.flags.refresh()
        XCTAssertEqual(r.fetch.calls, 2)
        r.clock.ms += 5 * 60_000
        await r.flags.refresh()
        XCTAssertEqual(r.fetch.calls, 2)
    }

    func testClockGoingBackDoesNotBlockRefresh() async throws {
        let r = try rig()
        await r.flags.refresh()
        r.clock.ms -= 60 * 60_000
        await r.flags.refresh()
        XCTAssertEqual(r.fetch.calls, 2)
    }

    func testReturningOnlineAsksWhenDue() async throws {
        let r = try rig()
        r.flags.start()
        try await Task.sleep(for: .milliseconds(200))
        XCTAssertEqual(r.fetch.calls, 1)
        // вышли из офлайна внутри окна — не спрашиваем, после окна — спрашиваем
        await r.flags.notifyOnline()
        XCTAssertEqual(r.fetch.calls, 1)
        r.clock.ms += RemoteFlags.refreshEveryMs
        await r.flags.notifyOnline()
        XCTAssertEqual(r.fetch.calls, 2)
        r.flags.stop()
    }

    func testFailureAndEmptyAnswerKeepTheState() async throws {
        let r = try rig()
        r.flags.apply(try blendOff(revision: 5, signer: r.signer))
        r.fetch.push(.fail)
        await r.flags.refresh()
        XCTAssertTrue(r.flags.isOff(RemoteFlags.blend))
        r.clock.ms += RemoteFlags.refreshEveryMs
        r.fetch.push(.empty)
        await r.flags.refresh()
        XCTAssertEqual(r.fetch.calls, 2)
        XCTAssertTrue(r.flags.isOff(RemoteFlags.blend))
        XCTAssertEqual(r.flags.document?.revision, 5)
    }

    func testAnswerArrivingAfterGoingOfflineIsIgnored() async throws {
        let signer = try TestSigner()
        let clock = Clock()
        let directory = flagsTempDirectory()
        addTeardownBlock { try? FileManager.default.removeItem(at: directory) }
        let verifier = try signer.verifier
        let token = try blendOff(revision: 5, signer: signer)
        let flags = RemoteFlags(directory: directory, verifier: { verifier }, offline: { clock.offline }, now: { clock.ms },
                                fetch: {
            await MainActor.run { clock.offline = true }
            return token
        })
        await flags.refresh()
        XCTAssertNil(flags.document)
        XCTAssertFalse(flags.isOff(RemoteFlags.blend))
    }

    func testUntilNextRefreshFollowsTheWindow() async throws {
        let r = try rig()
        XCTAssertEqual(r.flags.untilNextRefreshMs(), RemoteFlags.minWaitMs)
        await r.flags.refresh()
        XCTAssertEqual(r.flags.untilNextRefreshMs(), RemoteFlags.refreshEveryMs)
        r.clock.ms += 10 * 60_000
        XCTAssertEqual(r.flags.untilNextRefreshMs(), 20 * 60_000)
        r.clock.ms += 20 * 60_000
        XCTAssertEqual(r.flags.untilNextRefreshMs(), RemoteFlags.minWaitMs)
    }
}
