import Foundation
import Security

// Зеркало Android: `android/app/src/main/java/com/folzy/sonar/core/storage/Secrets.kt` (Android Keystore + AES-GCM).

/// Секреты на устройстве: токены сервисов, пароль `.p12`. «Только это устройство» — не уходит в бэкап
/// iCloud и на другой телефон.
enum Keychain {
    static func data(service: String, account: String) -> Data? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var result: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess else { return nil }
        return result as? Data
    }

    /// false — только когда записи точно нет: сбой чтения и закрытое хранилище отсутствием не считаются.
    static func has(service: String, account: String) -> Bool {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        return SecItemCopyMatching(query as CFDictionary, nil) != errSecItemNotFound
    }

    static func string(service: String, account: String) -> String? {
        data(service: service, account: account).flatMap { String(data: $0, encoding: .utf8) }
    }

    /// nil — удалить.
    static func set(_ value: String?, service: String, account: String) {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
        SecItemDelete(query as CFDictionary)
        guard let value else { return }
        var item = query
        item[kSecValueData as String] = Data(value.utf8)
        item[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        SecItemAdd(item as CFDictionary, nil)
    }
}
