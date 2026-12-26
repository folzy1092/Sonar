import XCTest
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
@testable import Sonar

/// Настройки → аккаунт Sonar → вход: проверяем через тот же метод, что вызывает AccountStore.
final class ServerConnectionTests: XCTestCase {
    private func login(_ fetch: @escaping APIClient.Fetch) async throws {
        let api = AccountAPI(client: APIClient(base: URL(string: "https://example.invalid/api")!) { request in
            XCTAssertEqual(request.httpMethod, "POST")
            XCTAssertEqual(request.url?.path, "/api/auth/login")
            return try await fetch(request)
        })
        _ = try await api.login(login: "tester", password: "example-only",
                                device: DeviceDescriptor(id: "sample", name: "test", platform: .ios, os: "test", appVersion: "0"))
    }

    private let route = "Не удалось связаться с сервером Sonar. Проверь подключение к интернету."
    private let internet = "Нет доступа к интернету. Проверь Wi-Fi или мобильные данные."
    private let server = "Сервер Sonar ответил с ошибкой. Попробуй позже."

    func testLoginTransportMessagesWithoutStatusOrLogout() async {
        let cases: [(URLError.Code, String)] = [
            (.cannotFindHost, route), (.cannotConnectToHost, route), (.dnsLookupFailed, route),
            (.networkConnectionLost, route), (.timedOut, route), (.notConnectedToInternet, internet),
            (.dataNotAllowed, internet), (.internationalRoamingOff, internet),
            (.serverCertificateUntrusted, "Нет связи с сервером Sonar")
        ]
        for (code, expected) in cases {
            do {
                try await login { _ in throw URLError(code) }
                XCTFail("expected network error")
            } catch let error as APIError {
                XCTAssertEqual(error.message, expected)
                XCTAssertEqual(error.status, 0)
                XCTAssertEqual(error.code, "network", "existing retry policy is unchanged")
                XCTAssertFalse(error.endsSession)
            } catch { XCTFail("\(error)") }
        }
    }

    func testLoginHTTPIsNotRouteFailure() async {
        let cases = [
            (502, "<html>gateway</html>", server),
            (503, #"{"error":{"code":"registration_closed","message":"Регистрация закрыта"}}"#, "Регистрация закрыта"),
            (401, #"{"error":{"code":"bad_credentials","message":"Неверный пароль"}}"#, "Неверный пароль"),
            (429, "", "Слишком много попыток, попробуй позже")
        ]
        for (status, body, expected) in cases {
            do {
                try await login { _ in (Data(body.utf8), status) }
                XCTFail("expected HTTP error")
            } catch let error as APIError {
                XCTAssertEqual(error.status, status)
                XCTAssertEqual(error.message, expected)
                XCTAssertEqual(error.endsSession, status == 401)
            } catch { XCTFail("\(error)") }
        }
    }

    func testCancellationIsNotARouteFailure() async {
        do {
            try await login { _ in throw URLError(.cancelled) }
            XCTFail("expected cancellation")
        } catch is CancellationError {} catch { XCTFail("\(error)") }
    }

    func testHealthProbeDoesNotSendAccountToken() async throws {
        let api = APIClient(base: URL(string: "https://example.invalid/api")!, token: "fixture") { req in
            XCTAssertEqual(req.httpMethod, "GET")
            XCTAssertEqual(req.url?.path, "/api/health")
            XCTAssertNil(req.value(forHTTPHeaderField: "Authorization"))
            return (Data("{}".utf8), 200)
        }
        try await api.checkHealth()
    }
}
