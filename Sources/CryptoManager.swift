import Foundation
import CryptoKit

enum BeamCryptoError: Error {
    case invalidKey
    case invalidCiphertext
    case encodingError
}

final class CryptoManager {
    private let keyURL: URL
    private let lock = NSLock()
    private var masterKey: SymmetricKey
    private var cachedAuthToken: String
    private var cachedFingerprint: String
    private var cachedKeyBase64URL: String

    static let chunkSize: Int = 4 * 1024 * 1024 // 4 MB chunks

    init(supportDirectory: URL) {
        self.keyURL = supportDirectory.appendingPathComponent("master.key")
        let key: SymmetricKey
        if let existing = Self.loadKey(from: keyURL) {
            key = existing
        } else {
            let newKey = SymmetricKey(size: .bits256)
            Self.saveKey(newKey, to: keyURL)
            key = newKey
        }
        self.masterKey = key
        let derived = Self.deriveMetadata(for: key)
        self.cachedAuthToken = derived.authToken
        self.cachedFingerprint = derived.fingerprint
        self.cachedKeyBase64URL = derived.keyBase64URL
    }

    func rotateKey() {
        let newKey = SymmetricKey(size: .bits256)
        let derived = Self.deriveMetadata(for: newKey)
        lock.lock()
        self.masterKey = newKey
        self.cachedAuthToken = derived.authToken
        self.cachedFingerprint = derived.fingerprint
        self.cachedKeyBase64URL = derived.keyBase64URL
        lock.unlock()
        Self.saveKey(newKey, to: keyURL)
    }

    var keyBase64URL: String {
        lock.lock()
        defer { lock.unlock() }
        return cachedKeyBase64URL
    }

    var fingerprint: String {
        lock.lock()
        defer { lock.unlock() }
        return cachedFingerprint
    }

    var authToken: String {
        lock.lock()
        defer { lock.unlock() }
        return cachedAuthToken
    }

    func verifyAuthToken(_ candidate: String?) -> Bool {
        guard let candidate = candidate, !candidate.isEmpty else { return false }
        let expected = Data(authToken.utf8)
        let given = Data(candidate.utf8)
        guard expected.count == given.count else { return false }
        var diff: UInt8 = 0
        for i in 0..<expected.count {
            diff |= expected[i] ^ given[i]
        }
        return diff == 0
    }

    func encrypt(_ plaintext: Data) throws -> Data {
        let key = currentKey()
        let sealed = try AES.GCM.seal(plaintext, using: key)
        guard let combined = sealed.combined else {
            throw BeamCryptoError.invalidCiphertext
        }
        return combined
    }

    /// Deterministic-nonce overload used by known-answer tests.
    func encrypt(_ plaintext: Data, nonce: AES.GCM.Nonce) throws -> Data {
        let key = currentKey()
        let sealed = try AES.GCM.seal(plaintext, using: key, nonce: nonce)
        guard let combined = sealed.combined else {
            throw BeamCryptoError.invalidCiphertext
        }
        return combined
    }

    func encryptString(_ text: String) throws -> String {
        let encrypted = try encrypt(Data(text.utf8))
        return encrypted.base64EncodedString()
    }

    func decrypt(_ combinedData: Data) throws -> Data {
        let key = currentKey()
        let box = try AES.GCM.SealedBox(combined: combinedData)
        return try AES.GCM.open(box, using: key)
    }

    func decryptString(base64: String) throws -> String {
        guard let data = Data(base64Encoded: base64) else {
            throw BeamCryptoError.invalidCiphertext
        }
        let plain = try decrypt(data)
        guard let str = String(data: plain, encoding: .utf8) else {
            throw BeamCryptoError.encodingError
        }
        return str
    }

    private func currentKey() -> SymmetricKey {
        lock.lock()
        defer { lock.unlock() }
        return masterKey
    }

    private static func deriveMetadata(for key: SymmetricKey) -> (authToken: String, fingerprint: String, keyBase64URL: String) {
        let keyB64 = key.withUnsafeBytes { bytes in
            Data(bytes).base64URLEncodedString()
        }
        let digest = key.withUnsafeBytes { bytes in
            SHA256.hash(data: Data(bytes))
        }
        let hex = digest.prefix(4).map { String(format: "%02X", $0) }.joined()
        let idx = hex.index(hex.startIndex, offsetBy: 4)
        let fp = "\(hex[..<idx])-\(hex[idx...])"

        let tag = HMAC<SHA256>.authenticationCode(
            for: Data("beamdrop-auth-v1".utf8),
            using: key
        )
        let token = Data(tag).base64URLEncodedString()
        return (token, fp, keyB64)
    }

    private static func loadKey(from url: URL) -> SymmetricKey? {
        guard let data = try? Data(contentsOf: url), data.count == 32 else {
            return nil
        }
        return SymmetricKey(data: data)
    }

    private static func saveKey(_ key: SymmetricKey, to url: URL) {
        let dir = url.deletingLastPathComponent()
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let data = key.withUnsafeBytes { Data($0) }
        try? data.write(to: url, options: .atomic)
        try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path)
    }
}

extension Data {
    func base64URLEncodedString() -> String {
        base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }
}
