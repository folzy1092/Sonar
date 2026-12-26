import XCTest
@testable import Sonar

/// Какая ошибка обновления что показывает: «подпись не сошлась» — только про подпись и содержимое файла.
final class UpdateFailureTests: XCTestCase {
    func testFeedReplyIsClassifiedByStatusCode() {
        XCTAssertEqual(SignedFeedReply.classify(statusCode: 200), .decision)
        XCTAssertEqual(SignedFeedReply.classify(statusCode: 204), .noUpdate)
        XCTAssertEqual(SignedFeedReply.classify(statusCode: 404), .failure(.notFound))
    }

    func testOnlyNoResponseIsTransportAnd5xxPreservesStatus() {
        XCTAssertEqual(SignedFeedReply.classify(statusCode: nil), .failure(.network))
        XCTAssertEqual(SignedFeedReply.classify(statusCode: 0), .failure(.network))
        for code in [500, 502, 503, 504, 599] {
            XCTAssertEqual(SignedFeedReply.classify(statusCode: code), .failure(.serverStatus(code)), "\(code)")
        }
    }

    func testOtherStatusesAreReportedAsServerAnswer() {
        for code in [301, 400, 401, 403, 429] {
            XCTAssertEqual(SignedFeedReply.classify(statusCode: code), .failure(.serverStatus(code)), "\(code)")
        }
    }

    func testNoFailureOfTheFeedIsASignatureFailure() {
        for code in [nil, 0, 301, 401, 404, 500, 503] as [Int?] {
            XCTAssertNotEqual(SignedFeedReply.classify(statusCode: code), .failure(.badSignature), "\(String(describing: code))")
        }
    }

    func testBrokenSignatureAndContentStayBadSignature() {
        let broken: [SignedUpdateError] = [.invalidKeys, .invalidManifest, .invalidSignature, .invalidArtifact]
        for error in broken {
            XCTAssertEqual(SelfUpdateError.fromDecision(error, conflict: .replaced), .badSignature, "\(error)")
            XCTAssertEqual(SelfUpdateError.fromDecision(error, conflict: .badSignature), .badSignature, "\(error)")
        }
        let garbage = NSError(domain: NSCocoaErrorDomain, code: 3840)
        XCTAssertEqual(SelfUpdateError.fromDecision(garbage, conflict: .replaced), .badSignature)
    }

    func testNetworkErrorsAreNotSignatureFailures() {
        let codes: [URLError.Code] = [.timedOut, .notConnectedToInternet, .networkConnectionLost, .cannotFindHost]
        for code in codes {
            XCTAssertEqual(SelfUpdateError.fromDecision(URLError(code), conflict: .replaced), .network, "\(code)")
        }
        XCTAssertEqual(SelfUpdateError.fromDecision(SelfUpdateError.offline, conflict: .replaced), .offline)
        XCTAssertEqual(SelfUpdateError.fromDecision(SelfUpdateError.network, conflict: .badSignature), .network)
    }

    func testExpiredAndConflictingDecisionsAreNotSignatureFailures() {
        XCTAssertEqual(SelfUpdateError.fromDecision(SignedUpdateError.expired, conflict: .replaced), .expired)
        XCTAssertEqual(SelfUpdateError.fromDecision(SignedUpdateError.expired, conflict: .badSignature), .expired)
        for error in [SignedUpdateError.replay, .invalidContext] {
            XCTAssertEqual(SelfUpdateError.fromDecision(error, conflict: .replaced), .replaced, "\(error)")
            XCTAssertEqual(SelfUpdateError.fromDecision(error, conflict: .badSignature), .badSignature, "\(error)")
        }
    }

    func testCancellationStaysSilent() {
        XCTAssertEqual(SelfUpdateError.fromDecision(CancellationError(), conflict: .replaced), .cancelled)
    }

    func testOnlyNetworkAndOfflineAreQuietInBackground() {
        XCTAssertTrue(SelfUpdateError.network.isTransient)
        XCTAssertTrue(SelfUpdateError.offline.isTransient)
        XCTAssertTrue(SelfUpdateError.serverStatus(503).isTransient)
        let loud: [SelfUpdateError] = [.badSignature, .replaced, .expired, .notFound, .serverStatus(403)]
        for error in loud {
            XCTAssertFalse(error.isTransient, "\(error)")
        }
    }

    func testPreparedFileSurvivesOnlyNetworkOfflineAndExpiry() {
        let kept: [SelfUpdateError] = [.network, .offline, .expired, .serverStatus(503)]
        for error in kept {
            XCTAssertTrue(error.keepsPreparedFile, "\(error)")
        }
        let dropped: [SelfUpdateError] = [.badSignature, .replaced, .badArchive]
        for error in dropped {
            XCTAssertFalse(error.keepsPreparedFile, "\(error)")
        }
    }

    func testMessagesMatchWindowsAndAndroid() {
        XCTAssertEqual(SelfUpdateError.replaced.errorDescription, "Обновление отменено или заменено — проверь ещё раз")
        XCTAssertEqual(SelfUpdateError.expired.errorDescription, "Решение об обновлении устарело — проверь ещё раз")
        XCTAssertEqual(SelfUpdateError.notFound.errorDescription, "Объявленных сборок пока нет")
        XCTAssertEqual(SelfUpdateError.network.errorDescription, "Нет связи с сервером обновлений")
        XCTAssertEqual(SelfUpdateError.offline.errorDescription, "Офлайн-режим: проверка выключена")
        XCTAssertEqual(SelfUpdateError.badSignature.errorDescription, "Подпись обновления не сошлась — файл не установлен")
    }

    func testNewMessagesAreTranslatedForEveryLanguage() {
        let keys = [
            "Обновление отменено или заменено — проверь ещё раз",
            "Решение об обновлении устарело — проверь ещё раз",
            "Объявленных сборок пока нет",
            "Офлайн-режим: проверка выключена",
        ]
        for lang in [Lang.en, .uk, .es, .de, .pl] {
            for key in keys {
                XCTAssertNotNil(I18n.dictionaries[lang]?[key], "\(lang.rawValue): \(key)")
            }
        }
    }
}
