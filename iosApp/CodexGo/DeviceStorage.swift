import Foundation
import Security
import Shared

final class DeviceSessionStore: NSObject, SessionStore {
    func read() -> String? { UserDefaults.standard.string(forKey: "session.snapshot") }
    func write(value: String) { UserDefaults.standard.set(value, forKey: "session.snapshot") }
}

enum CredentialStore {
    static func read(endpoint: String) -> String {
        var query = base(endpoint)
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess,
              let data = result as? Data else { return "" }
        return String(data: data, encoding: .utf8) ?? ""
    }

    static func write(endpoint: String, token: String) throws {
        let query = base(endpoint)
        let data = Data(token.utf8)
        let update = [kSecValueData as String: data]
        var status = SecItemUpdate(query as CFDictionary, update as CFDictionary)
        if status == errSecItemNotFound {
            var item = query
            item[kSecValueData as String] = data
            item[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
            status = SecItemAdd(item as CFDictionary, nil)
        }
        guard status == errSecSuccess else { throw StorageError.keychain(status) }
    }

    static func remove(endpoint: String) { SecItemDelete(base(endpoint) as CFDictionary) }
    private static func base(_ endpoint: String) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: "dev.codexgo.token", kSecAttrAccount as String: endpoint]
    }
    enum StorageError: LocalizedError {
        case keychain(OSStatus)
        var errorDescription: String? { "Unable to save the bearer token in Keychain." }
    }
}
