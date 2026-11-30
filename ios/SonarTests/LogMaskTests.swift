import XCTest
@testable import Sonar

/// Секреты в журнале iPhone закрываются так же, как на ПК (`crashlog.rs` `secrets_in_log_lines_are_masked`).
final class LogMaskTests: XCTestCase {
    func testSecretsMaskedLikePC() {
        let url = "error sending request for url (https://api-v2.soundcloud.com/tracks?ids=1&client_id=AbCdEf0123456789xyz&limit=5)"
        XCTAssertEqual(LogMask.mask(url), "error sending request for url (https://api-v2.soundcloud.com/tracks?ids=1&client_id=***&limit=5)")
        XCTAssertEqual(LogMask.mask("oauth_token=2-290000-11111-zzzzzzzz ок"), "oauth_token=*** ок")
        XCTAssertEqual(LogMask.mask("Authorization: OAuth y0_AgAAAAAbcdefgh123"), "Authorization: OAuth ***")
        XCTAssertEqual(LogMask.mask("токен y0_AgAAAAAbcdefgh123, дальше"), "токен y0_***, дальше")
        XCTAssertEqual(LogMask.mask("Bearer abcdefgh12345678"), "Bearer ***")
        for plain in ["OAuth вход не удался", "OAuth authorization failed", "token=None", "сеть: таймаут", ""] {
            XCTAssertEqual(LogMask.mask(plain), plain)
        }
    }

    func testLongLineStaysFast() {
        let long = String(repeating: "ответ сервера ", count: 8000) + "client_id=AbCdEf0123456789xyz"
        XCTAssertTrue(LogMask.mask(long).hasSuffix("client_id=***"))
    }
}
