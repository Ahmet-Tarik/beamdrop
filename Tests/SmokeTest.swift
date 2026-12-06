import AppKit
import CryptoKit
import Foundation
import Network
import Security

final class MockDelegate: HTTPServerDelegate {
    var receivedClipboard: String?
    var receivedFileURL: URL?
    var receivedFilename: String?
    var receivedFromClipboard: Bool = false
    var connectedDevices: [String] = []
    var cancelledUploadIDs: [String] = []
    var offers: [OutgoingFileOffer] = []
    var clipboardEvent: (id: String, encText: String, timestamp: TimeInterval)?
    let webDir: URL?
    let onClipboard: (String) -> Void
    let onFile: (URL, String) -> Void
    var onClientsUpdated: (([String]) -> Void)?

    init(webDir: URL?, onClipboard: @escaping (String) -> Void, onFile: @escaping (URL, String) -> Void) {
        self.webDir = webDir
        self.onClipboard = onClipboard
        self.onFile = onFile
    }

    func serverDidUpdateClientCount(_ count: Int) {}
    func serverDidUpdateClients(_ clients: [ConnectedClientInfo]) {
        let devices = clients.map(\.name)
        connectedDevices = devices
        onClientsUpdated?(devices)
    }
    func serverDidReceiveClipboard(text: String) {
        receivedClipboard = text
        onClipboard(text)
    }
    func serverDidCancelUpload(id: String) {
        cancelledUploadIDs.append(id)
    }
    func serverDidReceiveFile(id: String, at url: URL, filename: String, size: Int64, mimeType: String, fromClipboard: Bool) {
        receivedFileURL = url
        receivedFilename = filename
        receivedFromClipboard = fromClipboard
        onFile(url, filename)
    }
    func serverOutgoingOffers() -> [OutgoingFileOffer] { offers }
    func serverLatestClipboardEvent() -> (id: String, encText: String, timestamp: TimeInterval)? { clipboardEvent }
    func serverWebAsset(named name: String) -> (data: Data, contentType: String)? {
        if let webDir = webDir {
            let u = webDir.appendingPathComponent(name)
            if let d = try? Data(contentsOf: u) {
                return (d, name.hasSuffix(".html") ? "text/html; charset=utf-8" : "application/octet-stream")
            }
        }
        return EmbeddedWebAssets.asset(named: name)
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

/// Pins TLS verification strictly to a specific CA certificate (no hostname check, matching Android Tls.pinnedClient).
final class PinnedCATrustDelegate: NSObject, URLSessionDelegate {
    private let caCert: SecCertificate

    init(caPEMData: Data) throws {
        guard let pem = String(data: caPEMData, encoding: .utf8) else {
            throw NSError(domain: "SmokeTest", code: 1, userInfo: [NSLocalizedDescriptionKey: "Invalid PEM"])
        }
        let b64 = pem.components(separatedBy: "\n").filter { !$0.hasPrefix("-----") }.joined().trimmingCharacters(in: .whitespacesAndNewlines)
        guard let der = Data(base64Encoded: b64), let cert = SecCertificateCreateWithData(nil, der as CFData) else {
            throw NSError(domain: "SmokeTest", code: 2, userInfo: [NSLocalizedDescriptionKey: "Invalid DER cert"])
        }
        self.caCert = cert
    }

    func urlSession(_ session: URLSession, didReceive challenge: URLAuthenticationChallenge,
                    completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        guard let trust = challenge.protectionSpace.serverTrust else {
            completionHandler(.cancelAuthenticationChallenge, nil)
            return
        }
        SecTrustSetAnchorCertificates(trust, [caCert] as CFArray)
        SecTrustSetAnchorCertificatesOnly(trust, true)
        var err: CFError?
        if SecTrustEvaluateWithError(trust, &err) {
            completionHandler(.useCredential, URLCredential(trust: trust))
        } else {
            completionHandler(.cancelAuthenticationChallenge, nil)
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

    static func hexToData(_ hex: String) -> Data {
        var bytes: [UInt8] = []
        var idx = hex.startIndex
        while idx < hex.endIndex {
            let next = hex.index(idx, offsetBy: 2)
            bytes.append(UInt8(hex[idx..<next], radix: 16)!)
            idx = next
        }
        return Data(bytes)
    }

    static func makeValid1x1PNG() -> Data {
        let rep = NSBitmapImageRep(
            bitmapDataPlanes: nil,
            pixelsWide: 1,
            pixelsHigh: 1,
            bitsPerSample: 8,
            samplesPerPixel: 4,
            hasAlpha: true,
            isPlanar: false,
            colorSpaceName: .deviceRGB,
            bytesPerRow: 0,
            bitsPerPixel: 0
        )!
        rep.setColor(NSColor(srgbRed: 0.2, green: 0.5, blue: 1.0, alpha: 1.0), atX: 0, y: 0)
        return rep.representation(using: .png, properties: [:])!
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
        let remote = "https://quiet-blue-river.trycloudflare.com"
        let parsed = TunnelManager.parseURL("|  " + remote + "  |")
        assertTrue(parsed?.absoluteString == remote, "Quick Tunnel URL parsed from banner")
        assertTrue(TunnelManager.parseURL(remote + ".example.org") == nil, "Reject lookalike hostname")
        print("[OK] Quick Tunnel URL parsing passed")
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("BeamDropTest_\(UUID().uuidString)")
        let support = tmp.appendingPathComponent("support")
        let downloads = tmp.appendingPathComponent("downloads")
        let fileDir = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
        let candidateWeb = fileDir.appendingPathComponent("Resources/web", isDirectory: true)
        let webDir = FileManager.default.fileExists(atPath: candidateWeb.appendingPathComponent("index.html").path) ? candidateWeb : nil
        defer { try? FileManager.default.removeItem(at: tmp) }

        // 0. Cross-platform Known-Answer Test (KAT) vector
        let katSupport = tmp.appendingPathComponent("kat_support")
        try FileManager.default.createDirectory(at: katSupport, withIntermediateDirectories: true)
        let katKeyBytes = Data((0..<32).map { UInt8($0) })
        try katKeyBytes.write(to: katSupport.appendingPathComponent("master.key"))
        let katCrypto = CryptoManager(supportDirectory: katSupport)
        assertTrue(katCrypto.keyBase64URL == "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8", "KAT keyBase64URL matches")
        assertTrue(katCrypto.fingerprint == "630D-CD29", "KAT fingerprint matches")
        assertTrue(katCrypto.authToken == "P2WLLthy-Bsj0FCodRae6Xe6UYq4hK-zLf076jsPJsQ", "KAT authToken matches")
        let katExpectedB64 = "oKGio6SlpqeoqaqrpH0dQAG5bc9PE7b9NleLnySBnY9RC4fzWL/lMLwMQWCyCxFzUNvK2ar1vmbSBw=="
        let katPlaintext = "BeamDrop-v1.1-KAT-ğüşıöç"
        assertTrue(try katCrypto.decryptString(base64: katExpectedB64) == katPlaintext, "KAT decrypts cross-platform ciphertext")
        let katNonce = try AES.GCM.Nonce(data: hexToData("a0a1a2a3a4a5a6a7a8a9aaab"))
        let katEncrypted = try katCrypto.encrypt(Data(katPlaintext.utf8), nonce: katNonce)
        assertTrue(katEncrypted.base64EncodedString() == katExpectedB64, "KAT deterministic encryption matches")
        print("[OK] Cross-platform Crypto KAT vector passed (Fingerprint: \(katCrypto.fingerprint))")

        // 1. CryptoManager tests (including concurrent encrypt/decrypt)
        let crypto = CryptoManager(supportDirectory: support)
        assertTrue(crypto.keyBase64URL.count >= 42, "Key base64url length")
        let sampleText = "Merhaba Samsung! 🔐 Türkçe karakterler: ğüşıöç"
        let encStr = try crypto.encryptString(sampleText)
        let decStr = try crypto.decryptString(base64: encStr)
        assertTrue(decStr == sampleText, "String E2EE roundtrip")

        let token = crypto.authToken
        assertTrue(crypto.verifyAuthToken(token), "Valid auth token")
        assertTrue(!crypto.verifyAuthToken("wrong-token"), "Invalid auth token rejected")

        let crypto2 = CryptoManager(supportDirectory: support)
        assertTrue(crypto2.fingerprint == crypto.fingerprint, "Key persisted across reload")
        assertTrue(try crypto2.decryptString(base64: encStr) == sampleText, "Persisted key decrypts")

        let concurrentLock = NSLock()
        var concurrentFailures = 0
        DispatchQueue.concurrentPerform(iterations: 16) { i in
            let msg = "concurrent-\(i)-\(UUID().uuidString)"
            guard let enc = try? crypto.encryptString(msg),
                  let dec = try? crypto.decryptString(base64: enc),
                  dec == msg else {
                concurrentLock.lock()
                concurrentFailures += 1
                concurrentLock.unlock()
                return
            }
        }
        assertTrue(concurrentFailures == 0, "Concurrent CryptoManager encrypt/decrypt")
        print("[OK] CryptoManager tests passed (Fingerprint: \(crypto.fingerprint))")

        // 2. Filename sanitization tests
        assertTrue(MimeTypeHelper.sanitizedFilename(".").hasPrefix("dosya_"), "Dot rejected")
        assertTrue(MimeTypeHelper.sanitizedFilename("..").hasPrefix("dosya_"), "DotDot rejected")
        assertTrue(MimeTypeHelper.sanitizedFilename("..hidden") == "hidden", "Leading dots stripped")
        assertTrue(MimeTypeHelper.sanitizedFilename("a\\b/c\u{0007}.txt") == "c.txt", "Slashes and control chars sanitized")
        let longName = String(repeating: "a", count: 240) + ".png"
        let sanitizedLong = MimeTypeHelper.sanitizedFilename(longName)
        assertTrue(sanitizedLong.count <= 200 && sanitizedLong.hasSuffix(".png"), "Long filename capped preserving extension")
        print("[OK] Filename sanitization tests passed")

        // 3. CertificateManager + HTTPServer TLS + Bonjour tests
        let certManager = CertificateManager(supportDirectory: support)
        let server = HTTPServer(crypto: crypto, certManager: certManager, downloadsDir: downloads)

        let clipSem = DispatchSemaphore(value: 0)
        var fileSem = DispatchSemaphore(value: 0)
        let delegate = MockDelegate(
            webDir: webDir,
            onClipboard: { _ in clipSem.signal() },
            onFile: { _, _ in fileSem.signal() }
        )

        let outgoingPayload = Data((0..<(512 * 1024)).map { UInt8($0 % 251) })
        let outgoingURL = tmp.appendingPathComponent("outgoing_sample.bin")
        try FileManager.default.createDirectory(at: tmp, withIntermediateDirectories: true)
        try outgoingPayload.write(to: outgoingURL)
        let offerMeta = try crypto.encryptString(#"{"name":"outgoing_sample.bin","mime":"application/octet-stream","clip":false}"#)
        delegate.offers = [
            OutgoingFileOffer(
                id: "offer-1",
                fileURL: outgoingURL,
                filename: "outgoing_sample.bin",
                mimeType: "application/octet-stream",
                fileSize: Int64(outgoingPayload.count),
                totalChunks: 1,
                createdAt: Date(),
                isTempArchive: false,
                encMeta: offerMeta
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
        if let err = startError { throw err }
        print("[OK] HTTPS TLS server + Bonjour bound on port \(boundPort)")

        let session = URLSession(configuration: .ephemeral, delegate: InsecureLocalTrustDelegate(), delegateQueue: nil)
        let base = "https://127.0.0.1:\(boundPort)"

        func syncRequest(_ req: URLRequest, using urlSession: URLSession = session) throws -> (Data, HTTPURLResponse) {
            let sem = DispatchSemaphore(value: 0)
            var outData: Data?
            var outResp: URLResponse?
            var outErr: Error?
            urlSession.dataTask(with: req) { d, r, e in
                outData = d; outResp = r; outErr = e
                sem.signal()
            }.resume()
            sem.wait()
            if let e = outErr { throw e }
            return (outData ?? Data(), outResp as! HTTPURLResponse)
        }

        // 3b. Real TLS CA pinning test: succeeds with server's /api/ca.crt, fails with mismatched CA
        let (caData, caResp) = try syncRequest(URLRequest(url: URL(string: "\(base)/api/ca.crt")!))
        assertTrue(caResp.statusCode == 200, "GET /api/ca.crt returns 200")
        let pinnedSession = URLSession(
            configuration: .ephemeral,
            delegate: try PinnedCATrustDelegate(caPEMData: caData),
            delegateQueue: nil
        )
        var pinnedPingReq = URLRequest(url: URL(string: "\(base)/api/ping")!)
        pinnedPingReq.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        let (_, pinnedPingResp) = try syncRequest(pinnedPingReq, using: pinnedSession)
        assertTrue(pinnedPingResp.statusCode == 200, "Pinned CA TLS verification succeeds")

        let wrongCertMgr = CertificateManager(supportDirectory: tmp.appendingPathComponent("wrong_ca"))
        _ = try wrongCertMgr.ensureTLSIdentity(currentIP: "127.0.0.1")
        let wrongCAData = try Data(contentsOf: wrongCertMgr.caCertURL)
        let wrongSession = URLSession(
            configuration: .ephemeral,
            delegate: try PinnedCATrustDelegate(caPEMData: wrongCAData),
            delegateQueue: nil
        )
        var wrongCAFailed = false
        do {
            _ = try syncRequest(pinnedPingReq, using: wrongSession)
        } catch {
            wrongCAFailed = true
        }
        assertTrue(wrongCAFailed, "Mismatched CA rejected during TLS verification")
        print("[OK] TLS CA pinning verification passed (valid CA accepted, wrong CA rejected)")

        // 4. Test GET / returns web UI with valid CSP & nosniff
        let (htmlData, htmlResp) = try syncRequest(URLRequest(url: URL(string: "\(base)/")!))
        assertTrue(htmlResp.statusCode == 200, "GET / returns 200 (got \(htmlResp.statusCode))")
        assertTrue(String(data: htmlData, encoding: .utf8)?.contains("BeamDrop") == true, "HTML contains BeamDrop")
        assertTrue(htmlResp.value(forHTTPHeaderField: "X-Content-Type-Options") == "nosniff", "nosniff header set")
        let csp = htmlResp.value(forHTTPHeaderField: "Content-Security-Policy") ?? ""
        assertTrue(csp.contains("script-src 'self' 'unsafe-inline'"), "CSP allows inline PWA script")
        assertTrue(csp.contains("connect-src 'self'"), "CSP allows EventSource & fetch")
        assertTrue(csp.contains("object-src 'none'"), "CSP disables plugins")
        assertTrue(htmlResp.value(forHTTPHeaderField: "Access-Control-Allow-Origin") == nil, "No wildcard CORS header")
        print("[OK] GET / serves mobile PWA HTML with valid CSP & nosniff")

        // 5. Test unauthorized request rejected
        let (_, unauthResp) = try syncRequest(URLRequest(url: URL(string: "\(base)/api/state")!))
        assertTrue(unauthResp.statusCode == 401, "Unauthorized /api/state returns 401")
        print("[OK] Unauthorized API request rejected with 401")

        server.setRemoteURL(parsed)
        // 6. Test authorized /api/ping and /api/state
        var pingReq = URLRequest(url: URL(string: "\(base)/api/ping")!)
        pingReq.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        let (pingData, pingResp) = try syncRequest(pingReq)
        assertTrue(pingResp.statusCode == 200, "/api/ping returns 200")
        let pingJSON = try JSONSerialization.jsonObject(with: pingData) as! [String: Any]
        assertTrue(pingJSON["remoteUrl"] as? String == remote, "Ping advertises tunnel URL")
        assertTrue((pingJSON["fingerprint"] as? String) == crypto.fingerprint, "Ping fingerprint matches")
        assertTrue((pingJSON["version"] as? String) == "1.1", "Ping protocol version 1.1")

        var stateReq = URLRequest(url: URL(string: "\(base)/api/state")!)
        stateReq.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        let (stateData, stateResp) = try syncRequest(stateReq)
        assertTrue(stateResp.statusCode == 200, "/api/state returns 200")
        let stateJSON = try JSONSerialization.jsonObject(with: stateData) as! [String: Any]
        assertTrue(stateJSON["remoteUrl"] as? String == remote, "State advertises tunnel URL")
        assertTrue((stateJSON["version"] as? String) == "1.1", "State protocol version 1.1")
        assertTrue((stateJSON["offers"] as? [[String: Any]])?.count == 1, "State lists 1 offer")
        print("[OK] Authorized /api/ping & /api/state v1.1 succeeded")

        // 7. Test POST /api/clipboard (E2EE)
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

        // 8. Test Download chunk + out-of-range check
        var dlReq = URLRequest(url: URL(string: "\(base)/api/download/offer-1/0")!)
        dlReq.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        let (encChunk, dlResp) = try syncRequest(dlReq)
        assertTrue(dlResp.statusCode == 200, "GET /api/download/offer-1/0 returns 200")
        let decChunk = try crypto.decrypt(encChunk)
        assertTrue(decChunk == outgoingPayload, "Decrypted downloaded file matches byte-for-byte")

        var oobDlReq = URLRequest(url: URL(string: "\(base)/api/download/offer-1/1")!)
        oobDlReq.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        let (_, oobDlResp) = try syncRequest(oobDlReq)
        assertTrue(oobDlResp.statusCode == 404, "Out-of-range download chunk rejected with 404")
        print("[OK] Encrypted file download + bounds check passed (\(decChunk.count) bytes)")

        // 9. Test Multi-chunk upload + exact chunk length enforcement (reject short non-final chunk) + 409 missingChunks recovery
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

        func uploadChunk(_ uid: String, _ idx: Int, _ slice: Data) throws -> HTTPURLResponse {
            let chunkEnc = try crypto.encrypt(slice)
            var cReq = URLRequest(url: URL(string: "\(base)/api/upload/chunk/\(uid)/\(idx)")!)
            cReq.httpMethod = "POST"
            cReq.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
            cReq.httpBody = chunkEnc
            let (_, resp) = try syncRequest(cReq)
            return resp
        }

        // Send short non-final chunk 0 (1024 bytes instead of 4 MB) -> MUST fail with 400!
        let shortChunk0Resp = try uploadChunk(uploadId, 0, Data(repeating: 1, count: 1024))
        assertTrue(shortChunk0Resp.statusCode == 400, "Short non-final chunk rejected with 400")

        // Send wrong-length final chunk 1 (50 bytes instead of 12345) -> MUST fail with 400!
        let shortChunk1Resp = try uploadChunk(uploadId, 1, Data(repeating: 2, count: 50))
        assertTrue(shortChunk1Resp.statusCode == 400, "Wrong-length final chunk rejected with 400")

        // Upload valid chunk 1 first, leaving chunk 0 missing -> /finish must return 409 missingChunks: [0]
        let chunk1Start = CryptoManager.chunkSize
        let c1Resp = try uploadChunk(uploadId, 1, Data(incomingPayload[chunk1Start..<incomingPayload.count]))
        assertTrue(c1Resp.statusCode == 200, "Upload chunk 1 returns 200")

        var finReq = URLRequest(url: URL(string: "\(base)/api/upload/finish/\(uploadId)")!)
        finReq.httpMethod = "POST"
        finReq.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        let (earlyFinData, earlyFinResp) = try syncRequest(finReq)
        assertTrue(earlyFinResp.statusCode == 409, "Incomplete /finish rejected with 409 even after short chunk rejection")
        let earlyFinJSON = try JSONSerialization.jsonObject(with: earlyFinData) as! [String: Any]
        let missing = earlyFinJSON["missingChunks"] as? [Int] ?? []
        assertTrue(missing == [0], "409 reports missingChunks == [0]")

        // Now upload full chunk 0 and finish
        let c0Resp = try uploadChunk(uploadId, 0, Data(incomingPayload[0..<chunk1Start]))
        assertTrue(c0Resp.statusCode == 200, "Upload full chunk 0 returns 200")
        let (_, finResp) = try syncRequest(finReq)
        assertTrue(finResp.statusCode == 200, "Completed /finish returns 200")
        assertTrue(fileSem.wait(timeout: .now() + 2) == .success, "File delegate notified")
        assertTrue(delegate.receivedFilename == "evil_traversal_test.bin", "Path traversal sanitized cleanly")
        let savedBytes = try Data(contentsOf: delegate.receivedFileURL!)
        assertTrue(savedBytes == incomingPayload, "Uploaded multi-chunk file matches byte-for-byte")
        print("[OK] Exact chunk length check + 409 missingChunks recovery passed (\(savedBytes.count) bytes)")

        // 10. Test upload cancel cleans up .part file
        var cancelInitReq = URLRequest(url: URL(string: "\(base)/api/upload/init")!)
        cancelInitReq.httpMethod = "POST"
        cancelInitReq.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        cancelInitReq.httpBody = try JSONSerialization.data(withJSONObject: [
            "encMeta": try crypto.encryptString(#"{"name":"cancel_me.bin","mime":"application/octet-stream"}"#),
            "size": 1024,
            "totalChunks": 1
        ])
        let (cInitData, cInitResp) = try syncRequest(cancelInitReq)
        assertTrue(cInitResp.statusCode == 200, "Cancel test init returns 200")
        let cancelId = (try JSONSerialization.jsonObject(with: cInitData) as! [String: Any])["uploadId"] as! String
        _ = try uploadChunk(cancelId, 0, Data(repeating: 42, count: 1024))

        var cancelReq = URLRequest(url: URL(string: "\(base)/api/upload/cancel/\(cancelId)")!)
        cancelReq.httpMethod = "POST"
        cancelReq.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        let (_, cancelResp) = try syncRequest(cancelReq)
        assertTrue(cancelResp.statusCode == 200, "Upload cancel returns 200")
        let incomingFiles = (try? FileManager.default.contentsOfDirectory(at: downloads.appendingPathComponent(".incoming"), includingPropertiesForKeys: nil)) ?? []
        assertTrue(incomingFiles.isEmpty, "Cancelled upload removed .part temp file")
        print("[OK] Upload cancel & .part cleanup passed")

        // 11. Test real valid 1x1 PNG clipboard image upload (clip: true)
        fileSem = DispatchSemaphore(value: 0)
        let pngData = makeValid1x1PNG()
        var clipImgInitReq = URLRequest(url: URL(string: "\(base)/api/upload/init")!)
        clipImgInitReq.httpMethod = "POST"
        clipImgInitReq.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        clipImgInitReq.httpBody = try JSONSerialization.data(withJSONObject: [
            "encMeta": try crypto.encryptString(#"{"name":"clip.png","mime":"image/png","clip":true}"#),
            "size": pngData.count,
            "totalChunks": 1
        ])
        let (ciData, ciResp) = try syncRequest(clipImgInitReq)
        assertTrue(ciResp.statusCode == 200, "Clipboard image init returns 200")
        let ciId = (try JSONSerialization.jsonObject(with: ciData) as! [String: Any])["uploadId"] as! String
        let ciChunkResp = try uploadChunk(ciId, 0, pngData)
        assertTrue(ciChunkResp.statusCode == 200, "Clipboard PNG chunk upload returns 200")
        var ciFinReq = URLRequest(url: URL(string: "\(base)/api/upload/finish/\(ciId)")!)
        ciFinReq.httpMethod = "POST"
        ciFinReq.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        let (_, ciFinResp) = try syncRequest(ciFinReq)
        assertTrue(ciFinResp.statusCode == 200, "Clipboard image finish returns 200")
        assertTrue(fileSem.wait(timeout: .now() + 2) == .success, "Clipboard image delegate notified")
        assertTrue(delegate.receivedFromClipboard, "Clipboard image flag propagated")
        let savedPNG = try Data(contentsOf: delegate.receivedFileURL!)
        let decodedRep = NSBitmapImageRep(data: savedPNG)
        assertTrue(decodedRep?.pixelsWide == 1 && decodedRep?.pixelsHigh == 1, "Saved clipboard PNG decodes as 1x1 image")
        print("[OK] Real 1x1 PNG clipboard image upload (clip:true) passed (\(savedPNG.count) bytes)")

        // 12. Test upload init rejects inconsistent totalChunks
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

        // 13. Test Bonjour TXT discovery & update on rotatePairingKey + SSE ?device= + key rotation invalidation
        let initialFP = crypto.fingerprint
        let initialBonjourSem = DispatchSemaphore(value: 0)
        let rotatedBonjourSem = DispatchSemaphore(value: 0)
        var sawInitialBonjour = false
        var sawRotatedBonjour = false
        let browserQueue = DispatchQueue(label: "com.beamdrop.test.bonjour")
        let browser = NWBrowser(for: .bonjourWithTXTRecord(type: "_beamdrop._tcp", domain: nil), using: .tcp)
        browser.browseResultsChangedHandler = { results, _ in
            for r in results {
                if case .bonjour(let txt) = r.metadata {
                    let fpVal = txt["fp"]
                    if fpVal == initialFP && !sawInitialBonjour {
                        sawInitialBonjour = true
                        initialBonjourSem.signal()
                    }
                    if fpVal == crypto.fingerprint && fpVal != initialFP && !sawRotatedBonjour {
                        sawRotatedBonjour = true
                        rotatedBonjourSem.signal()
                    }
                }
            }
        }
        browser.start(queue: browserQueue)
        assertTrue(initialBonjourSem.wait(timeout: .now() + 5) == .success, "Bonjour _beamdrop._tcp advertised initial fp=\(initialFP)")

        let sseConnectedSem = DispatchSemaphore(value: 0)
        let sseDroppedSem = DispatchSemaphore(value: 0)
        delegate.onClientsUpdated = { devices in
            if devices == ["Galaxy S24"] { sseConnectedSem.signal() }
            if devices.isEmpty { sseDroppedSem.signal() }
        }
        let sseReq = URLRequest(url: URL(string: "\(base)/api/events?token=\(token)&device=Galaxy%20S24")!)
        let stream = Process()
        let output = Pipe()
        stream.executableURL = URL(fileURLWithPath: "/usr/bin/curl")
        stream.arguments = ["--silent", "--show-error", "--insecure", "--http1.1", "--raw",
                            "--include", "--max-time", "25", "-H", "CF-Ray: smoke", sseReq.url!.absoluteString]
        stream.standardOutput = output
        try stream.run()
        assertTrue(sseConnectedSem.wait(timeout: .now() + 3) == .success, "SSE device registered")

        func clients(at path: String) throws -> [[String: Any]] {
            var request = stateReq
            request.url = URL(string: base + path)!
            let (data, response) = try syncRequest(request)
            assertTrue(response.statusCode == 200, "Client list accessible")
            return (try JSONSerialization.jsonObject(with: data) as! [String: Any])["clients"] as! [[String: Any]]
        }
        func post(_ path: String) throws -> Int {
            var request = stateReq
            request.url = URL(string: base + path)!
            request.httpMethod = "POST"
            return try syncRequest(request).1.statusCode
        }
        let list = try clients(at: "/api/clients")
        assertTrue(list.count == 1, "One connected device")
        let client = list[0]
        let id = client["id"] as! String
        assertTrue(UUID(uuidString: id) != nil && client["via"] as? String == "remote" &&
                   client["name"] as? String == "Galaxy S24" && client["connectedAt"] is Double, "Device metadata")
        assertTrue(NSArray(array: try clients(at: "/api/state")).isEqual(to: list), "State mirrors client list")
        assertTrue(try post("/api/clients/kick/" + id) == 200, "Kick succeeds")
        stream.waitUntilExit()
        assertTrue(stream.terminationStatus == 0, "Kicked socket closed cleanly")
        let wire = output.fileHandleForReading.readDataToEndOfFile()
        let separator = Data("\r\n".utf8)
        let headerEnd = wire.range(of: Data("\r\n\r\n".utf8))!.upperBound
        let headers = String(decoding: wire[..<headerEnd], as: UTF8.self).lowercased()
        assertTrue(headers.contains("transfer-encoding: chunked\r\n") && headers.contains("x-accel-buffering: no\r\n"), "Streaming headers")
        var remaining = wire[headerEnd...]
        var messages: [String] = []
        while true {
            let line = remaining.range(of: separator)!
            let size = Int(String(decoding: remaining[..<line.lowerBound], as: UTF8.self), radix: 16)!
            remaining = remaining[line.upperBound...]
            let payload = remaining.prefix(size)
            remaining = remaining.dropFirst(size)
            assertTrue(remaining.starts(with: separator), "Chunk ends at its declared byte length")
            remaining = remaining.dropFirst(separator.count)
            if size == 0 { break }
            messages.append(String(decoding: payload, as: UTF8.self))
        }
        assertTrue(remaining.isEmpty && messages.first == ": connected\n\n", "Handshake and final chunk")
        assertTrue(messages.contains { $0.hasPrefix("event: clients\n") && $0.contains(id) }, "Connection broadcast")
        let kicked = messages.last!
        let prefix = "event: kicked\ndata: "
        assertTrue(kicked.hasPrefix(prefix) && kicked.hasSuffix("\n\n"), "Kicked before EOF")
        let details = try JSONSerialization.jsonObject(with: Data(kicked.dropFirst(prefix.count).utf8)) as! [String: String]
        assertTrue(details == ["id": id, "reason": "Bağlantı sonlandırıldı"], "Kick details")
        assertTrue(try clients(at: "/api/clients").isEmpty, "Kicked device removed")
        assertTrue(try post("/api/clients/kick/" + id) == 404, "Repeated kick returns 404")
        assertTrue(sseDroppedSem.wait(timeout: .now() + 3) == .success, "Single kick updates delegate")

        let sseTask = session.dataTask(with: sseReq)
        sseTask.resume()
        assertTrue(sseConnectedSem.wait(timeout: .now() + 3) == .success, "New SSE session before rotation")
        assertTrue(try post("/api/clients/kick-all") == 200, "Kick all succeeds")
        assertTrue(sseDroppedSem.wait(timeout: .now() + 3) == .success, "SSE client disconnected on key rotation")
        assertTrue(rotatedBonjourSem.wait(timeout: .now() + 5) == .success, "Bonjour TXT updated fp to \(crypto.fingerprint) after rotation")
        browser.cancel()
        sseTask.cancel()

        let (_, rotatedPingResp) = try syncRequest(pingReq)
        assertTrue(rotatedPingResp.statusCode == 401, "Old token rejected with 401 after key rotation")
        print("[OK] Bonjour TXT rotation, device name SSE & key rotation invalidation passed")

        server.stop()
        print("ALL SMOKE TESTS PASSED!")
    }
}
