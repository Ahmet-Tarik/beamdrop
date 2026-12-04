import Foundation
import CryptoKit

final class MockDelegate: HTTPServerDelegate {
    var receivedClipboard: String?
    var receivedFileURL: URL?
    var receivedFilename: String?
    var offers: [OutgoingFileOffer] = []
    var clipboardEvent: (id: String, encText: String, timestamp: TimeInterval)?
    let webDir: URL
    let onClipboard: (String) -> Void
    let onFile: (URL, String) -> Void

    init(webDir: URL, onClipboard: @escaping (String) -> Void, onFile: @escaping (URL, String) -> Void) {
        self.webDir = webDir
        self.onClipboard = onClipboard
        self.onFile = onFile
    }

    func serverDidUpdateClientCount(_ count: Int) {}
    func serverDidReceiveClipboard(text: String) {
        receivedClipboard = text
        onClipboard(text)
    }
    func serverDidReceiveFile(at url: URL, filename: String, size: Int64, mimeType: String) {
        receivedFileURL = url
        receivedFilename = filename
        onFile(url, filename)
    }
    func serverOutgoingOffers() -> [OutgoingFileOffer] { offers }
    func serverLatestClipboardEvent() -> (id: String, encText: String, timestamp: TimeInterval)? { clipboardEvent }
    func serverWebAsset(named name: String) -> (data: Data, contentType: String)? {
        let u = webDir.appendingPathComponent(name)
        guard let d = try? Data(contentsOf: u) else { return nil }
        return (d, name.hasSuffix(".html") ? "text/html" : "application/octet-stream")
    }
}

final class InsecureLocalTrustDelegate: NSObject, URLSessionDelegate {
    func urlSession(_ session: URLSession, didReceive challenge: URLAuthenticationChallenge,
                    completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        if let trust = challenge.protectionSpace.serverTrust {
            completionHandler(.useCredential, URLCredential(trust: trust))
        } else {
            completionHandler(.performDefaultHandling, nil)
        }
    }
}

@main
struct SmokeTest {
    static func assertTrue(_ cond: Bool, _ msg: String) {
        if !cond {
            fputs("ASSERTION FAILED: \(msg)\n", stderr)
            exit(1)
        }
    }

    static func main() throws {
        DispatchQueue.global(qos: .userInitiated).async {
            do {
                try runAllTests()
                exit(0)
            } catch {
                fputs("TEST ERROR: \(error)\n", stderr)
                exit(1)
            }
        }
        RunLoop.main.run()
    }

    static func runAllTests() throws {
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("BeamDropTest_\(UUID().uuidString)")
        let support = tmp.appendingPathComponent("support")
        let downloads = tmp.appendingPathComponent("downloads")
        let webDir = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .appendingPathComponent("Resources/web", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: tmp) }

        // 1. CryptoManager tests
        let crypto = CryptoManager(supportDirectory: support)
        assertTrue(crypto.keyBase64URL.count >= 42, "Key base64url length")
        let sampleText = "Merhaba Samsung! 🔐 Türkçe karakterler: ğüşıöç"
        let encStr = try crypto.encryptString(sampleText)
        let decStr = try crypto.decryptString(base64: encStr)
        assertTrue(decStr == sampleText, "String E2EE roundtrip")

        let token = crypto.authToken
        assertTrue(crypto.verifyAuthToken(token), "Valid auth token")
        assertTrue(!crypto.verifyAuthToken("wrong-token"), "Invalid auth token rejected")

        // Reload persistence check
        let crypto2 = CryptoManager(supportDirectory: support)
        assertTrue(crypto2.fingerprint == crypto.fingerprint, "Key persisted across reload")
        assertTrue(try crypto2.decryptString(base64: encStr) == sampleText, "Persisted key decrypts")
        print("[OK] CryptoManager tests passed (Fingerprint: \(crypto.fingerprint))")

        // 2. CertificateManager + HTTPServer TLS tests
        let certManager = CertificateManager(supportDirectory: support)
        let server = HTTPServer(crypto: crypto, certManager: certManager, downloadsDir: downloads)

        let clipSem = DispatchSemaphore(value: 0)
        let fileSem = DispatchSemaphore(value: 0)
        let delegate = MockDelegate(
            webDir: webDir,
            onClipboard: { _ in clipSem.signal() },
            onFile: { _, _ in fileSem.signal() }
        )

