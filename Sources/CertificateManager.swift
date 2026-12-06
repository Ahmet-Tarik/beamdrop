import Foundation
import Security
import Network
import CryptoKit

enum CertificateError: Error {
    case opensslFailed(String)
    case pkcs12ImportFailed(OSStatus)
    case identityMissing
}

final class CertificateManager {
    private let certsDir: URL
    private let p12Password = "beamdrop-local"

    var caCertURL: URL { certsDir.appendingPathComponent("ca.crt") }
    private var caKeyURL: URL { certsDir.appendingPathComponent("ca.key") }
    private var serverKeyURL: URL { certsDir.appendingPathComponent("server.key") }
    private var serverCSRURL: URL { certsDir.appendingPathComponent("server.csr") }
    private var serverCertURL: URL { certsDir.appendingPathComponent("server.crt") }
    private var serverP12URL: URL { certsDir.appendingPathComponent("server.p12") }
    private var extConfigURL: URL { certsDir.appendingPathComponent("ext.cnf") }
    private var lastIPURL: URL { certsDir.appendingPathComponent("last_ip.txt") }

    private static let currentCertVersion = "2"

    init(supportDirectory: URL) {
        self.certsDir = supportDirectory.appendingPathComponent("certs")
        try? FileManager.default.createDirectory(at: certsDir, withIntermediateDirectories: true)
    }

    /// SHA-256 of the CA certificate (DER), base64url. Native app pins this from the QR link (&ca=...).
    var caFingerprintBase64URL: String? {
        guard let pem = try? String(contentsOf: caCertURL, encoding: .utf8) else { return nil }
        let b64 = pem
            .components(separatedBy: "\n")
            .filter { !$0.hasPrefix("-----") }
            .joined()
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard let der = Data(base64Encoded: b64) else { return nil }
        return Data(SHA256.hash(data: der)).base64URLEncodedString()
    }

    func ensureTLSIdentity(currentIP: String?) throws -> sec_identity_t {
        let targetIP = currentIP ?? "127.0.0.1"
        let cachedIP = (try? String(contentsOf: lastIPURL, encoding: .utf8))?.trimmingCharacters(in: .whitespacesAndNewlines)

        // v2: certificates are signed with SHA-256. Older ones were SHA-1, which Android rejects.
        let versionURL = certsDir.appendingPathComponent("cert_version.txt")
        let certVersion = (try? String(contentsOf: versionURL, encoding: .utf8))?.trimmingCharacters(in: .whitespacesAndNewlines)
        if certVersion != Self.currentCertVersion {
            for url in [caCertURL, caKeyURL, serverP12URL, serverCertURL, lastIPURL] {
                try? FileManager.default.removeItem(at: url)
            }
        }

        let caExists = FileManager.default.fileExists(atPath: caCertURL.path) &&
                       FileManager.default.fileExists(atPath: caKeyURL.path) &&
                       !isCertificateExpiringSoon(caCertURL, withinDays: 60)
        var regeneratedCA = false
        if !caExists {
            try generateCA()
            try Self.currentCertVersion.write(to: versionURL, atomically: true, encoding: .utf8)
            regeneratedCA = true
        }

        let p12Exists = FileManager.default.fileExists(atPath: serverP12URL.path) &&
                        FileManager.default.fileExists(atPath: serverCertURL.path) &&
                        !isCertificateExpiringSoon(serverCertURL, withinDays: 30)
        if regeneratedCA || !p12Exists || cachedIP != targetIP {
            try generateServerCert(ip: targetIP)
            try targetIP.write(to: lastIPURL, atomically: true, encoding: .utf8)
        }

        return try loadSecIdentity()
    }

    /// Returns true if the PEM certificate is missing, unreadable, or expires within `withinDays`.
    private func isCertificateExpiringSoon(_ certURL: URL, withinDays: Int) -> Bool {
        guard FileManager.default.fileExists(atPath: certURL.path) else { return true }
        let proc = Process()
        proc.executableURL = URL(fileURLWithPath: "/usr/bin/openssl")
        proc.arguments = ["x509", "-checkend", String(withinDays * 86400), "-noout", "-in", certURL.path]
        proc.standardOutput = Pipe()
        proc.standardError = Pipe()
        do {
            try proc.run()
            proc.waitUntilExit()
            return proc.terminationStatus != 0
        } catch {
            return true
        }
    }

