import Foundation
import Network

protocol HTTPServerDelegate: AnyObject {
    func serverDidUpdateClientCount(_ count: Int)
    func serverDidReceiveClipboard(text: String)
    func serverDidReceiveFile(at url: URL, filename: String, size: Int64, mimeType: String)
    func serverOutgoingOffers() -> [OutgoingFileOffer]
    func serverLatestClipboardEvent() -> (id: String, encText: String, timestamp: TimeInterval)?
    func serverWebAsset(named name: String) -> (data: Data, contentType: String)?
    func serverClipboardHistory() -> [(id: String, encText: String, timestamp: TimeInterval)]
    func serverThumbnail(offerId: String) -> Data?
}

extension HTTPServerDelegate {
    func serverClipboardHistory() -> [(id: String, encText: String, timestamp: TimeInterval)] { [] }
    func serverThumbnail(offerId: String) -> Data? { nil }
}

final class HTTPServer {
    private let crypto: CryptoManager
    private let certManager: CertificateManager
    private let downloadsDir: URL
    private let incomingTempDir: URL
    private let queue = DispatchQueue(label: "com.beamdrop.httpserver", qos: .userInitiated)

    weak var delegate: HTTPServerDelegate?

    private static let maxConcurrentConnections = 32
    private static let readTimeoutSeconds: TimeInterval = 30
    private static let maxUploadSessions = 8
    private static let maxUploadFileSize: Int64 = 10 * 1024 * 1024 * 1024 // 10 GB
    private static let uploadSessionIdleTimeout: TimeInterval = 600 // 10 min

    private var listener: NWListener?
    private(set) var port: UInt16 = 8443
    private var activeConnections: [ObjectIdentifier: NWConnection] = [:]
    private var readTimers: [ObjectIdentifier: DispatchSourceTimer] = [:]
    private var sseClients: [ObjectIdentifier: NWConnection] = [:]
    private var uploadSessions: [String: IncomingUploadSession] = [:]
    private var heartbeatTimer: DispatchSourceTimer?
    /// Crypto + disk work for chunks runs here so several chunks are processed at once.
    private let work = DispatchQueue(label: "com.beamdrop.httpserver.work", qos: .userInitiated, attributes: .concurrent)
    /// Per-connection keep-alive flag (only touched on `queue`). Reusing the TLS connection
    /// saves a full handshake for every 4 MB chunk.
    private var keepAlive: [ObjectIdentifier: Bool] = [:]

    init(crypto: CryptoManager, certManager: CertificateManager, downloadsDir: URL) {
        self.crypto = crypto
        self.certManager = certManager
        self.downloadsDir = downloadsDir
        self.incomingTempDir = downloadsDir.appendingPathComponent(".incoming")
        try? FileManager.default.createDirectory(at: downloadsDir, withIntermediateDirectories: true)
        try? FileManager.default.createDirectory(at: incomingTempDir, withIntermediateDirectories: true)
    }

    func start(preferredPort: UInt16 = 8443, completion: @escaping (Result<UInt16, Error>) -> Void) {
        queue.async {
            self.stopInternal()
            let currentIP = NetworkHelper.localIPv4Address()
            do {
                let identity = try self.certManager.ensureTLSIdentity(currentIP: currentIP)
                self.tryBind(port: preferredPort, maxPort: preferredPort + 12, identity: identity, completion: completion)
            } catch {
                DispatchQueue.main.async { completion(.failure(error)) }
            }
        }
    }

    func stop() {
        queue.async {
            self.stopInternal()
        }
    }

    private func stopInternal() {
        heartbeatTimer?.cancel()
        heartbeatTimer = nil
        for (_, timer) in readTimers {
            timer.cancel()
        }
        readTimers.removeAll()
        for (_, conn) in activeConnections {
            conn.cancel()
        }
        activeConnections.removeAll()
        keepAlive.removeAll()
        for (_, conn) in sseClients {
            conn.cancel()
        }
        sseClients.removeAll()
        for (_, session) in uploadSessions {
            try? session.fileHandle.close()
            try? FileManager.default.removeItem(at: session.tempFileURL)
        }
        uploadSessions.removeAll()
        listener?.cancel()
        listener = nil
        notifyClientCount()
    }