        // Prepare outgoing file offer for download test
        let outgoingPayload = Data((0..<(512 * 1024)).map { UInt8($0 % 251) })
        let outgoingURL = tmp.appendingPathComponent("outgoing_sample.bin")
        try FileManager.default.createDirectory(at: tmp, withIntermediateDirectories: true)
        try outgoingPayload.write(to: outgoingURL)
        delegate.offers = [
            OutgoingFileOffer(
                id: "offer-1",
                fileURL: outgoingURL,
                filename: "outgoing_sample.bin",
                mimeType: "application/octet-stream",
                fileSize: Int64(outgoingPayload.count),
                totalChunks: 1,
                createdAt: Date(),
                isTempArchive: false
            )
        ]
        server.delegate = delegate

        let startSem = DispatchSemaphore(value: 0)
        var boundPort: UInt16 = 0
        var startError: Error?
        server.start(preferredPort: 18443) { res in
            switch res {
            case .success(let p): boundPort = p
            case .failure(let e): startError = e
            }
            startSem.signal()
        }
        startSem.wait()
        if let err = startError {
            throw err
        }
        print("[OK] HTTPS TLS server bound on port \(boundPort)")

        let session = URLSession(configuration: .ephemeral, delegate: InsecureLocalTrustDelegate(), delegateQueue: nil)
        let base = "https://127.0.0.1:\(boundPort)"

        func syncRequest(_ req: URLRequest) throws -> (Data, HTTPURLResponse) {
            let sem = DispatchSemaphore(value: 0)
            var outData: Data?
            var outResp: URLResponse?
            var outErr: Error?
            session.dataTask(with: req) { d, r, e in
                outData = d; outResp = r; outErr = e
                sem.signal()
            }.resume()
            sem.wait()
            if let e = outErr { throw e }
            return (outData ?? Data(), outResp as! HTTPURLResponse)
        }

        // 3. Test GET / returns web UI
        let (htmlData, htmlResp) = try syncRequest(URLRequest(url: URL(string: "\(base)/")!))
        assertTrue(htmlResp.statusCode == 200, "GET / returns 200")
        assertTrue(String(data: htmlData, encoding: .utf8)?.contains("BeamDrop") == true, "HTML contains BeamDrop")
        print("[OK] GET / serves mobile PWA HTML")

        // 4. Test unauthorized request rejected
        let (_, unauthResp) = try syncRequest(URLRequest(url: URL(string: "\(base)/api/state")!))
        assertTrue(unauthResp.statusCode == 401, "Unauthorized /api/state returns 401")
        print("[OK] Unauthorized API request rejected with 401")

        // 5. Test authorized /api/ping
        var pingReq = URLRequest(url: URL(string: "\(base)/api/ping")!)
        pingReq.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        let (pingData, pingResp) = try syncRequest(pingReq)
        assertTrue(pingResp.statusCode == 200, "/api/ping returns 200")
        let pingJSON = try JSONSerialization.jsonObject(with: pingData) as! [String: Any]
        assertTrue((pingJSON["fingerprint"] as? String) == crypto.fingerprint, "Ping fingerprint matches")
        print("[OK] Authorized /api/ping over TLS succeeded")

        // 6. Test POST /api/clipboard (E2EE)
        var clipReq = URLRequest(url: URL(string: "\(base)/api/clipboard")!)
        clipReq.httpMethod = "POST"
        clipReq.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        clipReq.setValue("application/json", forHTTPHeaderField: "Content-Type")
        clipReq.httpBody = try JSONSerialization.data(withJSONObject: ["encText": try crypto.encryptString("Kopyalanan metin 123")])
        let (_, clipResp) = try syncRequest(clipReq)
        assertTrue(clipResp.statusCode == 200, "POST /api/clipboard returns 200")
        assertTrue(clipSem.wait(timeout: .now() + 2) == .success, "Clipboard delegate notified")
        assertTrue(delegate.receivedClipboard == "Kopyalanan metin 123", "Decrypted clipboard matches")
        print("[OK] Encrypted clipboard upload roundtrip passed")

