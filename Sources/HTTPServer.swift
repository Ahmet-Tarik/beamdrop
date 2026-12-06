import Foundation
import Network

protocol HTTPServerDelegate: AnyObject {
    func serverDidRotatePairingKey()
    func serverDidUpdateClientCount(_ count: Int)
    func serverDidUpdateClients(_ clients: [ConnectedClientInfo])
    func serverDidReceiveClipboard(text: String)
    func serverDidStartUpload(id: String, filename: String, size: Int64, totalChunks: Int, mimeType: String, fromClipboard: Bool)
    func serverDidUpdateUploadProgress(id: String, receivedBytes: Int64)
    func serverDidCancelUpload(id: String)
    func serverDidReceiveFile(id: String, at url: URL, filename: String, size: Int64, mimeType: String, fromClipboard: Bool)
    func serverDidReceiveFile(at url: URL, filename: String, size: Int64, mimeType: String)
    func serverDidServeDownloadChunk(offerId: String, chunkIndex: Int, totalChunks: Int, startedAt: TimeInterval)
    func serverOutgoingOffers() -> [OutgoingFileOffer]
    func serverLatestClipboardEvent() -> (id: String, encText: String, timestamp: TimeInterval)?
    func serverWebAsset(named name: String) -> (data: Data, contentType: String)?
    func serverClipboardHistory() -> [(id: String, encText: String, timestamp: TimeInterval)]
    func serverThumbnail(offerId: String) -> Data?
}

extension HTTPServerDelegate {
    func serverDidRotatePairingKey() {}
    func serverDidUpdateClients(_ clients: [ConnectedClientInfo]) {}
    func serverDidStartUpload(id: String, filename: String, size: Int64, totalChunks: Int, mimeType: String, fromClipboard: Bool) {}
    func serverDidUpdateUploadProgress(id: String, receivedBytes: Int64) {}
    func serverDidCancelUpload(id: String) {}
    func serverDidReceiveFile(id: String, at url: URL, filename: String, size: Int64, mimeType: String, fromClipboard: Bool) {
        serverDidReceiveFile(at: url, filename: filename, size: size, mimeType: mimeType)
    }
    func serverDidReceiveFile(at url: URL, filename: String, size: Int64, mimeType: String) {}
    func serverDidServeDownloadChunk(offerId: String, chunkIndex: Int, totalChunks: Int, startedAt: TimeInterval) {}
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

    private static let maxConcurrentConnections = 64
    private static let maxSSEClients = 16
    private static let readTimeoutSeconds: TimeInterval = 30
    private static let maxUploadSessions = 8
    private static let maxUploadFileSize: Int64 = 10 * 1024 * 1024 * 1024 // 10 GB
    private static let uploadSessionIdleTimeout: TimeInterval = 600 // 10 min

