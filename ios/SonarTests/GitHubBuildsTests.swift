import XCTest
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
@testable import Sonar

/// GitHub для тестов канала «Только мне»: ответы по полному адресу, запросы записываются, часы двигаются на запрос.
final class FakeGitHub: @unchecked Sendable {
    private let lock = NSLock()
    private var replies: [String: GitHubReply] = [:]
    private var recorded: [URLRequest] = []
    private var clock: Date
    private let step: TimeInterval

    init(start: Date = Date(timeIntervalSince1970: 1_800_000_000), step: TimeInterval = 0) {
        clock = start
        self.step = step
    }

    func on(_ url: String, _ reply: GitHubReply) {
        lock.lock()
        replies[url] = reply
        lock.unlock()
    }

    var requests: [URLRequest] {
        lock.lock()
        defer { lock.unlock() }
        return recorded
    }

    var now: Date {
        lock.lock()
        defer { lock.unlock() }
        return clock
    }

    func source(ciKeys: [String]? = nil) -> GitHubBuildSource {
        GitHubBuildSource(fetch: { [self] request in handle(request) }, now: { [self] in now }, ciKeys: ciKeys)
    }

    private func handle(_ request: URLRequest) -> GitHubReply {
        lock.lock()
        defer { lock.unlock() }
        recorded.append(request)
        clock = clock.addingTimeInterval(step)
        return replies[request.url?.absoluteString ?? ""] ?? GitHubReply(status: 404, data: Data(#"{"message":"Not Found"}"#.utf8))
    }

    static let releases = "https://api.github.com/repos/folzy1092/Sonar/releases?per_page=30"

    static func compare(_ commit: String) -> String {
        "https://api.github.com/repos/folzy1092/Sonar/compare/main...\(commit)?per_page=1"
    }

    static func signature(_ tag: String) -> String {
        "https://github.com/folzy1092/Sonar/releases/download/\(tag)/sonar-artifact.jws"
    }

    static func json(_ object: Any) -> Data {
        (try? JSONSerialization.data(withJSONObject: object)) ?? Data()
    }

    static func status(_ value: String) -> GitHubReply {
        GitHubReply(status: 200, data: json(["status": value]))
    }
}

final class GitHubBuildsTests: XCTestCase {
    /// Файл и подпись CI из общих векторов (`updates/signing-vectors.json`, ios-valid): 20 байт, ios-build-1461.
    static let vectorTag = "ios-build-1461"
    static let vectorSize = 20
    static let vectorSHA = "0cbfb7b97b4818e3cbfeed3b02bab511efcc29335bdfc540072e2770cfe1cc07"

    private struct VectorFile: Decodable {
        struct Vector: Decodable {
            let name: String
            let manifest: [String: String]
        }

        let keys: [String: [String: String]]
        let assets: [String: String]
        let cases: [Vector]
    }

    private func vectors() throws -> VectorFile {
        let path = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../updates/signing-vectors.json")
        return try JSONDecoder().decode(VectorFile.self, from: Data(contentsOf: path))
    }

    private func ciKeys() throws -> [String] {
        Array(try XCTUnwrap(vectors().keys["artifact"]).values)
    }

    private func ciToken() throws -> String {
        let ios = try XCTUnwrap(vectors().cases.first { $0.name == "ios-valid" })
        return try XCTUnwrap(ios.manifest["artifact"])
    }

    static func release(_ build: Int, commit: String = "c0ffee1", draft: Bool = false, state: String = "uploaded",
                        digest: String? = "sha256:\(vectorSHA)", size: Int = vectorSize, signature: Bool = false,
                        tag: String? = nil) -> [String: Any] {
        var ipa: [String: Any] = ["name": "Sonar.ipa", "size": size, "state": state]
        if let digest { ipa["digest"] = digest }
        var assets: [[String: Any]] = [ipa]
        if signature { assets.append(["name": "sonar-artifact.jws", "size": 400, "state": "uploaded"]) }
        return ["tag_name": tag ?? "ios-build-\(build)", "draft": draft, "target_commitish": commit,
                "name": "Sonar 1.2.\(build % 10) (\(build))", "body": "НОВОЕ: что-то", "assets": assets]
    }

    // MARK: - Выбор релиза

    func testCandidatesSkipDraftsForeignTagsMissingDigestAndUnfinishedUploads() throws {
        let data = FakeGitHub.json([
            Self.release(10),
            Self.release(14, draft: true),
            Self.release(13, state: "starter"),
            Self.release(12, digest: nil),
            Self.release(11, digest: "sha512:abc"),
            Self.release(0, tag: "ios-latest"),
            Self.release(0, tag: "windows-v1.2.3"),
            Self.release(15, size: 0),
            Self.release(9, commit: "../evil"),
            Self.release(16, digest: "sha256:\(Self.vectorSHA.uppercased())"),
        ])
        let candidates = try GitHubBuilds.candidates(fromReleases: data)
        XCTAssertEqual(candidates.map(\.build), [16, 10], "новые сверху, негодные пропущены")
        XCTAssertEqual(candidates.first?.sha256, Self.vectorSHA, "digest приводится к строчным")
        XCTAssertEqual(candidates.first?.size, Self.vectorSize)
        XCTAssertThrowsError(try GitHubBuilds.candidates(fromReleases: Data(#"{"message":"x"}"#.utf8))) { error in
            XCTAssertEqual(error as? GitHubBuilds.Failure, .unavailable)
        }
    }

    func testDigestAndTagParsing() {
        XCTAssertEqual(GitHubBuilds.build(fromTag: "ios-build-1461"), 1461)
        XCTAssertNil(GitHubBuilds.build(fromTag: "ios-build-"))
        XCTAssertNil(GitHubBuilds.build(fromTag: "ios-build-12a"))
        XCTAssertNil(GitHubBuilds.build(fromTag: "android-build-12"))
        XCTAssertNil(GitHubBuilds.sha256(fromDigest: nil))
        XCTAssertNil(GitHubBuilds.sha256(fromDigest: "sha256:1234"))
        XCTAssertEqual(GitHubBuilds.sha256(fromDigest: "SHA256:" + Self.vectorSHA), Self.vectorSHA)
    }

    func testNewestBuildOnMainIsChosen() async throws {
        let github = FakeGitHub()
        github.on(FakeGitHub.releases, GitHubReply(status: 200, data: FakeGitHub.json([
            Self.release(103, commit: "aaa"), Self.release(102, commit: "bbb"), Self.release(101, commit: "ccc"),
            Self.release(100, commit: "ddd"),
        ])))
        github.on(FakeGitHub.compare("aaa"), FakeGitHub.status("diverged"))
        github.on(FakeGitHub.compare("bbb"), FakeGitHub.status("behind"))
        let build = try await github.source().latest(installedBuild: 100)
        XCTAssertEqual(build?.build, 102, "сборка из другой ветки пропущена")
        XCTAssertEqual(build?.tag, "ios-build-102")
        XCTAssertEqual(build?.commit, "bbb")
        XCTAssertEqual(build?.downloadURL.absoluteString, "https://github.com/folzy1092/Sonar/releases/download/ios-build-102/Sonar.ipa")
        XCTAssertEqual(build?.sha256, Self.vectorSHA)
        XCTAssertEqual(build?.version, "1.2.2")
        XCTAssertEqual(build?.ciVerified, false, "без вшитых ключей подпись CI не требуется")
        let release = try UpdateRelease(github: XCTUnwrap(build))
        XCTAssertEqual(release.channel, "dev")
        XCTAssertEqual(release.github, build)
    }

    func testIdenticalCommitIsOnMain() throws {
        XCTAssertTrue(GitHubBuilds.branchAllows(FakeGitHub.json(["status": "identical"])))
        XCTAssertTrue(GitHubBuilds.branchAllows(FakeGitHub.json(["status": "behind"])))
        XCTAssertFalse(GitHubBuilds.branchAllows(FakeGitHub.json(["status": "ahead"])))
        XCTAssertFalse(GitHubBuilds.branchAllows(FakeGitHub.json(["status": "diverged"])))
        XCTAssertFalse(GitHubBuilds.branchAllows(Data("мусор".utf8)))
    }

    func testAtMostThreeBranchChecks() async throws {
        let github = FakeGitHub()
        let releases = (1 ... 6).map { Self.release(200 + $0, commit: "c\($0)") }
        github.on(FakeGitHub.releases, GitHubReply(status: 200, data: FakeGitHub.json(releases)))
        for index in 1 ... 6 { github.on(FakeGitHub.compare("c\(index)"), FakeGitHub.status("ahead")) }
        do {
            _ = try await github.source().latest(installedBuild: 200)
            XCTFail("ни одна сборка не из main")
        } catch {
            XCTAssertEqual(error as? GitHubBuilds.Failure, .noBuilds)
        }
        XCTAssertEqual(github.requests.filter { $0.url?.path.contains("/compare/") == true }.count, 3)
    }

    func testNothingNewerIsUpToDateAndNoIOSBuildsIsAnError() async throws {
        let github = FakeGitHub()
        github.on(FakeGitHub.releases, GitHubReply(status: 200, data: FakeGitHub.json([Self.release(50)])))
        let none = try await github.source().latest(installedBuild: 50)
        XCTAssertNil(none)
        XCTAssertEqual(github.requests.count, 1, "без кандидатов compare не спрашиваем")

        let empty = FakeGitHub()
        empty.on(FakeGitHub.releases, GitHubReply(status: 200, data: FakeGitHub.json([Self.release(0, tag: "windows-v1.0.0")])))
        do {
            _ = try await empty.source().latest(installedBuild: 50)
            XCTFail()
        } catch {
            XCTAssertEqual(error as? GitHubBuilds.Failure, .noBuilds)
        }
    }

    // MARK: - Запросы: только GitHub, анонимно

    func testDevPathTalksOnlyToGitHubAnonymously() async throws {
        let github = FakeGitHub()
        github.on(FakeGitHub.releases, GitHubReply(status: 200, data: FakeGitHub.json([Self.release(301, commit: "abc")])))
        github.on(FakeGitHub.compare("abc"), FakeGitHub.status("identical"))
        _ = try await github.source().latest(installedBuild: 300)
        XCTAssertEqual(github.requests.count, 2)
        for request in github.requests {
            let host = try XCTUnwrap(request.url?.host)
            XCTAssertTrue(["api.github.com", "github.com"].contains(host), host)
            XCTAssertFalse(request.url?.absoluteString.contains("try-sonar.ru") ?? true, "dev не ходит на сервер Sonar")
            XCTAssertEqual(request.url?.scheme, "https")
            XCTAssertNil(request.value(forHTTPHeaderField: "Authorization"), "без токенов")
            XCTAssertNil(request.value(forHTTPHeaderField: "Cookie"))
            XCTAssertFalse(request.httpShouldHandleCookies)
            XCTAssertEqual(request.value(forHTTPHeaderField: "User-Agent"), "Sonar-Updater")
            XCTAssertLessThanOrEqual(request.timeoutInterval, 15)
        }
        XCTAssertEqual(github.requests.first?.value(forHTTPHeaderField: "Accept"), "application/vnd.github+json")
        let configuration = GitHubBuilds.sessionConfiguration(timeout: 15)
        XCTAssertFalse(configuration.httpShouldSetCookies)
        XCTAssertNil(configuration.httpCookieStorage)
        XCTAssertNil(configuration.urlCredentialStorage)
        XCTAssertEqual(configuration.timeoutIntervalForRequest, 15)
    }

    func testRouting() {
        XCTAssertEqual(UpdateFeed.route(setting: "dev", allowed: ["dev", "beta", "release"]), .selected)
        XCTAssertEqual(UpdateFeed.signedURL(channel: "dev", lang: "ru", installed: 10).path,
                       "/api/updates/selected/ios/dev.json")
        XCTAssertEqual(UpdateFeed.signedURL(channel: "beta", lang: "ru", installed: 10).path,
                       "/api/updates/signed/ios/beta.json")
        XCTAssertEqual(UpdateFeed.route(setting: "dev", allowed: ["beta", "release"]), .beta, "dev без права — бета")
        XCTAssertEqual(UpdateFeed.route(setting: "dev", allowed: ["release"]), .release)
        XCTAssertEqual(UpdateFeed.route(setting: "beta", allowed: ["dev", "beta", "release"]), .beta)
        XCTAssertEqual(UpdateFeed.route(setting: "beta", allowed: ["release"]), .beta, "право на бету проверяется по свежему /me")
        XCTAssertEqual(UpdateFeed.route(setting: "stable", allowed: ["dev", "beta", "release"]), .release)
        XCTAssertEqual(UpdateFeed.route(setting: "мусор", allowed: ["dev"]), .release)
        XCTAssertEqual(UpdateFeed.betaAccess(channels: ["beta", "release"], serverReachable: true), .allowed)
        XCTAssertEqual(UpdateFeed.betaAccess(channels: ["release"], serverReachable: true), .denied)
        XCTAssertEqual(UpdateFeed.betaAccess(channels: nil, serverReachable: true), .denied)
        XCTAssertEqual(UpdateFeed.betaAccess(channels: ["dev", "beta", "release"], serverReachable: false), .serverDown,
                       "сервер не ответил — ошибка, а не тихий релиз")
        XCTAssertEqual(UpdateFeed.sourceLine(channel: "release"), "Релиз с сервера Sonar")
        XCTAssertEqual(UpdateFeed.sourceLine(channel: "beta"), "Бета-сборки владельца, нужен доступ и сервер Sonar")
        XCTAssertEqual(UpdateFeed.sourceLine(channel: "dev"), "Сборка, выбранная владельцем на сервере Sonar")
    }

    // MARK: - Редиректы

    func testRedirectAllowlist() {
        XCTAssertTrue(GitHubBuilds.allowsRedirect(to: URL(string: "https://objects.githubusercontent.com/x/y?sig=1")))
        XCTAssertTrue(GitHubBuilds.allowsRedirect(to: URL(string: "https://release-assets.githubusercontent.com/a")))
        XCTAssertTrue(GitHubBuilds.allowsRedirect(to: URL(string: "https://github.com/folzy1092/Sonar/releases/download/ios-build-1/Sonar.ipa")))
        XCTAssertFalse(GitHubBuilds.allowsRedirect(to: URL(string: "http://objects.githubusercontent.com/a")), "только HTTPS")
        XCTAssertFalse(GitHubBuilds.allowsRedirect(to: URL(string: "https://evil.example/a")))
        XCTAssertFalse(GitHubBuilds.allowsRedirect(to: URL(string: "https://objects.githubusercontent.com.evil.example/a")))
        XCTAssertFalse(GitHubBuilds.allowsRedirect(to: URL(string: "https://user:pass@github.com/a")))
        XCTAssertFalse(GitHubBuilds.allowsRedirect(to: URL(string: "https://github.com:8443/a")))
        XCTAssertFalse(GitHubBuilds.allowsRedirect(to: URL(string: "https://api.github.com/a")), "API — не для файлов")
        XCTAssertTrue(GitHubBuilds.allowsRedirect(to: URL(string: "https://api.github.com/a"), hosts: GitHubBuilds.apiHosts))
        XCTAssertFalse(GitHubBuilds.allowsRedirect(to: nil))
    }

    func testRedirectPolicyStripsCredentialsAndRefusesForeignHosts() throws {
        let policy = GitHubRedirectPolicy(hosts: GitHubBuilds.downloadHosts)
        let session = URLSession(configuration: .ephemeral)
        defer { session.invalidateAndCancel() }
        let origin = try XCTUnwrap(URL(string: "https://github.com/folzy1092/Sonar/releases/download/ios-build-1/Sonar.ipa"))
        let task = session.dataTask(with: origin)
        let response = try XCTUnwrap(HTTPURLResponse(url: origin, statusCode: 302, httpVersion: nil, headerFields: nil))
        final class Box: @unchecked Sendable { var request: URLRequest?; var called = false }

        var allowed = URLRequest(url: try XCTUnwrap(URL(string: "https://objects.githubusercontent.com/file")))
        allowed.setValue("Bearer x", forHTTPHeaderField: "Authorization")
        allowed.setValue("a=b", forHTTPHeaderField: "Cookie")
        let first = Box()
        policy.urlSession(session, task: task, willPerformHTTPRedirection: response, newRequest: allowed) { request in
            first.called = true
            first.request = request
        }
        XCTAssertTrue(first.called)
        XCTAssertEqual(first.request?.url?.host, "objects.githubusercontent.com")
        XCTAssertNil(first.request?.value(forHTTPHeaderField: "Authorization"))
        XCTAssertNil(first.request?.value(forHTTPHeaderField: "Cookie"))

        let second = Box()
        policy.urlSession(session, task: task, willPerformHTTPRedirection: response,
                          newRequest: URLRequest(url: try XCTUnwrap(URL(string: "https://evil.example/file")))) { request in
            second.called = true
            second.request = request
        }
        XCTAssertTrue(second.called)
        XCTAssertNil(second.request, "чужой хост — редирект отклонён")
    }

    // MARK: - Ошибки

    func testRateLimitMinutesFromReset() async throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let limited = GitHubReply(status: 403, headers: ["x-ratelimit-remaining": "0", "x-ratelimit-reset": "1800000601"])
        XCTAssertEqual(GitHubBuilds.failure(for: limited, now: now), .rateLimited(minutes: 11))
        let tooMany = GitHubReply(status: 429, headers: ["retry-after": "30"])
        XCTAssertEqual(GitHubBuilds.failure(for: tooMany, now: now), .rateLimited(minutes: 1))
        XCTAssertEqual(GitHubBuilds.failure(for: GitHubReply(status: 429), now: now), .rateLimited(minutes: nil))
        XCTAssertEqual(GitHubBuilds.failure(for: GitHubReply(status: 403, headers: ["x-ratelimit-remaining": "12"]), now: now),
                       .unavailable, "403 без исчерпанного лимита — не лимит")
        XCTAssertEqual(GitHubBuilds.failure(for: GitHubReply(status: 503), now: now), .unavailable)
        XCTAssertNil(GitHubBuilds.failure(for: GitHubReply(status: 200), now: now))

        let github = FakeGitHub(start: now)
        github.on(FakeGitHub.releases, limited)
        do {
            _ = try await github.source().latest(installedBuild: 1)
            XCTFail()
        } catch {
            XCTAssertEqual(error as? GitHubBuilds.Failure, .rateLimited(minutes: 11))
        }
        let failure = GitHubBuilds.Failure.rateLimited(minutes: 11)
        XCTAssertEqual(I18n.translate(failure.messageKey, lang: .en, params: failure.messageParams),
                       "GitHub rate-limited requests — try again in 11 min")
        XCTAssertTrue(failure.isTransient)
        XCTAssertFalse(GitHubBuilds.Failure.verification.isTransient)
    }

    func testTransportErrorsAreTyped() {
        XCTAssertEqual(GitHubBuilds.failure(transport: URLError(.timedOut)), .timeout)
        XCTAssertEqual(GitHubBuilds.failure(transport: URLError(.notConnectedToInternet)), .offline)
        XCTAssertEqual(GitHubBuilds.failure(transport: URLError(.cannotFindHost)), .unavailable)
        XCTAssertEqual(GitHubBuilds.failure(transport: GitHubBuilds.Failure.noBuilds), .noBuilds)
    }

    func testWholeCheckFitsBudget() async throws {
        // каждый запрос «идёт» 30 с: на третий запрос от 45 с не остаётся
        let github = FakeGitHub(step: 30)
        github.on(FakeGitHub.releases, GitHubReply(status: 200, data: FakeGitHub.json([
            Self.release(12, commit: "a"), Self.release(11, commit: "b"),
        ])))
        github.on(FakeGitHub.compare("a"), FakeGitHub.status("diverged"))
        github.on(FakeGitHub.compare("b"), FakeGitHub.status("identical"))
        do {
            _ = try await github.source().latest(installedBuild: 10)
            XCTFail("проверка дольше 45 с")
        } catch {
            XCTAssertEqual(error as? GitHubBuilds.Failure, .timeout)
        }
        XCTAssertEqual(github.requests.count, 2)
        XCTAssertLessThanOrEqual(github.requests[1].timeoutInterval, 15)
    }

    // MARK: - Подпись CI

    func testCISignatureRequiredWhenKeysAreEmbedded() async throws {
        let keys = try ciKeys()
        let token = try ciToken()
        let build = 1461

        // подпись есть и сходится
        let good = FakeGitHub()
        good.on(FakeGitHub.releases, GitHubReply(status: 200, data: FakeGitHub.json([Self.release(build, commit: "m1", signature: true)])))
        good.on(FakeGitHub.compare("m1"), FakeGitHub.status("identical"))
        good.on(FakeGitHub.signature(Self.vectorTag), GitHubReply(status: 200, data: Data((token + "\n").utf8)))
        let verified = try await good.source(ciKeys: keys).latest(installedBuild: 1460)
        XCTAssertEqual(verified?.ciVerified, true)

        // в релизе нет sonar-artifact.jws
        let missing = FakeGitHub()
        missing.on(FakeGitHub.releases, GitHubReply(status: 200, data: FakeGitHub.json([Self.release(build, commit: "m1")])))
        missing.on(FakeGitHub.compare("m1"), FakeGitHub.status("identical"))
        await assertFailure(.verification, missing.source(ciKeys: keys))

        // подпись про другой размер (в релизе файл другой длины)
        let otherSize = FakeGitHub()
        otherSize.on(FakeGitHub.releases, GitHubReply(status: 200, data: FakeGitHub.json([
            Self.release(build, commit: "m1", size: 21, signature: true),
        ])))
        otherSize.on(FakeGitHub.compare("m1"), FakeGitHub.status("identical"))
        otherSize.on(FakeGitHub.signature(Self.vectorTag), GitHubReply(status: 200, data: Data(token.utf8)))
        await assertFailure(.verification, otherSize.source(ciKeys: keys))

        // подпись испорчена
        let tampered = FakeGitHub()
        tampered.on(FakeGitHub.releases, GitHubReply(status: 200, data: FakeGitHub.json([Self.release(build, commit: "m1", signature: true)])))
        tampered.on(FakeGitHub.compare("m1"), FakeGitHub.status("identical"))
        tampered.on(FakeGitHub.signature(Self.vectorTag), GitHubReply(status: 200, data: Data((token.dropLast(4) + "AAAA").utf8)))
        await assertFailure(.verification, tampered.source(ciKeys: keys))

        // тот же файл под другим тегом
        XCTAssertThrowsError(try SignedUpdateVerifier.verifyCIArtifact(token, ciKeys: keys, platform: "ios", tag: "ios-build-1462",
                                                                       size: Self.vectorSize, sha256: Self.vectorSHA))
        XCTAssertNoThrow(try SignedUpdateVerifier.verifyCIArtifact(token, ciKeys: keys, platform: "ios", tag: Self.vectorTag,
                                                                   size: Self.vectorSize, sha256: Self.vectorSHA.uppercased()))
    }

    private func assertFailure(_ expected: GitHubBuilds.Failure, _ source: GitHubBuildSource,
                               file: StaticString = #filePath, line: UInt = #line) async {
        do {
            _ = try await source.latest(installedBuild: 1460)
            XCTFail("ожидалась ошибка \(expected)", file: file, line: line)
        } catch {
            XCTAssertEqual(error as? GitHubBuilds.Failure, expected, file: file, line: line)
        }
    }

    // MARK: - Файл

    func testDownloadedFileIsCheckedAgainstDigest() throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("gh-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let bytes = try XCTUnwrap(SignedUpdateVerifier.decodeBase64URL(try vectors().assets["ios"] ?? ""))
        let file = directory.appendingPathComponent("download.ipa")
        try bytes.write(to: file)
        let url = try XCTUnwrap(URL(string: "https://github.com/folzy1092/Sonar/releases/download/ios-build-1461/Sonar.ipa"))
        let build = GitHubBuild(tag: Self.vectorTag, build: 1461, commit: "m1", size: Self.vectorSize, sha256: Self.vectorSHA,
                                downloadURL: url, pageURL: url, version: nil, title: nil, notes: "", ciVerified: false)
        XCTAssertNoThrow(try build.verifyIPA(at: file))
        try (bytes + Data([0])).write(to: file)
        XCTAssertThrowsError(try build.verifyIPA(at: file), "лишний байт")
        var changed = bytes
        changed[0] ^= 1
        try changed.write(to: file)
        XCTAssertThrowsError(try build.verifyIPA(at: file), "другой SHA-256")
    }

    // MARK: - Строки

    func testNewUpdateStringsAreTranslated() {
        var keys: [String] = [
            UpdateFeed.sourceLine(channel: "release"), UpdateFeed.sourceLine(channel: "beta"), UpdateFeed.sourceLine(channel: "dev"),
            UpdateBetaAccess.deniedMessage, UpdateBetaAccess.serverDownMessage, "Проверен канал «Для всех»",
        ]
        let failures: [GitHubBuilds.Failure] = [.offline, .unavailable, .rateLimited(minutes: nil), .rateLimited(minutes: 3),
                                                 .noBuilds, .verification, .timeout]
        keys += failures.map(\.messageKey)
        let preflight: [SigningPreflight.Failure] = [.noProfile, .profileExpired(Date()), .certificateExpired(Date()),
                                                     .bundleIdMismatch(installed: "a", pattern: "b"), .noInstalledBundleId,
                                                     .entitlementsMismatch, .pair("x")]
        keys += preflight.map(\.messageKey)
        let signed: [SignedBundleCheck.Failure] = [.bundleId("A.app"), .profile("A.app"), .unsigned("A.app")]
        keys += signed.map(\.messageKey)
        for lang in [Lang.en, .uk, .es, .de, .pl] {
            for key in keys {
                XCTAssertNotNil(I18n.dictionaries[lang]?[key], "\(lang.rawValue): \(key)")
            }
        }
    }
}