        // 7. Test Download chunk (Mac -> Phone E2EE)
        var dlReq = URLRequest(url: URL(string: "\(base)/api/download/offer-1/0")!)
        dlReq.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        let (encChunk, dlResp) = try syncRequest(dlReq)
        assertTrue(dlResp.statusCode == 200, "GET /api/download returns 200")
        let decChunk = try crypto.decrypt(encChunk)
        assertTrue(decChunk == outgoingPayload, "Decrypted downloaded file matches byte-for-byte")
        print("[OK] Encrypted file download chunk roundtrip passed (\(decChunk.count) bytes)")

        // 8. Test Upload multi-chunk (Phone -> Mac E2EE)
        let incomingCount = 4 * 1024 * 1024 + 12345
        var incomingBytes = [UInt8](repeating: 0, count: incomingCount)
        for i in 0..<incomingCount {
            incomingBytes[i] = UInt8((i &* 7) & 0xFF)
        }
        let incomingPayload = Data(incomingBytes)
        let metaJSON = String(data: try JSONSerialization.data(withJSONObject: ["name": "../evil_traversal_test.bin", "mime": "application/octet-stream"]), encoding: .utf8)!
        var initReq = URLRequest(url: URL(string: "\(base)/api/upload/init")!)
        initReq.httpMethod = "POST"
        initReq.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        initReq.httpBody = try JSONSerialization.data(withJSONObject: [
            "encMeta": try crypto.encryptString(metaJSON),
            "size": incomingPayload.count,
            "totalChunks": 2
        ])
        let (initData, initResp) = try syncRequest(initReq)
        assertTrue(initResp.statusCode == 200, "Upload init returns 200")
        let uploadId = (try JSONSerialization.jsonObject(with: initData) as! [String: Any])["uploadId"] as! String

        for idx in 0..<2 {
            let start = idx * CryptoManager.chunkSize
            let end = min(incomingPayload.count, start + CryptoManager.chunkSize)
            let chunkPlain = incomingPayload[start..<end]
            let chunkEnc = try crypto.encrypt(Data(chunkPlain))
            var cReq = URLRequest(url: URL(string: "\(base)/api/upload/chunk/\(uploadId)/\(idx)")!)
            cReq.httpMethod = "POST"
            cReq.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
            cReq.httpBody = chunkEnc
            let (_, cResp) = try syncRequest(cReq)
            assertTrue(cResp.statusCode == 200, "Upload chunk \(idx) returns 200")
        }

        var finReq = URLRequest(url: URL(string: "\(base)/api/upload/finish/\(uploadId)")!)
        finReq.httpMethod = "POST"
        finReq.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        let (_, finResp) = try syncRequest(finReq)
        assertTrue(finResp.statusCode == 200, "Upload finish returns 200")
        assertTrue(fileSem.wait(timeout: .now() + 2) == .success, "File delegate notified")
        assertTrue(delegate.receivedFilename == "evil_traversal_test.bin", "Path traversal sanitized cleanly")
        let savedBytes = try Data(contentsOf: delegate.receivedFileURL!)
        assertTrue(savedBytes == incomingPayload, "Uploaded multi-chunk file matches byte-for-byte")
        print("[OK] Encrypted multi-chunk upload & path sanitization passed (\(savedBytes.count) bytes)")

        // 9. Test sanitizedFilename rejects "." and ".."
        let dotName = MimeTypeHelper.sanitizedFilename(".")
        let dotDotName = MimeTypeHelper.sanitizedFilename("..")
        assertTrue(dotName.hasPrefix("dosya_"), "sanitizedFilename('.') returns default name")
        assertTrue(dotDotName.hasPrefix("dosya_"), "sanitizedFilename('..') returns default name")
        assertTrue(htmlResp.value(forHTTPHeaderField: "Access-Control-Allow-Origin") == nil, "No wildcard CORS header")

        // 10. Test upload init rejects inconsistent totalChunks
        var badInitReq = URLRequest(url: URL(string: "\(base)/api/upload/init")!)
        badInitReq.httpMethod = "POST"
        badInitReq.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        badInitReq.httpBody = try JSONSerialization.data(withJSONObject: [
            "encMeta": try crypto.encryptString(metaJSON),
            "size": 100,
            "totalChunks": 99
        ])
        let (_, badInitResp) = try syncRequest(badInitReq)
        assertTrue(badInitResp.statusCode == 400, "Inconsistent totalChunks rejected with 400")
        print("[OK] Security hardening checks passed (dot sanitization, no CORS *, chunk consistency)")

        server.stop()
        print("ALL SMOKE TESTS PASSED!")
    }
}