    private var listener: NWListener?
    private(set) var port: UInt16 = 8443
    private var activeConnections: [ObjectIdentifier: NWConnection] = [:]
    private var readTimers: [ObjectIdentifier: DispatchSourceTimer] = [:]
    private var sseClients: [ObjectIdentifier: (conn: NWConnection, info: ConnectedClientInfo)] = [:]
    private var uploadSessions: [String: IncomingUploadSession] = [:]
    private var heartbeatTimer: DispatchSourceTimer?
    private var bindGeneration: UInt64 = 0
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
        cleanupOrphanedIncomingFiles()
    }

    func start(preferredPort: UInt16 = 8443, completion: @escaping (Result<UInt16, Error>) -> Void) {
        queue.async {
            let wasRunning = self.listener != nil
            self.bindGeneration &+= 1
            let gen = self.bindGeneration
            self.stopInternal()
            let currentIP = NetworkHelper.localIPv4Address()
            do {
                let identity = try self.certManager.ensureTLSIdentity(currentIP: currentIP)
                let startBind = {
                    guard self.bindGeneration == gen else { return }
                    self.tryBind(
                        port: preferredPort,
                        preferredPort: preferredPort,
                        maxPort: preferredPort + 12,
                        preferredRetriesLeft: 1,
                        identity: identity,
                        generation: gen,
                        completion: completion
                    )
                }
                if wasRunning {
                    // Give NWListener teardown a brief moment so preferredPort doesn't drift to +1.
                    self.queue.asyncAfter(deadline: .now() + 0.12, execute: startBind)
                } else {
                    startBind()
                }
            } catch {
                DispatchQueue.main.async { completion(.failure(error)) }
            }
        }
    }

    func stop() {
        queue.async {
            self.bindGeneration &+= 1
            self.stopInternal()
        }
    }

    func rotatePairingKey() {
        queue.async { self.rotatePairingKeyOnQueue() }
    }

    private func rotatePairingKeyOnQueue() {
        crypto.rotateKey()
        for entry in sseClients.values { entry.conn.cancel() }
        sseClients.removeAll()
        notifyClientCount()

        let sessions = Array(uploadSessions.values)
        uploadSessions.removeAll()
        for session in sessions { abortSession(session, notifyDelegate: true) }
        listener?.service = makeBonjourService()
        DispatchQueue.main.async { [weak self] in self?.delegate?.serverDidRotatePairingKey() }
    }

    private func cleanupOrphanedIncomingFiles() {
        guard let items = try? FileManager.default.contentsOfDirectory(at: incomingTempDir, includingPropertiesForKeys: nil) else {
            return
        }
        for url in items where url.pathExtension == "part" {
            try? FileManager.default.removeItem(at: url)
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
        for (_, entry) in sseClients {
            entry.conn.cancel()
        }
        sseClients.removeAll()
        let sessions = Array(uploadSessions.values)
        uploadSessions.removeAll()
        for session in sessions {
            abortSession(session, notifyDelegate: false)
        }
        listener?.cancel()
        listener = nil
        notifyClientCount()
    }

    private func abortSession(_ session: IncomingUploadSession, notifyDelegate: Bool) {
        session.isClosed = true
        if let pendingConn = session.pendingFinishConn {
            session.pendingFinishConn = nil
            sendJSON(conn: pendingConn, status: 409, object: ["error": "Yükleme iptal edildi"])
        }
        if session.inFlightWrites == 0 {
            try? session.fileHandle.close()
            try? FileManager.default.removeItem(at: session.tempFileURL)
        } else {
            session.pendingCancel = true
        }
        if notifyDelegate {
            let id = session.id
            DispatchQueue.main.async { [weak self] in
                self?.delegate?.serverDidCancelUpload(id: id)
            }
        }
    }

    private func makeBonjourService() -> NWListener.Service {
        var txt = NWTXTRecord()
        txt["fp"] = crypto.fingerprint
        if let ca = certManager.caFingerprintBase64URL, !ca.isEmpty {
            txt["ca"] = String(ca.prefix(16))
        }
        txt["v"] = "1.1"
        let hostName = Host.current().localizedName ?? "BeamDrop"
        return NWListener.Service(name: hostName, type: "_beamdrop._tcp", domain: nil, txtRecord: txt)
    }

    private func tryBind(
        port candidate: UInt16,
        preferredPort: UInt16,
        maxPort: UInt16,
        preferredRetriesLeft: Int,
        identity: sec_identity_t,
        generation: UInt64,
        completion: @escaping (Result<UInt16, Error>) -> Void
    ) {
        guard generation == bindGeneration else { return }

        let tlsOptions = NWProtocolTLS.Options()
        sec_protocol_options_set_local_identity(tlsOptions.securityProtocolOptions, identity)
        sec_protocol_options_add_tls_application_protocol(tlsOptions.securityProtocolOptions, "http/1.1")

        let tcpOptions = NWProtocolTCP.Options()
        tcpOptions.noDelay = true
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
            newListener.service = makeBonjourService()
            var didResolve = false

            newListener.stateUpdateHandler = { [weak self] state in
                guard let self = self, generation == self.bindGeneration else { return }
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
                        if candidate == preferredPort && preferredRetriesLeft > 0 {
                            self.queue.asyncAfter(deadline: .now() + 0.15) {
                                self.tryBind(
                                    port: preferredPort,
                                    preferredPort: preferredPort,
                                    maxPort: maxPort,
                                    preferredRetriesLeft: preferredRetriesLeft - 1,
                                    identity: identity,
                                    generation: generation,
                                    completion: completion
                                )
                            }
                        } else if candidate < maxPort {
                            self.tryBind(
                                port: candidate + 1,
                                preferredPort: preferredPort,
                                maxPort: maxPort,
                                preferredRetriesLeft: 0,
                                identity: identity,
                                generation: generation,
                                completion: completion
                            )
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
                tryBind(
                    port: candidate + 1,
                    preferredPort: preferredPort,
                    maxPort: maxPort,
                    preferredRetriesLeft: 0,
                    identity: identity,
                    generation: generation,
                    completion: completion
                )
            } else {
                DispatchQueue.main.async { completion(.failure(error)) }
            }
        }
    }

    private func startHeartbeat() {
        heartbeatTimer?.cancel()
        let timer = DispatchSource.makeTimerSource(queue: queue)
        timer.schedule(deadline: .now() + 10, repeating: 10)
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
                abortSession(session, notifyDelegate: true)
            }
        }
    }

    private var remoteURL: URL?

    func setRemoteURL(_ url: URL?) {
        queue.async {
            guard self.remoteURL != url else { return }
            self.remoteURL = url
            self.broadcastEvent(name: "remote_url", jsonObject: ["url": url?.absoluteString ?? ""])
        }
    }

    func broadcastEvent(name: String, jsonObject: [String: Any]) {
        queue.async {
            self.broadcastRawSSE(self.eventText(name, jsonObject))
        }
    }

    private func eventText(_ name: String, _ object: [String: Any]) -> String {
        guard let data = try? JSONSerialization.data(withJSONObject: object) else { return "" }
        return "event: \(name)\ndata: \(String(decoding: data, as: UTF8.self))\n\n"
    }

    private func chunk(_ text: String) -> Data {
        Data("\(String(text.utf8.count, radix: 16))\r\n\(text)\r\n".utf8)
    }

    private func broadcastRawSSE(_ text: String) {
        guard !sseClients.isEmpty, !text.isEmpty else { return }
        let data = chunk(text)
        for (id, entry) in sseClients {
            entry.conn.send(content: data, completion: .contentProcessed { [weak self] err in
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
        if let entry = sseClients.removeValue(forKey: id) {
            entry.conn.cancel()
            notifyClientCount()
        }
    }

    private var clients: [ConnectedClientInfo] {
        sseClients.values.map(\.info).sorted { $0.connectedAt < $1.connectedAt }
    }

    func kickClient(id: String) {
        queue.async { _ = self.kickClientOnQueue(id: id) }
    }

    private func kickClientOnQueue(id: String) -> Bool {
        guard let key = sseClients.first(where: { $0.value.info.id == id })?.key,
              let entry = sseClients.removeValue(forKey: key) else { return false }
        let event = eventText("kicked", ["id": id, "reason": "Bağlantı sonlandırıldı"])
        entry.conn.send(content: chunk(event) + Data("0\r\n\r\n".utf8), contentContext: .finalMessage,
                        completion: .contentProcessed { _ in entry.conn.cancel() })
        notifyClientCount()
        return true
    }

    private func notifyClientCount() {
        let devices = clients
        broadcastRawSSE(eventText("clients", ["clients": devices.map(\.json)]))
        let count = devices.count
        DispatchQueue.main.async { [weak self] in
            self?.delegate?.serverDidUpdateClientCount(count)
            self?.delegate?.serverDidUpdateClients(devices)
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

    /// Parse and authenticate headers before reserving space for the remaining body.
    private func readHTTPRequest(conn: NWConnection, buffer: Data) {
        if let headerRange = buffer.range(of: Self.headerSeparator) {
            parseRequest(conn: conn, acc: buffer, headerRange: headerRange)
            return
        }
        conn.receive(minimumIncompleteLength: 1, maximumLength: 1_048_576) { [weak self] data, _, isComplete, error in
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
        guard headerRange.lowerBound <= 65536, let headerString = String(data: acc[acc.startIndex..<headerRange.lowerBound], encoding: .utf8) else {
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
            routeRequest(conn: conn, method: method, path: path, headers: headers, queryDict: queryDict, body: body)
            return
        }

        let headerEnd = bodyStart
        var acc = acc
        acc.reserveCapacity(headerEnd + contentLength)
        func receiveRemaining() {
            let remaining = headerEnd + contentLength - acc.count
            let length = min(remaining, 1_048_576)
            conn.receive(minimumIncompleteLength: length, maximumLength: length) { [weak self] data, _, complete, error in
                guard let self else { return }
                guard error == nil, let data, !data.isEmpty else { self.close(conn); return }
                acc.append(data)
                if acc.count == headerEnd + contentLength {
                    self.cancelReadTimeout(id)
                    self.routeRequest(conn: conn, method: method, path: path, headers: headers,
                                      queryDict: queryDict, body: Data(acc[headerEnd...]))
                } else if complete { self.close(conn) }
                else { receiveRemaining() }
            }
        }
        receiveRemaining()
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

    private func extractDeviceName(headers: [String: String], queryDict: [String: String]) -> String {
        let raw = queryDict["device"] ?? headers["x-beamdrop-device"] ?? ""
        let noControls = String(raw.unicodeScalars.filter { $0.value >= 0x20 && $0.value != 0x7F })
        let trimmed = noControls.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty { return "Cihaz" }
        return trimmed.count > 40 ? String(trimmed.prefix(40)) : trimmed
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

    private static let webCSP = "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' blob: data:; media-src 'self' blob:; connect-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'"

    private func routeRequest(
        conn: NWConnection,
        method: String,
        path: String,
        headers: [String: String],
        queryDict: [String: String],
        body: Data
    ) {
        if method == "OPTIONS" {
            sendResponse(conn: conn, status: 204, body: Data())
            return
        }

        // Public static web app & CA cert download (key stays in URL fragment #key=..., never sent to server)
        if method == "GET" && (path == "/" || path == "/index.html") {
            if let asset = delegate?.serverWebAsset(named: "index.html") {
                sendResponse(
                    conn: conn,
                    status: 200,
                    contentType: asset.contentType,
                    extraHeaders: ["Content-Security-Policy": Self.webCSP],
                    body: asset.data
                )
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
                sendResponse(
                    conn: conn,
                    status: 200,
                    contentType: "application/x-x509-ca-cert",
                    extraHeaders: ["Content-Disposition": "attachment; filename=\"BeamDropCA.crt\""],
                    body: data
                )
            } else {
                sendResponse(conn: conn, status: 404, body: Data())
            }
            return
        }

        // Auth token was already verified in parseRequest before reading body.

        if method == "GET" && path == "/api/ping" {
            sendJSON(conn: conn, status: 200, object: [
                "ok": true,
                "version": "1.1",
                "remoteUrl": remoteURL?.absoluteString ?? "",
                "host": Host.current().localizedName ?? "Mac",
                "fingerprint": crypto.fingerprint,
                "chunkSize": CryptoManager.chunkSize
            ])
            return
        }

        if method == "GET" && path == "/api/events" {
            let device = extractDeviceName(headers: headers, queryDict: queryDict)
            let remote = ["cf-ray", "cf-connecting-ip", "x-forwarded-for"].contains { headers[$0] != nil }
            openSSE(conn: conn, device: device, via: remote ? "remote" : "lan")
            return
        }

        if method == "GET" && path == "/api/clients" {
            sendJSON(conn: conn, status: 200, object: ["clients": clients.map(\.json)])
            return
        }

        if method == "POST" && path == "/api/clients/kick-all" {
            rotatePairingKeyOnQueue()
            sendJSON(conn: conn, status: 200, object: ["ok": true])
            return
        }

        let kickPrefix = "/api/clients/kick/"
        if method == "POST" && path.hasPrefix(kickPrefix) {
            let found = kickClientOnQueue(id: String(path.dropFirst(kickPrefix.count)))
            sendJSON(conn: conn, status: found ? 200 : 404, object: ["ok": found])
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

        if method == "POST" && path.hasPrefix("/api/upload/cancel/") {
            let uploadId = String(path.dropFirst("/api/upload/cancel/".count))
            handleUploadCancel(conn: conn, uploadId: uploadId)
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

    private func openSSE(conn: NWConnection, device: String, via: String) {
        let id = ObjectIdentifier(conn)
        guard sseClients.count < Self.maxSSEClients else {
            sendJSON(conn: conn, status: 429, object: ["error": "Çok fazla SSE bağlantısı"])
            return
        }

        let header = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nCache-Control: no-cache\r\nConnection: keep-alive\r\nTransfer-Encoding: chunked\r\nX-Accel-Buffering: no\r\nX-Content-Type-Options: nosniff\r\n\r\n"
        cancelReadTimeout(id)
        // Promote out of short-lived activeConnections so long-lived SSE sockets don't starve file chunk transfers.
        activeConnections.removeValue(forKey: id)
        keepAlive.removeValue(forKey: id)
        sseClients[id] = (conn, ConnectedClientInfo(id: UUID().uuidString, name: device, via: via,
                                                    connectedAt: Date().timeIntervalSince1970))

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

        conn.send(content: Data(header.utf8) + chunk(": connected\n\n"), completion: .contentProcessed { [weak self] err in
            if err != nil {
                self?.removeSSEClient(id: id)
            }
        })
        notifyClientCount()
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
        let serializedOffers: [[String: Any]] = offers.map { offer in
            [
                "id": offer.id,
                "encMeta": offer.encMeta,
                "size": offer.fileSize,
                "totalChunks": offer.totalChunks,
                "timestamp": offer.createdAt.timeIntervalSince1970
            ]
        }

        var responseObj: [String: Any] = [
            "version": "1.1",
            "remoteUrl": remoteURL?.absoluteString ?? "",
            "offers": serializedOffers,
            "clients": clients.map(\.json),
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
            let fromClip = (meta["clip"] as? Bool) ?? false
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
                fromClipboard: fromClip,
                fileHandle: fh
            )
            uploadSessions[uploadId] = session
            DispatchQueue.main.async { [weak self] in
                self?.delegate?.serverDidStartUpload(
                    id: uploadId,
                    filename: cleanName,
                    size: size,
                    totalChunks: totalChunks,
                    mimeType: mime,
                    fromClipboard: fromClip
                )
            }
            sendJSON(conn: conn, status: 200, object: ["uploadId": uploadId])
        } catch {
            sendJSON(conn: conn, status: 400, object: ["error": "Metadata şifresi çözülemedi"])
        }
    }

    private func handleUploadChunk(conn: NWConnection, uploadId: String, chunkIndex: Int, body: Data) {
        guard let session = uploadSessions[uploadId],
              !session.isClosed,
              chunkIndex >= 0,
              chunkIndex < max(session.totalChunks, 1) else {
            sendJSON(conn: conn, status: 404, object: ["error": "Yükleme oturumu bulunamadı"])
            return
        }
        session.inFlightWrites += 1
        let fd = session.fileHandle.fileDescriptor
        let expectedSize = session.expectedSize
        let totalChunks = session.totalChunks
        work.async { [weak self] in
            guard let self = self else { return }
            var ok = false
            var errorMessage = "Parça şifresi çözülemedi"
            if let plain = try? self.crypto.decrypt(body) {
                let expectedPlainCount: Int
                if expectedSize == 0 {
                    expectedPlainCount = (chunkIndex == 0 && totalChunks == 1) ? 0 : -1
                } else if chunkIndex < totalChunks - 1 {
                    expectedPlainCount = CryptoManager.chunkSize
                } else if chunkIndex == totalChunks - 1 {
                    let rem = expectedSize - Int64(totalChunks - 1) * Int64(CryptoManager.chunkSize)
                    expectedPlainCount = (rem > 0 && rem <= Int64(CryptoManager.chunkSize)) ? Int(rem) : -1
                } else {
                    expectedPlainCount = -1
                }

                if plain.count != expectedPlainCount {
                    errorMessage = "Parça boyutu beklenenle uyuşmuyor"
                } else if plain.isEmpty {
                    ok = true
                } else {
                    let offsetInt64 = Int64(chunkIndex) * Int64(CryptoManager.chunkSize)
                    ok = plain.withUnsafeBytes { rawBuf in
                        guard let base = rawBuf.baseAddress else { return false }
                        var writtenTotal = 0
                        while writtenTotal < plain.count {
                            let n = pwrite(
                                fd,
                                base.advanced(by: writtenTotal),
                                plain.count - writtenTotal,
                                off_t(offsetInt64) + off_t(writtenTotal)
                            )
                            if n < 0 {
                                if errno == EINTR { continue }
                                return false
                            }
                            if n == 0 { return false }
                            writtenTotal += n
                        }
                        return true
                    }
                    if !ok { errorMessage = "Parça diske yazılamadı" }
                }
            }
            self.queue.async { [weak self] in
                guard let self = self else { return }
                session.inFlightWrites -= 1
                if session.pendingCancel {
                    if session.inFlightWrites == 0 {
                        try? session.fileHandle.close()
                        try? FileManager.default.removeItem(at: session.tempFileURL)
                    }
                    self.sendJSON(conn: conn, status: 404, object: ["error": "Yükleme iptal edildi"])
                    return
                }
                if ok && !session.isClosed {
                    if session.receivedChunks.insert(chunkIndex).inserted {
                        let chunkSize = Int64(CryptoManager.chunkSize)
                        session.receivedBytes += min(chunkSize, expectedSize - Int64(chunkIndex) * chunkSize)
                    }
                    session.lastActivity = Date()
                    let received = session.receivedChunks.count
                    let total = session.totalChunks
                    let receivedBytes = session.receivedBytes
                    DispatchQueue.main.async { [weak self] in
                        self?.delegate?.serverDidUpdateUploadProgress(id: uploadId, receivedBytes: receivedBytes)
                    }
                    self.sendJSON(conn: conn, status: 200, object: [
                        "ok": true,
                        "received": received,
                        "total": total
                    ])
                } else if !session.isClosed {
                    self.sendJSON(conn: conn, status: 400, object: ["error": errorMessage])
                } else {
                    self.sendJSON(conn: conn, status: 404, object: ["error": "Yükleme oturumu kapalı"])
                }

                if let finishConn = session.pendingFinishConn, session.inFlightWrites == 0 {
                    session.pendingFinishConn = nil
                    self.completeUploadFinish(conn: finishConn, session: session)
                }
            }
        }
    }

    private func handleUploadFinish(conn: NWConnection, uploadId: String) {
        guard let session = uploadSessions[uploadId], !session.isClosed else {
            sendJSON(conn: conn, status: 404, object: ["error": "Oturum bulunamadı"])
            return
        }
        if session.inFlightWrites > 0 {
            if session.pendingFinishConn != nil {
                sendJSON(conn: conn, status: 409, object: ["error": "Tamamlama zaten sürüyor"])
                return
            }
            session.pendingFinishConn = conn
            return
        }
        completeUploadFinish(conn: conn, session: session)
    }

    private func completeUploadFinish(conn: NWConnection, session: IncomingUploadSession) {
        guard !session.isClosed else {
            sendJSON(conn: conn, status: 404, object: ["error": "Oturum bulunamadı"])
            return
        }
        if session.receivedChunks.count < session.totalChunks {
            let missing = (0..<session.totalChunks).filter { !session.receivedChunks.contains($0) }
            session.lastActivity = Date()
            sendJSON(conn: conn, status: 409, object: [
                "error": "Eksik parçalar var",
                "missingChunks": missing
            ])
            return
        }

        session.isClosed = true
        uploadSessions.removeValue(forKey: session.id)
        try? session.fileHandle.synchronize()
        try? session.fileHandle.close()

        let actualSize = (try? FileManager.default.attributesOfItem(atPath: session.tempFileURL.path)[.size] as? Int64) ?? 0
        guard actualSize == session.expectedSize else {
            try? FileManager.default.removeItem(at: session.tempFileURL)
            let id = session.id
            DispatchQueue.main.async { [weak self] in
                self?.delegate?.serverDidCancelUpload(id: id)
            }
            sendJSON(conn: conn, status: 400, object: ["error": "Dosya boyutu uyuşmuyor"])
            return
        }

        let destURL = uniqueDestinationURL(for: session.filename)
        do {
            try FileManager.default.moveItem(at: session.tempFileURL, to: destURL)
            let id = session.id
            let mime = session.mimeType
            let fromClip = session.fromClipboard
            DispatchQueue.main.async { [weak self] in
                self?.delegate?.serverDidReceiveFile(
                    id: id,
                    at: destURL,
                    filename: destURL.lastPathComponent,
                    size: actualSize,
                    mimeType: mime,
                    fromClipboard: fromClip
                )
            }
            sendJSON(conn: conn, status: 200, object: ["ok": true, "savedAs": destURL.lastPathComponent])
        } catch {
            try? FileManager.default.removeItem(at: session.tempFileURL)
            let id = session.id
            DispatchQueue.main.async { [weak self] in
                self?.delegate?.serverDidCancelUpload(id: id)
            }
            sendJSON(conn: conn, status: 500, object: ["error": "Dosya kaydedilemedi"])
        }
    }

    private func handleUploadCancel(conn: NWConnection, uploadId: String) {
        guard let session = uploadSessions.removeValue(forKey: uploadId) else {
            sendJSON(conn: conn, status: 404, object: ["error": "Oturum bulunamadı"])
            return
        }
        abortSession(session, notifyDelegate: true)
        sendJSON(conn: conn, status: 200, object: ["ok": true])
    }

    private func handleDownloadChunk(conn: NWConnection, fileId: String, chunkIndex: Int) {
        let offers = delegate?.serverOutgoingOffers() ?? []
        guard let offer = offers.first(where: { $0.id == fileId }),
              chunkIndex >= 0,
              chunkIndex < max(offer.totalChunks, 1) else {
            sendJSON(conn: conn, status: 404, object: ["error": "Dosya veya parça bulunamadı"])
            return
        }
        let startedAt = ProcessInfo.processInfo.systemUptime
        let totalChunks = offer.totalChunks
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
            self.queue.async { [weak self] in
                guard let self = self else { return }
                if let encrypted = encrypted {
                    self.sendResponse(conn: conn, status: 200, contentType: "application/octet-stream", body: encrypted) { [weak self] in
                        DispatchQueue.main.async { [weak self] in
                            self?.delegate?.serverDidServeDownloadChunk(offerId: fileId, chunkIndex: chunkIndex,
                                                                       totalChunks: totalChunks, startedAt: startedAt)
                        }
                    }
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

    private func sendResponse(conn: NWConnection, status: Int, contentType: String = "text/plain; charset=utf-8", extraHeaders: [String: String] = [:], body: Data, onSent: (() -> Void)? = nil) {
        let reason: String
        switch status {
        case 200: reason = "OK"
        case 204: reason = "No Content"
        case 400: reason = "Bad Request"
        case 401: reason = "Unauthorized"
        case 404: reason = "Not Found"
        case 409: reason = "Conflict"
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
            "X-Content-Type-Options: nosniff",
            "Connection: \(reuse ? "keep-alive" : "close")",
            "Access-Control-Allow-Headers: Authorization, Content-Type, X-BeamDrop-Device",
            "Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS"
        ]
        for (k, v) in extraHeaders {
            headerLines.append("\(k): \(v)")
        }
        let headerString = headerLines.joined(separator: "\r\n") + "\r\n\r\n"
        let headerData = Data(headerString.utf8)

        let finishHandler: (NWError?) -> Void = { [weak self] err in
            guard let self = self else { conn.cancel(); return }
            if err == nil { onSent?() }
            if reuse && err == nil {
                self.armReadTimeout(conn)
                self.readHTTPRequest(conn: conn, buffer: Data())
            } else {
                self.close(conn)
            }
        }

        if body.isEmpty {
            conn.send(content: headerData, completion: .contentProcessed(finishHandler))
        } else {
            conn.batch {
                conn.send(content: headerData, completion: .idempotent)
                conn.send(content: body, completion: .contentProcessed(finishHandler))
            }
        }
    }
}
