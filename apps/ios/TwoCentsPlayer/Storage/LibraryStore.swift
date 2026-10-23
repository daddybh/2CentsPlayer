import Foundation
import PlayerCore
import Security

struct LibraryStore {
    let url: URL
    init(url: URL? = nil) {
        self.url = url ?? FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("2CentsPlayer/library-v1.json")
    }
    func load() throws -> LibrarySnapshot {
        guard FileManager.default.fileExists(atPath: url.path) else { return LibrarySnapshot() }
        let snapshot = try JSONDecoder().decode(LibrarySnapshot.self, from: Data(contentsOf: url))
        guard snapshot.version == 1 else { throw PlayerError.message("音乐库版本不受支持，原文件已保留") }
        return snapshot
    }
    func save(_ snapshot: LibrarySnapshot) throws {
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        var clean = snapshot
        clean.favorites = snapshot.favorites.map(\.withoutStream)
        clean.recent = Array(snapshot.recent.prefix(100)).map(\.withoutStream)
        clean.queue = snapshot.queue.forPersistence
        try JSONEncoder().encode(clean).write(to: url, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }
}

struct KeychainStore {
    let service: String
    init(service: String = "com.twocents.player.recommendations") { self.service = service }
    private var query: [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service, kSecAttrAccount as String: "api-key"]
    }
    func load() throws -> String {
        var query = query
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var item: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &item)
        if status == errSecItemNotFound { return "" }
        guard status == errSecSuccess, let data = item as? Data else { throw failure(status) }
        return String(decoding: data, as: UTF8.self)
    }
    func save(_ value: String) throws {
        if value.isEmpty {
            let status = SecItemDelete(query as CFDictionary)
            guard status == errSecSuccess || status == errSecItemNotFound else { throw failure(status) }
            return
        }
        let attributes: [String: Any] = [kSecValueData as String: Data(value.utf8),
                                        kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]
        var status = SecItemUpdate(query as CFDictionary, attributes as CFDictionary)
        if status == errSecItemNotFound { status = SecItemAdd(query.merging(attributes) { _, new in new } as CFDictionary, nil) }
        guard status == errSecSuccess else { throw failure(status) }
    }
    private func failure(_ code: OSStatus) -> PlayerError {
        if code == errSecMissingEntitlement { return .message("安全存储权限不可用，请重新安装正确签名的应用") }
        return .message("无法访问安全存储（\(code)），请解锁设备后重试")
    }
}
