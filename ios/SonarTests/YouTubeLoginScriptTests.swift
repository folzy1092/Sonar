import XCTest
import JavaScriptCore
@testable import Sonar

/// Скрипт, отключающий WebAuthn на странице входа Google: без синтаксических ошибок и с нужным поведением — и на
/// прототипе `CredentialsContainer` (как в WebKit), и на самом `navigator.credentials`, и с настоящим `DOMException`.
final class YouTubeLoginScriptTests: XCTestCase {
    private var errors: [String] = []

    /// Как в WebKit: методы на прототипе `CredentialsContainer`, `this` проверяется (иначе «Illegal invocation»).
    private static let prototypePage = """
    var window = this;
    function CredentialsContainer() {}
    CredentialsContainer.prototype.get = function (o) {
      if (!(this instanceof CredentialsContainer)) throw new TypeError('Illegal invocation');
      return Promise.resolve('orig');
    };
    CredentialsContainer.prototype.create = function (o) {
      if (!(this instanceof CredentialsContainer)) throw new TypeError('Illegal invocation');
      return Promise.resolve('orig');
    };
    var navigator = { credentials: new CredentialsContainer() };
    window.PublicKeyCredential = function () {};
    """

    /// Без `CredentialsContainer`: методы прямо на `navigator.credentials`.
    private static let instancePage = """
    var window = this;
    var navigator = { credentials: {
      get: function (o) { if (this !== navigator.credentials) throw new TypeError('Illegal invocation'); return Promise.resolve('orig'); },
      create: function (o) { if (this !== navigator.credentials) throw new TypeError('Illegal invocation'); return Promise.resolve('orig'); }
    } };
    window.PublicKeyCredential = function () {};
    """

    /// Настоящий `DOMException`, как в браузере (в JavaScriptCore его нет).
    private static let domException = "function DOMException(message, name) { this.message = message; this.name = name; }"

    private func makeContext(_ page: String, prelude: String = "") -> JSContext {
        errors = []
        let context = JSContext()!
        context.exceptionHandler = { [weak self] _, exception in
            self?.errors.append(exception?.toString() ?? "неизвестная ошибка")
        }
        context.evaluateScript(prelude + "\n" + page)
        context.evaluateScript(YouTubeLoginScript.noPasskeys)
        return context
    }

    /// Имя ошибки, с которой отклонился вызов, и был ли это настоящий `DOMException`. Микрозадачи JavaScriptCore
    /// выполняет при выходе из `evaluateScript`, поэтому читаем вторым вызовом.
    private func rejection(_ context: JSContext, _ call: String) -> (name: String?, isDOM: String?) {
        context.evaluateScript("""
        var rejName = null; var rejDOM = null;
        \(call).catch(function (e) { rejName = e.name; rejDOM = (typeof DOMException === 'function' && e instanceof DOMException); });
        """)
        return (context.evaluateScript("rejName")?.toString(), context.evaluateScript("String(rejDOM)")?.toString())
    }

    /// Чем разрешился вызов (оригинал отвечает «orig»).
    private func resolved(_ context: JSContext, _ call: String) -> String? {
        context.evaluateScript("var result = null; \(call).then(function (v) { result = v; });")
        return context.evaluateScript("result")?.toString()
    }

    func testScriptRunsWithoutErrors() {
        for page in [Self.prototypePage, Self.instancePage] {
            _ = makeContext(page)
            XCTAssertTrue(errors.isEmpty, "скрипт упал или с синтаксической ошибкой: \(errors)")
        }
    }

    func testPublicKeyCredentialRemoved() {
        let context = makeContext(Self.prototypePage)
        XCTAssertEqual(context.evaluateScript("typeof window.PublicKeyCredential")?.toString(), "undefined",
                       "PublicKeyCredential должен быть удалён")
    }

    func testPublicKeyRequestsRejectedOnPrototype() {
        let context = makeContext(Self.prototypePage)
        XCTAssertEqual(rejection(context, "navigator.credentials.get({publicKey: {}})").name, "NotAllowedError",
                       "get с publicKey должен отклоняться с NotAllowedError")
        XCTAssertEqual(rejection(context, "navigator.credentials.create({publicKey: {}})").name, "NotAllowedError",
                       "create с publicKey должен отклоняться с NotAllowedError")
        XCTAssertEqual(rejection(context, "navigator.credentials.get({publicKey: {}, mediation: 'conditional'})").name, "NotAllowedError",
                       "условный запрос ключа доступа (автозаполнение) тоже отклоняется")
        XCTAssertTrue(errors.isEmpty, "лишние исключения: \(errors)")
    }

    func testCallThroughPrototypeIsRejectedToo() {
        let context = makeContext(Self.prototypePage)
        XCTAssertEqual(rejection(context, "CredentialsContainer.prototype.get.call(navigator.credentials, {publicKey: {}})").name,
                       "NotAllowedError", "обход через прототип и .call не должен проходить")
    }

    func testOrdinaryRequestsPassThroughOnPrototype() {
        let context = makeContext(Self.prototypePage)
        XCTAssertEqual(resolved(context, "navigator.credentials.get({password: true})"), "orig", "get без publicKey — к оригиналу")
        XCTAssertEqual(resolved(context, "navigator.credentials.create({password: true})"), "orig", "create без publicKey — к оригиналу")
        XCTAssertEqual(resolved(context, "navigator.credentials.get()"), "orig", "get без аргументов — к оригиналу")
        XCTAssertTrue(errors.isEmpty, "this потерян или другая ошибка: \(errors)")
    }

    func testWorksOnInstanceWithoutCredentialsContainer() {
        let context = makeContext(Self.instancePage)
        XCTAssertEqual(rejection(context, "navigator.credentials.get({publicKey: {}})").name, "NotAllowedError")
        XCTAssertEqual(rejection(context, "navigator.credentials.create({publicKey: {}})").name, "NotAllowedError")
        XCTAssertEqual(resolved(context, "navigator.credentials.get({password: true})"), "orig")
        XCTAssertEqual(resolved(context, "navigator.credentials.create({password: true})"), "orig")
        XCTAssertTrue(errors.isEmpty, "this потерян или другая ошибка: \(errors)")
    }

    func testRealDOMExceptionIsUsedWhenAvailable() {
        let context = makeContext(Self.prototypePage, prelude: Self.domException)
        let result = rejection(context, "navigator.credentials.get({publicKey: {}})")
        XCTAssertEqual(result.name, "NotAllowedError")
        XCTAssertEqual(result.isDOM, "true", "в браузере отказ должен быть настоящим DOMException")
    }
}