    private func tryBind(port candidate: UInt16, maxPort: UInt16, identity: sec_identity_t, completion: @escaping (Result<UInt16, Error>) -> Void) {
        let tlsOptions = NWProtocolTLS.Options()
        sec_protocol_options_set_local_identity(tlsOptions.securityProtocolOptions, identity)
        sec_protocol_options_add_tls_application_protocol(tlsOptions.securityProtocolOptions, "http/1.1")

        let tcpOptions = NWProtocolTCP.Options()
        tcpOptions.noDelay = true
        let params = NWParameters(tls: tlsOptions, tcp: tcpOptions)
        params.allowLocalEndpointReuse = true

        guard let nwPort = NWEndpoint.Port(rawValue: candidate) else {
            DispatchQueue.main.async {
                completion(.failure(NSError(domain: "BeamDrop", code: -1, userInfo: [NSLocalizedDescriptionKey: "Geçersiz port"])))
            }
            return
        }

        do {
            let newListener = try NWListener(using: params, on: nwPort)
            var didResolve = false

            newListener.stateUpdateHandler = { [weak self] state in
                guard let self = self else { return }
                switch state {
                case .ready:
                    if !didResolve {
                        didResolve = true
                        self.port = candidate
                        self.startHeartbeat()
                        DispatchQueue.main.async { completion(.success(candidate)) }
                    }
                case .failed(let err):
                    if !didResolve {
                        didResolve = true
                        newListener.cancel()
                        if candidate < maxPort {
                            self.tryBind(port: candidate + 1, maxPort: maxPort, identity: identity, completion: completion)
                        } else {
                            DispatchQueue.main.async { completion(.failure(err)) }
                        }
                    }
                default:
                    break
                }
            }

            newListener.newConnectionHandler = { [weak self] conn in
                self?.handleNewConnection(conn)
            }

            self.listener = newListener
            newListener.start(queue: queue)
        } catch {
            if candidate < maxPort {
                tryBind(port: candidate + 1, maxPort: maxPort, identity: identity, completion: completion)
            } else {
                DispatchQueue.main.async { completion(.failure(error)) }
            }
        }
    }

    private func startHeartbeat() {
        heartbeatTimer?.cancel()
        let timer = DispatchSource.makeTimerSource(queue: queue)
        timer.schedule(deadline: .now() + 15, repeating: 15)
        timer.setEventHandler { [weak self] in
            self?.broadcastRawSSE(": ping\n\n")
            self?.purgeIdleUploadSessions()
        }
        timer.resume()
        heartbeatTimer = timer
    }

    private func purgeIdleUploadSessions() {
        let now = Date()
        let staleIDs = uploadSessions.compactMap { id, session in
            now.timeIntervalSince(session.lastActivity) > Self.uploadSessionIdleTimeout ? id : nil
        }
        for id in staleIDs {
            if let session = uploadSessions.removeValue(forKey: id) {
                try? session.fileHandle.close()
                try? FileManager.default.removeItem(at: session.tempFileURL)
            }
        }
    }

    func broadcastEvent(name: String, jsonObject: [String: Any]) {
        queue.async {
            guard let data = try? JSONSerialization.data(withJSONObject: jsonObject),
                  let jsonStr = String(data: data, encoding: .utf8) else { return }
            let payload = "event: \(name)\ndata: \(jsonStr)\n\n"
            self.broadcastRawSSE(payload)
        }
    }

    private func broadcastRawSSE(_ text: String) {
        guard !sseClients.isEmpty else { return }
        let data = Data(text.utf8)
        for (id, conn) in sseClients {
            conn.send(content: data, completion: .contentProcessed { [weak self] err in
                if err != nil {
                    self?.removeSSEClient(id: id)
                }
            })
        }
    }

