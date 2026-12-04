import Foundation
import CryptoKit

enum BeamCryptoError: Error {
    case invalidKey
    case invalidCiphertext
    case encodingError
}

final class CryptoManager {
    private let keyURL: URL
    private(set) var masterKey: SymmetricKey

    static let chunkSize: Int = 4 * 1024 * 1024 // 4 MB chunks

    init(supportDirectory: URL) {
        self.keyURL = supportDirectory.appendingPathComponent("master.key")
        if let existing = Self.loadKey(from: keyURL) {
            self.masterKey = existing
        } else {
            let newKey = SymmetricKey(size: .bits256)
            self.masterKey = newKey
            Self.saveKey(newKey, to: keyURL)
        }
    }

    func rotateKey() {
        let newKey = SymmetricKey(size: .bits256)
        self.masterKey = newKey
        Self.saveKey(newKey, to: keyURL)
    }

    var keyBase64URL: String {
        masterKey.withUnsafeBytes { bytes in
            Data(bytes).base64URLEncodedString()
        }
    }

    var fingerprint: String {
        let digest = masterKey.withUnsafeBytes { bytes in
            SHA256.hash(data: Data(bytes))
        }
        let hex = digest.prefix(4).map { String(format: "%02X", $0) }.joined()
        let idx = hex.index(hex.startIndex, offsetBy: 4)
        return "\(hex[..<idx])-\(hex[idx...])"
    }

    var authToken: String {
        let tag = HMAC<SHA256>.authenticationCode(
            for: Data("beamdrop-auth-v1".utf8),
            using: masterKey
        )
        return Data(tag).base64URLEncodedString()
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
        let sealed = try AES.GCM.seal(plaintext, using: masterKey)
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
        let box = try AES.GCM.SealedBox(combined: combinedData)
        return try AES.GCM.open(box, using: masterKey)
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
