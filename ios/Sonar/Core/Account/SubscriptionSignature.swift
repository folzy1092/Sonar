import CryptoKit
import Foundation
import os

/// Подпись блока `subscription` из `GET /me` (`server/sonar/subsign.py`, `docs/API.md` §1): Ed25519 над строкой
/// `sonar-sub1|<id>|<deep>|<plan>|<until>|<via>|<limits>|<dev>|<iat>`. Открытый ключ — вшит ниже (`GET /api/sub-key`).
/// **Строку и проверку менять во всех клиентах сразу** (ПК `subscription-signature.ts`, Android `SubscriptionSignature.kt`).
enum SubscriptionSignature {
    /// Открытый ключ сервера, base64url, 32 байта.
    static let publicKey = "RVmRbG_wvSS8GGvT10yveMW4EbXdYDZQE0xmj5BHtKI"

    static func message(userID: String, sub: SonarDeep.ServerSubscription) -> Data {
        func flag(_ value: Bool?) -> String { value == true ? "1" : "0" }
        let parts = [
            "sonar-sub1", userID, flag(sub.deep), sub.plan ?? "", sub.until.map(String.init) ?? "", sub.via ?? "",
            flag(sub.limits), flag(sub.dev), sub.iat.map(String.init) ?? "",
        ]
        return Data(parts.joined(separator: "|").utf8)
    }

    static func data(base64url text: String) -> Data? {
        var s = text.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        s += String(repeating: "=", count: (4 - s.count % 4) % 4)
        return Data(base64Encoded: s)
    }

    /// Последняя проверка: `SonarDeep.mine()` зовут часто (плеер, экраны), а подписанный блок меняется редко.
    private static let last = OSAllocatedUnfairLock<(input: Data, ok: Bool)?>(initialState: nil)

    /// Подпись верна: подписано сервером для этого человека, ни одно поле не менялось.
    static func isValid(userID: String, sub: SonarDeep.ServerSubscription, key: String = publicKey) -> Bool {
        guard sub.iat != nil, let sig = sub.sig.flatMap(data(base64url:)), let raw = data(base64url: key),
              let pub = try? Curve25519.Signing.PublicKey(rawRepresentation: raw) else { return false }
        let text = message(userID: userID, sub: sub)
        let input = text + sig + raw
        if let hit = last.withLock({ $0 }), hit.input == input { return hit.ok }
        let ok = pub.isValidSignature(sig, for: text)
        last.withLock { $0 = (input, ok) }
        return ok
    }
}

extension SonarDeep {
    /// Подписка для решений приложения: с верной подписью — как пришла; нет подписи, чужая или правленая — «Deep нет,
    /// пределы включены». Нет подписки при вошедшем аккаунте — то же самое. Нет аккаунта — nil (бесплатный, пределов нет).
    static func verified(_ server: ServerSubscription?, userID: String?, key: String = SubscriptionSignature.publicKey) -> ServerSubscription? {
        guard let userID else { return nil }
        if let server, SubscriptionSignature.isValid(userID: userID, sub: server, key: key) { return server }
        return ServerSubscription(deep: false, plan: nil, until: nil, via: nil, limits: true)
    }
}