    private func removeSSEClient(id: ObjectIdentifier) {
        cancelReadTimeout(id)
        activeConnections.removeValue(forKey: id)
        keepAlive.removeValue(forKey: id)
        if let conn = sseClients.removeValue(forKey: id) {
            conn.cancel()
            notifyClientCount()
        }
    }

    private func notifyClientCount() {
        let count = sseClients.count
        DispatchQueue.main.async { [weak self] in
            self?.delegate?.serverDidUpdateClientCount(count)
        }
    }

    private func armReadTimeout(_ conn: NWConnection) {
        let id = ObjectIdentifier(conn)
        readTimers[id]?.cancel()
        let timer = DispatchSource.makeTimerSource(queue: queue)
        timer.schedule(deadline: .now() + Self.readTimeoutSeconds)
        timer.setEventHandler { [weak self] in
            self?.close(conn)
        }
        timer.resume()
        readTimers[id] = timer
    }

    private func cancelReadTimeout(_ id: ObjectIdentifier) {
        readTimers.removeValue(forKey: id)?.cancel()
    }

    private func handleNewConnection(_ conn: NWConnection) {
        guard activeConnections.count < Self.maxConcurrentConnections else {
            conn.cancel()
            return
        }
        let id = ObjectIdentifier(conn)
        activeConnections[id] = conn
        conn.start(queue: queue)
        armReadTimeout(conn)
        readHTTPRequest(conn: conn, buffer: Data())
    }

    private static let headerSeparator = Data("\r\n\r\n".utf8)

