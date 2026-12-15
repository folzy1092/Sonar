import XCTest
import JavaScriptCore
@testable import Sonar

/// Скрипт, отключающий WebAuthn на странице входа Google: без синтаксических ошибок и с нужным поведением.
final class YouTubeLoginScriptTests: XCTestCase {
    private var errors: [String] = []

    private func makeContext() -> JSContext {
        errors = []
        let context = JSContext()!
        context.exceptionHandler = { [weak self] _, exception in
            self?.errors.append(exception?.toString() ?? "неизвестная ошибка")
        }
        context.evaluateScript("""
        var window = this;
        var navigator = { credentials: {
          get: function (o) { return Promise.resolve('orig'); },
          create: function (o) { return Promise.resolve('orig'); }
        } };
        window.PublicKeyCredential = function () {};
        """)
        context.evaluateScript(YouTubeLoginScript.noPasskeys)
        return context
    }

    func testScriptRunsWithoutErrors() {
        _ = makeContext()
        XCTAssertTrue(errors.isEmpty, "скрипт упал или с синтаксической ошибкой: \(errors)")
    }

    func testPublicKeyCredentialRemoved() {
        let context = makeContext()
        let type = context.evaluateScript("typeof window.PublicKeyCredential")?.toString()
        XCTAssertEqual(type, "undefined", "PublicKeyCredential должен быть удалён")
    }

    func testGetWithPublicKeyRejected() {
        let context = makeContext()
        context.evaluateScript("var rejName = null; navigator.credentials.get({publicKey: {}}).catch(function (e) { rejName = e.name; });")
        let name = context.evaluateScript("rejName")?.toString()
        XCTAssertEqual(name, "NotAllowedError", "get с publicKey должен отклоняться с NotAllowedError")
        XCTAssertTrue(errors.isEmpty, "лишние исключения: \(errors)")
    }

    func testCreateWithPublicKeyRejected() {
        let context = makeContext()
        context.evaluateScript("var rejName = null; navigator.credentials.create({publicKey: {}}).catch(function (e) { rejName = e.name; });")
        let name = context.evaluateScript("rejName")?.toString()
        XCTAssertEqual(name, "NotAllowedError", "create с publicKey должен отклоняться с NotAllowedError")
        XCTAssertTrue(errors.isEmpty, "лишние исключения: \(errors)")
    }

    func testGetWithoutPublicKeyPassesThrough() {
        let context = makeContext()
        context.evaluateScript("var result = null; navigator.credentials.get({password: true}).then(function (v) { result = v; });")
        let result = context.evaluateScript("result")?.toString()
        XCTAssertEqual(result, "orig", "get без publicKey должен уходить к оригинальной реализации")
    }

    func testCreateWithoutPublicKeyPassesThrough() {
        let context = makeContext()
        context.evaluateScript("var result = null; navigator.credentials.create({password: true}).then(function (v) { result = v; });")
        let result = context.evaluateScript("result")?.toString()
        XCTAssertEqual(result, "orig", "create без publicKey должен уходить к оригинальной реализации")
    }
}