    private func generateCA() throws {
        try runOpenSSL(["ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", caKeyURL.path])
        try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: caKeyURL.path)

        let caExt = """
        basicConstraints=critical,CA:TRUE
        keyUsage=critical,keyCertSign,cRLSign
        subjectKeyIdentifier=hash
        """
        let caExtURL = certsDir.appendingPathComponent("ca_ext.cnf")
        try caExt.write(to: caExtURL, atomically: true, encoding: .utf8)

        let caCSRURL = certsDir.appendingPathComponent("ca.csr")
        try runOpenSSL(["req", "-new", "-sha256", "-key", caKeyURL.path, "-subj", "/CN=BeamDrop Local CA/O=BeamDrop", "-out", caCSRURL.path])
        try runOpenSSL(["x509", "-req", "-sha256", "-in", caCSRURL.path, "-signkey", caKeyURL.path, "-days", "3650", "-extfile", caExtURL.path, "-out", caCertURL.path])
    }

    private func generateServerCert(ip: String) throws {
        try runOpenSSL(["ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", serverKeyURL.path])
        try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: serverKeyURL.path)

        let host = NetworkHelper.localHostName
        var sanEntries = ["IP:127.0.0.1", "DNS:localhost", "DNS:\(host)"]
        if ip != "127.0.0.1" {
            sanEntries.insert("IP:\(ip)", at: 0)
        }
        let extContent = """
        basicConstraints=CA:FALSE
        keyUsage=critical,digitalSignature,keyEncipherment
        extendedKeyUsage=serverAuth
        subjectAltName=\(sanEntries.joined(separator: ","))
        """
        try extContent.write(to: extConfigURL, atomically: true, encoding: .utf8)

        try runOpenSSL(["req", "-new", "-sha256", "-key", serverKeyURL.path, "-subj", "/CN=\(ip)/O=BeamDrop", "-out", serverCSRURL.path])
        try runOpenSSL([
            "x509", "-req", "-sha256", "-in", serverCSRURL.path,
            "-CA", caCertURL.path, "-CAkey", caKeyURL.path, "-CAcreateserial",
            "-days", "825", "-extfile", extConfigURL.path,
            "-out", serverCertURL.path
        ])
        try runOpenSSL([
            "pkcs12", "-export",
            "-out", serverP12URL.path,
            "-inkey", serverKeyURL.path,
            "-in", serverCertURL.path,
            "-certfile", caCertURL.path,
            "-passout", "pass:\(p12Password)"
        ])
        try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: serverP12URL.path)
    }

    private func loadSecIdentity() throws -> sec_identity_t {
        let p12Data = try Data(contentsOf: serverP12URL)
        let options: [String: Any] = [kSecImportExportPassphrase as String: p12Password]
        var items: CFArray?
        let status = SecPKCS12Import(p12Data as CFData, options as CFDictionary, &items)
        guard status == errSecSuccess else {
            throw CertificateError.pkcs12ImportFailed(status)
        }
        guard let itemArray = items as? [[String: Any]] else {
            throw CertificateError.identityMissing
        }
        for item in itemArray {
            if let secIdentityRef = item[kSecImportItemIdentity as String] {
                let secIdentity = secIdentityRef as! SecIdentity
                if let identity = sec_identity_create(secIdentity) {
                    return identity
                }
            }
        }
        // Fallback: look up identity from imported cert chain if SecPKCS12Import returned cert-only dict
        for item in itemArray {
            if let chain = item[kSecImportItemCertChain as String] as? [SecCertificate], let leaf = chain.first {
                var secIdentity: SecIdentity?
                if SecIdentityCreateWithCertificate(nil, leaf, &secIdentity) == errSecSuccess,
                   let secId = secIdentity,
                   let identity = sec_identity_create(secId) {
                    return identity
                }
            }
        }
        throw CertificateError.identityMissing
    }

    private func runOpenSSL(_ arguments: [String]) throws {
        let proc = Process()
        proc.executableURL = URL(fileURLWithPath: "/usr/bin/openssl")
        proc.arguments = arguments
        let stderr = Pipe()
        proc.standardError = stderr
        proc.standardOutput = Pipe()
        try proc.run()
        proc.waitUntilExit()
        if proc.terminationStatus != 0 {
            let errData = stderr.fileHandleForReading.readDataToEndOfFile()
            let errStr = String(data: errData, encoding: .utf8) ?? "unknown error"
            throw CertificateError.opensslFailed(errStr)
        }
    }
}