    /// Reads request headers, then the body in one receive of exactly the missing byte count
    /// (no re-copying the buffer on every 64 KB piece).
    private func readHTTPRequest(conn: NWConnection, buffer: Data) {
        if let headerRange = buffer.range(of: Self.headerSeparator) {
            parseRequest(conn: conn, acc: buffer, headerRange: headerRange)
            return
        }
        conn.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self] data, _, isComplete, error in
            guard let self = self else { return }
            if error != nil { self.close(conn); return }
            var acc = buffer
            if let chunk = data { acc.append(chunk) }
            if acc.range(of: Self.headerSeparator) == nil {
                if acc.count > 65536 || isComplete { self.close(conn); return }
            }
            if acc.isEmpty && isComplete { self.close(conn); return }
            self.readHTTPRequest(conn: conn, buffer: acc)
        }
    }

    private func parseRequest(conn: NWConnection, acc: Data, headerRange: Range<Data.Index>) {
        let id = ObjectIdentifier(conn)
        keepAlive[id] = false
        guard let headerString = String(data: acc[acc.startIndex..<headerRange.lowerBound], encoding: .utf8) else {
            sendResponse(conn: conn, status: 400, body: Data("Bad Request".utf8))
            return
        }
        let lines = headerString.components(separatedBy: "\r\n")
        let parts = (lines.first ?? "").split(separator: " ", maxSplits: 2).map(String.init)
        guard parts.count >= 2 else {
            sendResponse(conn: conn, status: 400, body: Data("Bad Request".utf8))
            return
        }
        let method = parts[0].uppercased()
        let rawTarget = parts[1]
        let isHTTP11 = parts.count > 2 && parts[2].uppercased() == "HTTP/1.1"

        var headers: [String: String] = [:]
        for line in lines.dropFirst() {
            if let colon = line.firstIndex(of: ":") {
                let key = line[..<colon].trimmingCharacters(in: .whitespaces).lowercased()
                let val = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
                headers[key] = val
            }
        }

        let components = URLComponents(string: "https://localhost" + rawTarget)
        let path = components?.path ?? rawTarget
        let queryItems = components?.queryItems ?? []
        let queryDict = Dictionary(queryItems.compactMap { item in item.value.map { (item.name, $0) } }, uniquingKeysWith: { a, _ in a })

        // Verify auth token BEFORE reading request body for all protected endpoints
        if !isPublicEndpoint(method: method, path: path) {
            let bearer = extractBearer(headers: headers, queryDict: queryDict)
            guard crypto.verifyAuthToken(bearer) else {
                keepAlive[id] = false
                sendJSON(conn: conn, status: 401, object: ["error": "Yetkisiz erişim (anahtar eşleşmedi)"])
                return
            }
        }

        let contentLength = Int(headers["content-length"] ?? "0") ?? 0
        if contentLength < 0 || contentLength > 16 * 1024 * 1024 {
            sendResponse(conn: conn, status: 413, body: Data("Payload Too Large".utf8))
            return
        }
        let connHeader = headers["connection"]?.lowercased() ?? ""
        keepAlive[id] = isHTTP11 ? !connHeader.contains("close") : connHeader.contains("keep-alive")

        let bodyStart = headerRange.upperBound
        let have = acc.count - (bodyStart - acc.startIndex)
        if have >= contentLength {
            cancelReadTimeout(id)
            let body = Data(acc[bodyStart..<(bodyStart + contentLength)])
            routeRequest(conn: conn, method: method, path: path, body: body)
            return
        }

        var body = Data(capacity: contentLength)
        body.append(acc[bodyStart...])
        readBody(conn: conn, body: body, total: contentLength) { [weak self] full in
            self?.cancelReadTimeout(id)
            self?.routeRequest(conn: conn, method: method, path: path, body: full)
        }
    }

    private func isPublicEndpoint(method: String, path: String) -> Bool {
        if method == "OPTIONS" { return true }
        if method == "GET" && (path == "/" || path == "/index.html" || path == "/manifest.json" || path == "/icon.png" || path == "/api/ca.crt") {
            return true
        }
        return false
    }

    private func extractBearer(headers: [String: String], queryDict: [String: String]) -> String? {
        if let auth = headers["authorization"], auth.lowercased().hasPrefix("bearer ") {
            return String(auth.dropFirst(7)).trimmingCharacters(in: .whitespaces)
        }
        return queryDict["token"]
    }

    private func readBody(conn: NWConnection, body: Data, total: Int, done: @escaping (Data) -> Void) {
        let missing = total - body.count
        conn.receive(minimumIncompleteLength: missing, maximumLength: missing) { [weak self] data, _, isComplete, error in
            guard let self = self else { return }
            if error != nil { self.close(conn); return }
            var acc = body
            if let d = data { acc.append(d) }
            if acc.count >= total {
                done(acc)
            } else if isComplete {
                self.close(conn)
            } else {
                self.readBody(conn: conn, body: acc, total: total, done: done)
            }
        }
    }

    private func close(_ conn: NWConnection) {
        let id = ObjectIdentifier(conn)
        cancelReadTimeout(id)
        activeConnections.removeValue(forKey: id)
        keepAlive.removeValue(forKey: id)
        if sseClients.removeValue(forKey: id) != nil {
            notifyClientCount()
        }
        conn.cancel()
    }

    private func routeRequest(conn: NWConnection, method: String, path: String, body: Data) {
        if method == "OPTIONS" {
            sendResponse(conn: conn, status: 204, body: Data())
            return
        }

        // Public static web app & CA cert download (key stays in URL fragment #key=..., never sent to server)
        if method == "GET" && (path == "/" || path == "/index.html") {
            if let asset = delegate?.serverWebAsset(named: "index.html") {
                sendResponse(conn: conn, status: 200, contentType: asset.contentType, body: asset.data)
            } else {
                sendResponse(conn: conn, status: 404, body: Data("Web UI missing".utf8))
            }
            return
        }
        if method == "GET" && path == "/manifest.json" {
            if let asset = delegate?.serverWebAsset(named: "manifest.json") {
                sendResponse(conn: conn, status: 200, contentType: asset.contentType, body: asset.data)
            } else {
                sendResponse(conn: conn, status: 404, body: Data())
            }
            return
        }
        if method == "GET" && path == "/icon.png" {
            if let asset = delegate?.serverWebAsset(named: "icon.png") {
                sendResponse(conn: conn, status: 200, contentType: asset.contentType, body: asset.data)
            } else {
                sendResponse(conn: conn, status: 404, body: Data())
            }
            return
        }
        if method == "GET" && path == "/api/ca.crt" {
            if let data = try? Data(contentsOf: certManager.caCertURL) {
                sendResponse(conn: conn, status: 200, contentType: "application/x-x509-ca-cert", extraHeaders: ["Content-Disposition": "attachment; filename=\"BeamDropCA.crt\""], body: data)
            } else {
                sendResponse(conn: conn, status: 404, body: Data())
            }
            return
        }

        // Auth token was already verified in parseRequest before reading body.

        if method == "GET" && path == "/api/ping" {
            sendJSON(conn: conn, status: 200, object: [
                "ok": true,
                "host": Host.current().localizedName ?? "Mac",
                "fingerprint": crypto.fingerprint,
                "chunkSize": CryptoManager.chunkSize
            ])
            return
        }

        if method == "GET" && path == "/api/events" {
            openSSE(conn: conn)
            return
        }

        if method == "GET" && path == "/api/state" {
            handleGetState(conn: conn)
            return
        }

        if method == "POST" && path == "/api/clipboard" {
            handlePostClipboard(conn: conn, body: body)
            return
        }

        if method == "POST" && path == "/api/upload/init" {
            handleUploadInit(conn: conn, body: body)
            return
        }

        if method == "POST" && path.hasPrefix("/api/upload/chunk/") {
            let suffix = String(path.dropFirst("/api/upload/chunk/".count))
            let segs = suffix.split(separator: "/").map(String.init)
            if segs.count == 2, let chunkIndex = Int(segs[1]) {
                handleUploadChunk(conn: conn, uploadId: segs[0], chunkIndex: chunkIndex, body: body)
            } else {
                sendJSON(conn: conn, status: 400, object: ["error": "Geçersiz chunk yolu"])
            }
            return
        }

        if method == "POST" && path.hasPrefix("/api/upload/finish/") {
            let uploadId = String(path.dropFirst("/api/upload/finish/".count))
            handleUploadFinish(conn: conn, uploadId: uploadId)
            return
        }

        if method == "GET" && path.hasPrefix("/api/thumb/") {
            let offerId = String(path.dropFirst("/api/thumb/".count))
            if let jpeg = delegate?.serverThumbnail(offerId: offerId), let enc = try? crypto.encrypt(jpeg) {
                sendResponse(conn: conn, status: 200, contentType: "application/octet-stream", body: enc)
            } else {
                sendJSON(conn: conn, status: 404, object: ["error": "Önizleme yok"])
            }
            return
        }

        if method == "GET" && path.hasPrefix("/api/download/") {
            let suffix = String(path.dropFirst("/api/download/".count))
            let segs = suffix.split(separator: "/").map(String.init)
            if segs.count == 2, let chunkIndex = Int(segs[1]) {
                handleDownloadChunk(conn: conn, fileId: segs[0], chunkIndex: chunkIndex)
            } else {
                sendJSON(conn: conn, status: 400, object: ["error": "Geçersiz indirme yolu"])
            }
            return
        }

        sendJSON(conn: conn, status: 404, object: ["error": "Bulunamadı"])
    }

    private func openSSE(conn: NWConnection) {
        let header = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nCache-Control: no-cache\r\nConnection: keep-alive\r\n\r\n: connected\n\n"
        let id = ObjectIdentifier(conn)
        cancelReadTimeout(id)
        keepAlive.removeValue(forKey: id)
        sseClients[id] = conn
        notifyClientCount()

        conn.stateUpdateHandler = { [weak self] state in
            switch state {
            case .cancelled, .failed:
                self?.removeSSEClient(id: id)
            default:
                break
            }
        }

        // Monitor read side so client disconnect is noticed immediately
        monitorSSEDisconnect(conn: conn, id: id)

        conn.send(content: Data(header.utf8), completion: .contentProcessed { [weak self] err in
            if err != nil {
                self?.removeSSEClient(id: id)
            }
        })
    }

    private func monitorSSEDisconnect(conn: NWConnection, id: ObjectIdentifier) {
        conn.receive(minimumIncompleteLength: 1, maximumLength: 1024) { [weak self] _, _, isComplete, error in
            if isComplete || error != nil {
                self?.removeSSEClient(id: id)
            } else {
                self?.monitorSSEDisconnect(conn: conn, id: id)
            }
        }
    }

    private func handleGetState(conn: NWConnection) {
        let offers = delegate?.serverOutgoingOffers() ?? []
        var serializedOffers: [[String: Any]] = []
        for offer in offers {
            let metaDict: [String: Any] = ["name": offer.filename, "mime": offer.mimeType, "clip": offer.fromClipboard]
            if let metaData = try? JSONSerialization.data(withJSONObject: metaDict),
               let metaStr = String(data: metaData, encoding: .utf8),
               let encMeta = try? crypto.encryptString(metaStr) {
                serializedOffers.append([
                    "id": offer.id,
                    "encMeta": encMeta,
                    "size": offer.fileSize,
                    "totalChunks": offer.totalChunks,
                    "timestamp": offer.createdAt.timeIntervalSince1970
                ])
            }
        }

        var responseObj: [String: Any] = [
            "offers": serializedOffers,
            "host": Host.current().localizedName ?? "Mac",
            "fingerprint": crypto.fingerprint,
            "chunkSize": CryptoManager.chunkSize
        ]
        let history = delegate?.serverClipboardHistory() ?? []
        responseObj["clipboards"] = history.map { ["id": $0.id, "encText": $0.encText, "timestamp": $0.timestamp] }
        if let clip = delegate?.serverLatestClipboardEvent() {
            responseObj["clipboard"] = [
                "id": clip.id,
                "encText": clip.encText,
                "timestamp": clip.timestamp
            ]
        }
        sendJSON(conn: conn, status: 200, object: responseObj)
    }

    private func handlePostClipboard(conn: NWConnection, body: Data) {
        guard let json = try? JSONSerialization.jsonObject(with: body) as? [String: Any],
              let encText = json["encText"] as? String else {
            sendJSON(conn: conn, status: 400, object: ["error": "Geçersiz veri"])
            return
        }
        do {
            let text = try crypto.decryptString(base64: encText)
            DispatchQueue.main.async { [weak self] in
                self?.delegate?.serverDidReceiveClipboard(text: text)
            }
            sendJSON(conn: conn, status: 200, object: ["ok": true])
        } catch {
            sendJSON(conn: conn, status: 400, object: ["error": "Şifre çözme başarısız"])
        }
    }

    private func handleUploadInit(conn: NWConnection, body: Data) {
        purgeIdleUploadSessions()
        guard uploadSessions.count < Self.maxUploadSessions else {
            sendJSON(conn: conn, status: 429, object: ["error": "Çok fazla eşzamanlı yükleme oturumu"])
            return
        }
        guard let json = try? JSONSerialization.jsonObject(with: body) as? [String: Any],
              let encMeta = json["encMeta"] as? String,
              let size = (json["size"] as? NSNumber)?.int64Value,
              let totalChunks = json["totalChunks"] as? Int,
              size >= 0 else {
            sendJSON(conn: conn, status: 400, object: ["error": "Geçersiz yükleme bilgisi"])
            return
        }
        guard size <= Self.maxUploadFileSize else {
            sendJSON(conn: conn, status: 413, object: ["error": "Dosya boyutu üst sınırı aşıldı"])
            return
        }
        let expectedChunks = max(1, Int((size + Int64(CryptoManager.chunkSize) - 1) / Int64(CryptoManager.chunkSize)))
        guard totalChunks == expectedChunks else {
            sendJSON(conn: conn, status: 400, object: ["error": "Parça sayısı dosya boyutuyla tutarsız"])
            return
        }

        do {
            let metaStr = try crypto.decryptString(base64: encMeta)
            guard let metaData = metaStr.data(using: .utf8),
                  let meta = try JSONSerialization.jsonObject(with: metaData) as? [String: Any],
                  let rawName = meta["name"] as? String else {
                sendJSON(conn: conn, status: 400, object: ["error": "Metadata okunamadı"])
                return
            }
            let mime = (meta["mime"] as? String) ?? "application/octet-stream"
            let cleanName = MimeTypeHelper.sanitizedFilename(rawName)
            let uploadId = UUID().uuidString
            let tempURL = incomingTempDir.appendingPathComponent("\(uploadId).part")
            FileManager.default.createFile(atPath: tempURL.path, contents: nil)
            let fh = try FileHandle(forWritingTo: tempURL)

            let session = IncomingUploadSession(
                id: uploadId,
                filename: cleanName,
                mimeType: mime,
                expectedSize: size,
                totalChunks: totalChunks,
                tempFileURL: tempURL,
                receivedChunks: [],
                fileHandle: fh
            )
            uploadSessions[uploadId] = session
            sendJSON(conn: conn, status: 200, object: ["uploadId": uploadId])
        } catch {
            sendJSON(conn: conn, status: 400, object: ["error": "Metadata şifresi çözülemedi"])
        }
    }

    private func handleUploadChunk(conn: NWConnection, uploadId: String, chunkIndex: Int, body: Data) {
        guard let session = uploadSessions[uploadId], chunkIndex >= 0, chunkIndex < max(session.totalChunks, 1) else {
            sendJSON(conn: conn, status: 404, object: ["error": "Yükleme oturumu bulunamadı"])
            return
        }
        let fd = session.fileHandle.fileDescriptor
        work.async { [weak self] in
            guard let self = self else { return }
            var ok = false
            if let plain = try? self.crypto.decrypt(body) {
                let offset = off_t(chunkIndex) * off_t(CryptoManager.chunkSize)
                let written = plain.withUnsafeBytes { pwrite(fd, $0.baseAddress, plain.count, offset) }
                ok = written == plain.count
            }
            self.queue.async {
                if ok {
                    self.uploadSessions[uploadId]?.receivedChunks.insert(chunkIndex)
                    self.uploadSessions[uploadId]?.lastActivity = Date()
                    self.sendJSON(conn: conn, status: 200, object: ["ok": true])
                } else {
                    self.sendJSON(conn: conn, status: 400, object: ["error": "Parça şifresi çözülemedi"])
                }
            }
        }
    }

    private func handleUploadFinish(conn: NWConnection, uploadId: String) {
        guard let session = uploadSessions.removeValue(forKey: uploadId) else {
            sendJSON(conn: conn, status: 404, object: ["error": "Oturum bulunamadı"])
            return
        }

        try? session.fileHandle.synchronize()
        try? session.fileHandle.close()

        let destURL = uniqueDestinationURL(for: session.filename)
        do {
            try FileManager.default.moveItem(at: session.tempFileURL, to: destURL)
            let actualSize = (try? FileManager.default.attributesOfItem(atPath: destURL.path)[.size] as? Int64) ?? session.expectedSize
            DispatchQueue.main.async { [weak self] in
                self?.delegate?.serverDidReceiveFile(at: destURL, filename: destURL.lastPathComponent, size: actualSize, mimeType: session.mimeType)
            }
            sendJSON(conn: conn, status: 200, object: ["ok": true, "savedAs": destURL.lastPathComponent])
        } catch {
            try? FileManager.default.removeItem(at: session.tempFileURL)
            sendJSON(conn: conn, status: 500, object: ["error": "Dosya kaydedilemedi"])
        }
    }

    private func handleDownloadChunk(conn: NWConnection, fileId: String, chunkIndex: Int) {
        let offers = delegate?.serverOutgoingOffers() ?? []
        guard let offer = offers.first(where: { $0.id == fileId }), chunkIndex >= 0 else {
            sendJSON(conn: conn, status: 404, object: ["error": "Dosya bulunamadı"])
            return
        }
        work.async { [weak self] in
            guard let self = self else { return }
            let encrypted: Data? = autoreleasepool {
                guard let fh = try? FileHandle(forReadingFrom: offer.fileURL) else { return nil }
                defer { try? fh.close() }
                let offset = UInt64(chunkIndex) * UInt64(CryptoManager.chunkSize)
                guard (try? fh.seek(toOffset: offset)) != nil else { return nil }
                let plain = (try? fh.read(upToCount: CryptoManager.chunkSize)) ?? Data()
                return try? self.crypto.encrypt(plain)
            }
            self.queue.async {
                if let encrypted = encrypted {
                    self.sendResponse(conn: conn, status: 200, contentType: "application/octet-stream", body: encrypted)
                } else {
                    self.sendJSON(conn: conn, status: 500, object: ["error": "Dosya okunamadı"])
                }
            }
        }
    }

    private func uniqueDestinationURL(for filename: String) -> URL {
        var candidate = downloadsDir.appendingPathComponent(filename)
        if !FileManager.default.fileExists(atPath: candidate.path) {
            return candidate
        }
        let stem = (filename as NSString).deletingPathExtension
        let ext = (filename as NSString).pathExtension
        var index = 1
        while FileManager.default.fileExists(atPath: candidate.path) {
            let numbered = ext.isEmpty ? "\(stem) (\(index))" : "\(stem) (\(index)).\(ext)"
            candidate = downloadsDir.appendingPathComponent(numbered)
            index += 1
        }
        return candidate
    }

    private func sendJSON(conn: NWConnection, status: Int, object: [String: Any]) {
        let data = (try? JSONSerialization.data(withJSONObject: object)) ?? Data("{}".utf8)
        sendResponse(conn: conn, status: status, contentType: "application/json; charset=utf-8", body: data)
    }

    private func sendResponse(conn: NWConnection, status: Int, contentType: String = "text/plain; charset=utf-8", extraHeaders: [String: String] = [:], body: Data) {
        let reason: String
        switch status {
        case 200: reason = "OK"
        case 204: reason = "No Content"
        case 400: reason = "Bad Request"
        case 401: reason = "Unauthorized"
        case 404: reason = "Not Found"
        case 413: reason = "Payload Too Large"
        case 429: reason = "Too Many Requests"
        default: reason = "Error"
        }

        let id = ObjectIdentifier(conn)
        // Body was fully read for everything except malformed/oversized/unauthorized requests, so the connection can be reused.
        let reuse = (keepAlive.removeValue(forKey: id) ?? false) && status != 400 && status != 401 && status != 413
        var headerLines = [
            "HTTP/1.1 \(status) \(reason)",
            "Content-Type: \(contentType)",
            "Content-Length: \(body.count)",
            "Cache-Control: no-store",
            "Connection: \(reuse ? "keep-alive" : "close")",
            "Access-Control-Allow-Headers: Authorization, Content-Type",
            "Access-Control-Allow-Methods: GET, POST, OPTIONS"
        ]
        for (k, v) in extraHeaders {
            headerLines.append("\(k): \(v)")
        }
        let headerString = headerLines.joined(separator: "\r\n") + "\r\n\r\n"
        var full = Data(headerString.utf8)
        full.append(body)

        conn.send(content: full, completion: .contentProcessed { [weak self] err in
            guard let self = self else { conn.cancel(); return }
            if reuse && err == nil {
                self.armReadTimeout(conn)
                self.readHTTPRequest(conn: conn, buffer: Data())
            } else {
                self.close(conn)
            }
        })
    }
}
