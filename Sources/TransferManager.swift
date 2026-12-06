import AppKit
import CoreImage
import Foundation
import UserNotifications

final class TransferManager: ObservableObject, HTTPServerDelegate {
    @Published var transfers: [TransferItem] = []
    @Published var connectedClientsCount: Int = 0
    @Published private(set) var connectedClients: [ConnectedClientInfo] = []
    @Published var connectedDevices: [String] = []
    @Published var serverPort: UInt16 = 8443
    @Published var localIP: String? = NetworkHelper.localIPv4Address()
    @Published var pairingURL: String = ""
    @Published var fingerprint: String = ""
    @Published var qrImage: NSImage?
    @Published var lastError: String?
    @Published var lastErrorDetail: String?
    @Published var lastClipboardPreview: String = ""
    @Published var statusMessage: String = "Bağlanıyor..."

    @Published var autoClipboardSync: Bool {
        didSet { UserDefaults.standard.set(autoClipboardSync, forKey: "autoClipboardSync") }
    }
    @Published var autoCopyIncomingClipboard: Bool {
        didSet { UserDefaults.standard.set(autoCopyIncomingClipboard, forKey: "autoCopyIncomingClipboard") }
    }
    @Published var showInDock: Bool {
        didSet {
            UserDefaults.standard.set(showInDock, forKey: "showInDock")
            applyDockPolicy()
        }
    }
    @Published var launchAtLogin: Bool {
        didSet {
            UserDefaults.standard.set(launchAtLogin, forKey: "launchAtLogin")
            updateLaunchAgent(enabled: launchAtLogin)
        }
    }

    private let tunnel = TunnelManager()
    private var listenerReady = false
    @Published private(set) var tunnelState: TunnelState = TunnelManager.executable == nil ? .unavailable : .off
    @Published var remoteAccessEnabled: Bool {
        didSet {
            UserDefaults.standard.set(remoteAccessEnabled, forKey: "remoteAccessEnabled")
            if listenerReady && remoteAccessEnabled { tunnel.start(port: serverPort) }
            else { tunnel.stop() }
        }
    }

    let supportDir: URL
    let downloadsDir: URL
    let crypto: CryptoManager
    let certManager: CertificateManager
    let server: HTTPServer
    let clipboardMonitor: ClipboardMonitor

    private let stateLock = NSLock()
    private var outgoingOffers: [OutgoingFileOffer] = []
    private var latestClipboard: (id: String, encText: String, timestamp: TimeInterval)?
    /// Last copies (oldest → newest) so the phone can show a clipboard history even if it was offline.
    private var clipboardHistory: [(id: String, encText: String, timestamp: TimeInterval)] = []
    private var thumbnails: [String: Data] = [:]
    private var downloadChunksServed: [String: Set<Int>] = [:]
    private var lastOfferDownloadTime: [String: Date] = [:]
    private var ipWatchTimer: Timer?
    private var hasHadConnectedClient = false
    private let thumbQueue = DispatchQueue(label: "com.beamdrop.thumbs", qos: .utility)
    private let tempZipDir: URL

    var onActivityFlash: (() -> Void)?

    init() {
        let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first!
        self.supportDir = appSupport.appendingPathComponent("BeamDrop")
        let downloads = FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask).first!
        self.downloadsDir = downloads.appendingPathComponent("BeamDrop")
        self.tempZipDir = FileManager.default.temporaryDirectory.appendingPathComponent("BeamDropZips")

        // Remove leftover temp archives from previous runs/crashes before creating fresh dir.
        try? FileManager.default.removeItem(at: tempZipDir)
        try? FileManager.default.createDirectory(at: supportDir, withIntermediateDirectories: true)
        try? FileManager.default.createDirectory(at: downloadsDir, withIntermediateDirectories: true)
        try? FileManager.default.createDirectory(at: tempZipDir, withIntermediateDirectories: true)

        self.crypto = CryptoManager(supportDirectory: supportDir)
        self.certManager = CertificateManager(supportDirectory: supportDir)
        self.server = HTTPServer(crypto: crypto, certManager: certManager, downloadsDir: downloadsDir)
        self.clipboardMonitor = ClipboardMonitor()

        let defaults = UserDefaults.standard
        if defaults.object(forKey: "autoClipboardSync") == nil {
            defaults.set(true, forKey: "autoClipboardSync")
        }
        if defaults.object(forKey: "autoCopyIncomingClipboard") == nil {
            defaults.set(true, forKey: "autoCopyIncomingClipboard")
        }
        self.autoClipboardSync = defaults.bool(forKey: "autoClipboardSync")
        self.autoCopyIncomingClipboard = defaults.bool(forKey: "autoCopyIncomingClipboard")
        self.showInDock = defaults.bool(forKey: "showInDock")
        self.launchAtLogin = defaults.bool(forKey: "launchAtLogin")

        self.remoteAccessEnabled = defaults.object(forKey: "remoteAccessEnabled") as? Bool ?? (TunnelManager.executable != nil)
        tunnel.onChange = { [weak self] state in
            guard let self else { return }
            let changed = self.tunnelState.url != state.url
            self.tunnelState = state
            if changed {
                self.server.setRemoteURL(state.url)
                self.updatePairingInfo()
            }
        }
        self.server.delegate = self
        self.fingerprint = crypto.fingerprint

        self.clipboardMonitor.onNewClipboardText = { [weak self] text in
            guard let self = self, self.autoClipboardSync else { return }
            self.sendClipboard(text)
        }
        self.clipboardMonitor.onNewClipboardImage = { [weak self] png in
            guard let self = self, self.autoClipboardSync else { return }
            self.sendClipboardImage(png)
        }
    }

    func start() {
        applyDockPolicy()
        requestNotificationPermission()
        clipboardMonitor.start()
        startServer()

        ipWatchTimer?.invalidate()
        ipWatchTimer = Timer.scheduledTimer(withTimeInterval: 8.0, repeats: true) { [weak self] _ in
            self?.checkIPChange()
        }
    }

    func stop() {
        ipWatchTimer?.invalidate()
        listenerReady = false
        tunnel.stop()
        clipboardMonitor.stop()
        server.stop()
        try? FileManager.default.removeItem(at: tempZipDir)
    }

    func clearError() {
        lastError = nil
        lastErrorDetail = nil
    }

    private func setError(_ message: String, detail: String? = nil) {
        lastError = message
        lastErrorDetail = detail
        statusMessage = "Hata"
    }

    func startServer() {
        listenerReady = false
        tunnel.stop()
        localIP = NetworkHelper.localIPv4Address() ?? localIP
        clearError()
        statusMessage = "Bağlanıyor..."
        server.start { [weak self] result in
            guard let self = self else { return }
            switch result {
            case .success(let port):
                self.listenerReady = true
                self.serverPort = port
                if self.remoteAccessEnabled { self.tunnel.start(port: port) }
                self.clearError()
                self.updatePairingInfo()
                if self.localIP == nil {
                    self.statusMessage = "Bağlantı koptu · Wi-Fi bağlantısı bekleniyor"
                } else {
                    self.statusMessage = "Bağlanıyor (Cihaz bekleniyor)"
                }
            case .failure(let err):
                self.setError(
                    "Sunucu başlatılamadı. Aynı Wi-Fi ağında olduğunuzdan emin olun ve Sunucuyu Yenile'ye basın.",
                    detail: err.localizedDescription
                )
            }
        }
    }

    func rotatePairingKey() {
        kickAllClients()
    }

    func kickClient(id: String) {
        server.kickClient(id: id)
    }

    func kickAllClients() {
        server.rotatePairingKey()
    }

    func serverDidRotatePairingKey() {
        fingerprint = crypto.fingerprint

        stateLock.lock()
        let tempURLs = outgoingOffers.filter { $0.isTempArchive }.map { $0.fileURL }
        latestClipboard = nil
        clipboardHistory.removeAll()
        thumbnails.removeAll()
        outgoingOffers.removeAll()
        downloadChunksServed.removeAll()
        lastOfferDownloadTime.removeAll()
        stateLock.unlock()

        for url in tempURLs {
            try? FileManager.default.removeItem(at: url)
        }

        hasHadConnectedClient = false
        transfers.removeAll { $0.progress != nil }
        clearError()
        updatePairingInfo()
        statusMessage = "Tamamlandı · Yeni anahtar oluşturuldu"
    }

    func removeOffer(_ id: String) {
        stateLock.lock()
        var removedTempURL: URL?
        if let idx = outgoingOffers.firstIndex(where: { $0.id == id }) {
            let offer = outgoingOffers.remove(at: idx)
            if offer.isTempArchive {
                removedTempURL = offer.fileURL
            }
        }
        thumbnails.removeValue(forKey: id)
        downloadChunksServed.removeValue(forKey: id)
        lastOfferDownloadTime.removeValue(forKey: id)
        stateLock.unlock()

        if let url = removedTempURL {
            try? FileManager.default.removeItem(at: url)
        }
        server.broadcastEvent(name: "offer_removed", jsonObject: ["id": id])
        transfers.removeAll { $0.id == id }
    }

    func clearHistory() {
        stateLock.lock()
        let offerIDs = outgoingOffers.map { $0.id }
        let tempURLs = outgoingOffers.filter { $0.isTempArchive }.map { $0.fileURL }
        outgoingOffers.removeAll()
        latestClipboard = nil
        clipboardHistory.removeAll()
        thumbnails.removeAll()
        downloadChunksServed.removeAll()
        lastOfferDownloadTime.removeAll()
        stateLock.unlock()

        for url in tempURLs {
            try? FileManager.default.removeItem(at: url)
        }
        for id in offerIDs {
            server.broadcastEvent(name: "offer_removed", jsonObject: ["id": id])
        }
        transfers.removeAll { $0.progress == nil }
        lastClipboardPreview = ""
        clearError()
        statusMessage = "Tamamlandı · Geçmiş temizlendi"
    }

    func chooseAndSendFiles() {
        DispatchQueue.main.async {
            let panel = NSOpenPanel()
            panel.canChooseFiles = true
            panel.canChooseDirectories = true
            panel.allowsMultipleSelection = true
            panel.prompt = "Şifreli Gönder"
            NSApp.activate(ignoringOtherApps: true)
            if panel.runModal() == .OK {
                self.sendFiles(panel.urls)
            }
        }
    }

    private func checkIPChange() {
        guard let current = NetworkHelper.localIPv4Address(), current != localIP else { return }
        let previous = localIP
        localIP = current
        if previous != nil { startServer() } else { updatePairingInfo() }
    }

    private func updatePairingInfo() {
        let host = localIP ?? "127.0.0.1"
        var url = "https://\(host):\(serverPort)/#key=\(crypto.keyBase64URL)"
        if let ca = certManager.caFingerprintBase64URL {
            url += "&ca=\(ca)"
        }
        if let remote = tunnelState.url?.absoluteString.addingPercentEncoding(withAllowedCharacters: .alphanumerics) {
            url += "&remote=" + remote
        }
        self.pairingURL = url
        self.fingerprint = crypto.fingerprint
        self.qrImage = Self.generateQRCode(from: url)
    }

    func sendFiles(_ urls: [URL]) {
        guard !urls.isEmpty else { return }
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            guard let self = self else { return }
            for url in urls {
                self.prepareAndOfferFile(url)
            }
        }
    }

    /// ⌘⇧V / ⌘V in the BeamDrop window: send whatever is on the Mac clipboard (files, image or text).
    func sendPasteboardContents() {
        switch clipboardMonitor.currentContents() {
        case .files(let urls): sendFiles(urls)
        case .image(let png): sendClipboardImage(png)
        case .text(let text): sendClipboard(text)
        case nil: DispatchQueue.main.async { self.statusMessage = "Pano boş" }
        }
    }

    func sendClipboardImage(_ png: Data) {
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            guard let self = self else { return }
            let df = DateFormatter()
            df.dateFormat = "yyyy-MM-dd 'at' HH.mm.ss"
            let name = "Pano \(df.string(from: Date())).png"
            let url = self.tempZipDir.appendingPathComponent("\(UUID().uuidString)_\(name)")
            do {
                try png.write(to: url)
            } catch {
                DispatchQueue.main.async {
                    self.setError("Panodaki görsel hazırlanamadı. Tekrar kopyalayıp deneyin.", detail: error.localizedDescription)
                }
                return
            }
            self.prepareAndOfferFile(url, displayName: name, temp: true, fromClipboard: true)
        }
    }

    private func prepareAndOfferFile(_ url: URL, displayName forcedName: String? = nil, temp: Bool = false, fromClipboard: Bool = false) {
        let fm = FileManager.default
        var isDir: ObjCBool = false
        guard fm.fileExists(atPath: url.path, isDirectory: &isDir) else {
            DispatchQueue.main.async {
                self.setError("Dosya bulunamadı. Taşınmış veya silinmiş olabilir.", detail: url.path)
            }
            return
        }

        var targetURL = url
        var isTemp = temp
        var displayName = forcedName ?? url.lastPathComponent

        if isDir.boolValue {
            let folderName = url.lastPathComponent
            DispatchQueue.main.async {
                self.statusMessage = "Aktarılıyor · Klasör sıkıştırılıyor: \(folderName)"
            }
            let zipName = "\(folderName).zip"
            let zipURL = tempZipDir.appendingPathComponent("\(UUID().uuidString)_\(zipName)")
            let proc = Process()
            proc.executableURL = URL(fileURLWithPath: "/usr/bin/ditto")
            proc.arguments = ["-c", "-k", "--sequesterRsrc", "--keepParent", url.path, zipURL.path]
            do {
                try proc.run()
                proc.waitUntilExit()
            } catch {
                DispatchQueue.main.async {
                    self.setError(
                        "Klasör sıkıştırılamadı. Klasör okuma izinlerini kontrol edip tekrar deneyin.",
                        detail: error.localizedDescription
                    )
                }
                return
            }
            guard proc.terminationStatus == 0, fm.fileExists(atPath: zipURL.path) else {
                try? fm.removeItem(at: zipURL)
                DispatchQueue.main.async {
                    self.setError(
                        "Klasör sıkıştırılamadı. Disk alanını ve okuma izinlerini kontrol edin.",
                        detail: "ditto exit \(proc.terminationStatus) for \(url.path)"
                    )
                }
                return
            }
            targetURL = zipURL
            isTemp = true
            displayName = zipName
        }

        let size = (try? fm.attributesOfItem(atPath: targetURL.path)[.size] as? Int64) ?? 0
        let totalChunks = max(1, Int(ceil(Double(max(size, 1)) / Double(CryptoManager.chunkSize))))
        let mime = MimeTypeHelper.mimeType(for: targetURL)
        let id = UUID().uuidString

        let metaDict: [String: Any] = ["name": displayName, "mime": mime, "clip": fromClipboard]
        guard let metaData = try? JSONSerialization.data(withJSONObject: metaDict),
              let metaStr = String(data: metaData, encoding: .utf8),
              let encMeta = try? crypto.encryptString(metaStr) else {
            return
        }

        let offer = OutgoingFileOffer(
            id: id,
            fileURL: targetURL,
            filename: displayName,
            mimeType: mime,
            fileSize: size,
            totalChunks: totalChunks,
            createdAt: Date(),
            isTempArchive: isTemp,
            fromClipboard: fromClipboard,
            encMeta: encMeta
        )

        var evictedIDs: [String] = []
        var evictedFiles: [URL] = []

        stateLock.lock()
        outgoingOffers.insert(offer, at: 0)
        if outgoingOffers.count > 40 {
            let now = Date()
            if let evictIdx = outgoingOffers.indices.reversed().first(where: { idx in
                let candidate = outgoingOffers[idx]
                if let lastDL = lastOfferDownloadTime[candidate.id], now.timeIntervalSince(lastDL) < 60 {
                    return false
                }
                return idx >= 40
            }) {
                let dropped = outgoingOffers.remove(at: evictIdx)
                evictedIDs.append(dropped.id)
                thumbnails.removeValue(forKey: dropped.id)
                downloadChunksServed.removeValue(forKey: dropped.id)
                lastOfferDownloadTime.removeValue(forKey: dropped.id)
                if dropped.isTempArchive {
                    evictedFiles.append(dropped.fileURL)
                }
            }
        }
        stateLock.unlock()

        for file in evictedFiles {
            try? FileManager.default.removeItem(at: file)
        }
        for evictedId in evictedIDs {
            server.broadcastEvent(name: "offer_removed", jsonObject: ["id": evictedId])
        }

        server.broadcastEvent(name: "file_offer", jsonObject: [
            "id": id,
            "encMeta": encMeta,
            "size": size,
            "totalChunks": totalChunks,
            "timestamp": offer.createdAt.timeIntervalSince1970
        ])

        // Preview is made after the offer goes out so the file never waits on QuickLook;
        // the phone fetches it when the "thumb" event arrives.
        thumbQueue.async { [weak self] in
            guard let self = self, let thumb = Thumbnailer.jpeg(for: targetURL) else { return }
            self.stateLock.lock()
            let stillOffered = self.outgoingOffers.contains { $0.id == id }
            if stillOffered { self.thumbnails[id] = thumb }
            self.stateLock.unlock()
            if stillOffered { self.server.broadcastEvent(name: "thumb", jsonObject: ["id": id]) }
        }

        let item = TransferItem(
            id: id,
            kind: .file,
            direction: .macToPhone,
            title: displayName,
            subtitle: fromClipboard ? "Mac panosu → Cihaz" : "Paylaşıma hazır (şifreli)",
            fileURL: targetURL,
            fileSize: size,
            mimeType: mime,
            totalChunks: totalChunks,
            timestamp: offer.createdAt,
            isTempArchive: isTemp,
            fromClipboard: fromClipboard,
            state: .completed
        )

        DispatchQueue.main.async {
            self.clearError()
            self.transfers.insert(item, at: 0)
            if self.transfers.count > 120 { self.transfers.removeLast() }
            self.statusMessage = "Tamamlandı: \(displayName)"
            self.onActivityFlash?()
        }
    }

    func sendCurrentClipboard() {
        if let text = clipboardMonitor.currentText(), !text.isEmpty {
            sendClipboard(text)
        }
    }

    func sendClipboard(_ text: String) {
        guard !text.isEmpty else { return }
        guard let encText = try? crypto.encryptString(text) else { return }
        let id = UUID().uuidString
        let ts = Date().timeIntervalSince1970

        stateLock.lock()
        latestClipboard = (id: id, encText: encText, timestamp: ts)
        clipboardHistory.append((id: id, encText: encText, timestamp: ts))
        if clipboardHistory.count > 30 { clipboardHistory.removeFirst(clipboardHistory.count - 30) }
        stateLock.unlock()

        server.broadcastEvent(name: "clipboard", jsonObject: [
            "id": id,
            "encText": encText,
            "timestamp": ts
        ])

        let preview = text.trimmingCharacters(in: .whitespacesAndNewlines)
        let shortPreview = preview.count > 60 ? String(preview.prefix(60)) + "…" : preview

        let item = TransferItem(
            id: id,
            kind: .clipboard,
            direction: .macToPhone,
            title: shortPreview.isEmpty ? "(Boşluk/Metin)" : shortPreview,
            subtitle: "Mac panosu → Cihaz",
            fileURL: nil,
            fileSize: Int64(text.utf8.count),
            mimeType: "text/plain",
            totalChunks: 1,
            timestamp: Date(),
            fullText: text,
            state: .completed
        )

        DispatchQueue.main.async {
            self.lastClipboardPreview = shortPreview
            self.transfers.insert(item, at: 0)
            if self.transfers.count > 120 { self.transfers.removeLast() }
            self.statusMessage = "Tamamlandı · Pano gönderildi"
            self.onActivityFlash?()
        }
    }

    // MARK: - HTTPServerDelegate

    func serverDidUpdateClientCount(_ count: Int) {
        self.connectedClientsCount = count
    }

    func serverDidUpdateClients(_ clients: [ConnectedClientInfo]) {
        connectedClients = clients
        let devices = clients.map(\.name)
        self.connectedDevices = devices
        self.connectedClientsCount = devices.count
        if devices.isEmpty {
            if self.localIP == nil || self.hasHadConnectedClient {
                self.statusMessage = "Bağlantı koptu"
            } else {
                self.statusMessage = "Bağlanıyor (Cihaz bekleniyor)"
            }
        } else {
            self.hasHadConnectedClient = true
            self.clearError()
            if devices.count == 1 {
                self.statusMessage = "\(devices[0]) bağlı (şifreli)"
            } else {
                self.statusMessage = "\(devices.count) cihaz bağlı (şifreli)"
            }
        }
    }

    func serverDidReceiveClipboard(text: String) {
        if autoCopyIncomingClipboard {
            clipboardMonitor.writeToMacClipboard(text)
        }
        let preview = text.trimmingCharacters(in: .whitespacesAndNewlines)
        let shortPreview = preview.count > 60 ? String(preview.prefix(60)) + "…" : preview

        let item = TransferItem(
            id: UUID().uuidString,
            kind: .clipboard,
            direction: .phoneToMac,
            title: shortPreview.isEmpty ? "(Metin)" : shortPreview,
            subtitle: autoCopyIncomingClipboard ? "Cihaz → Mac panosuna kopyalandı" : "Cihazdan metin geldi",
            fileURL: nil,
            fileSize: Int64(text.utf8.count),
            mimeType: "text/plain",
            totalChunks: 1,
            timestamp: Date(),
            fullText: text,
            state: .completed
        )

        self.lastClipboardPreview = shortPreview
        self.transfers.insert(item, at: 0)
        if self.transfers.count > 120 { self.transfers.removeLast() }
        self.statusMessage = "Tamamlandı · Pano alındı"
        self.onActivityFlash?()
        self.postNotification(title: "BeamDrop Pano", body: shortPreview)
    }

    func serverDidStartUpload(id: String, filename: String, size: Int64, totalChunks: Int, mimeType: String, fromClipboard: Bool) {
        let item = TransferItem(
            id: id,
            kind: .file,
            direction: .phoneToMac,
            title: filename,
            subtitle: "İndirilenler/BeamDrop klasörüne kaydediliyor…",
            fileURL: nil,
            fileSize: size,
            mimeType: mimeType,
            totalChunks: totalChunks,
            timestamp: Date(),
            fromClipboard: fromClipboard,
            state: .active,
            progress: 0.0,
            statusText: "0%"
        )
        self.transfers.insert(item, at: 0)
        if self.transfers.count > 120 { self.transfers.removeLast() }
        self.statusMessage = "Aktarılıyor: \(filename)"
    }

    func serverDidUpdateUploadProgress(id: String, receivedBytes: Int64) {
        guard let idx = transfers.firstIndex(where: { $0.id == id }) else { return }
        transfers[idx].recordProgress(bytes: receivedBytes)
        let ratio = transfers[idx].fileSize == 0 ? 1 : Double(receivedBytes) / Double(transfers[idx].fileSize)
        let pct = Int(ratio * 100)
        transfers[idx].state = .active
        transfers[idx].progress = ratio
        transfers[idx].statusText = "%\(pct)"
        self.statusMessage = "Aktarılıyor (%\(pct)): \(transfers[idx].title)"
    }

    func serverDidCancelUpload(id: String) {
        transfers.removeAll { $0.id == id }
        statusMessage = "Aktarım iptal edildi"
    }

    func serverDidReceiveFile(id: String, at url: URL, filename: String, size: Int64, mimeType: String, fromClipboard: Bool) {
        var copiedImage = false
        if fromClipboard && mimeType.hasPrefix("image/") && autoCopyIncomingClipboard {
            copiedImage = clipboardMonitor.writeImageToMacClipboard(at: url)
        }

        let subtitle = copiedImage
            ? "Mac panosuna kopyalandı · ~/Downloads/BeamDrop"
            : "~/Downloads/BeamDrop"

        if let idx = transfers.firstIndex(where: { $0.id == id }) {
            transfers[idx].title = filename
            transfers[idx].subtitle = subtitle
            transfers[idx].fileURL = url
            transfers[idx].fileSize = size
            transfers[idx].fromClipboard = fromClipboard
            transfers[idx].state = .completed
            transfers[idx].progress = nil
            transfers[idx].statusText = nil
        } else {
            let item = TransferItem(
                id: id,
                kind: .file,
                direction: .phoneToMac,
                title: filename,
                subtitle: subtitle,
                fileURL: url,
                fileSize: size,
                mimeType: mimeType,
                totalChunks: 1,
                timestamp: Date(),
                fromClipboard: fromClipboard,
                state: .completed
            )
            self.transfers.insert(item, at: 0)
            if self.transfers.count > 120 { self.transfers.removeLast() }
        }

        self.clearError()
        self.statusMessage = copiedImage ? "Tamamlandı · Pano görseli kopyalandı" : "Tamamlandı: \(filename)"
        self.onActivityFlash?()
        self.postNotification(
            title: copiedImage ? "BeamDrop Pano Görseli" : "BeamDrop Dosya Geldi",
            body: filename
        )
    }

    func serverDidServeDownloadChunk(offerId: String, chunkIndex: Int, totalChunks: Int, startedAt: TimeInterval) {
        stateLock.lock()
        var set = downloadChunksServed[offerId] ?? []
        let inserted = set.insert(chunkIndex).inserted
        downloadChunksServed[offerId] = set
        lastOfferDownloadTime[offerId] = Date()
        let count = set.count
        stateLock.unlock()

        guard let idx = transfers.firstIndex(where: { $0.id == offerId }) else { return }
        guard inserted else { return }
        if count == 1 { transfers[idx].sampleTime = startedAt }
        let chunkSize = Int64(CryptoManager.chunkSize)
        let size = transfers[idx].fileSize
        let bytes = set.contains(totalChunks - 1) ? size - Int64(totalChunks - count) * chunkSize : Int64(count) * chunkSize
        transfers[idx].recordProgress(bytes: bytes)
        if count >= max(1, totalChunks) {
            transfers[idx].state = .completed
            transfers[idx].progress = nil
            transfers[idx].statusText = nil
            self.statusMessage = "Tamamlandı: \(transfers[idx].title)"
        } else {
            let ratio = Double(bytes) / Double(max(1, size))
            transfers[idx].state = .active
            transfers[idx].progress = ratio
            transfers[idx].statusText = "%\(Int(ratio * 100))"
            self.statusMessage = "Aktarılıyor (%\(Int(ratio * 100))): \(transfers[idx].title)"
        }
    }

    func serverOutgoingOffers() -> [OutgoingFileOffer] {
        stateLock.lock()
        defer { stateLock.unlock() }
        return outgoingOffers
    }

    func serverClipboardHistory() -> [(id: String, encText: String, timestamp: TimeInterval)] {
        stateLock.lock()
        defer { stateLock.unlock() }
        return clipboardHistory
    }

    func serverThumbnail(offerId: String) -> Data? {
        stateLock.lock()
        defer { stateLock.unlock() }
        return thumbnails[offerId]
    }

    /// Clicking a clipboard history entry in the popover puts it back on the Mac clipboard.
    func copyToMacClipboard(_ text: String) {
        clipboardMonitor.writeToMacClipboard(text)
        statusMessage = "Tamamlandı · Panoya kopyalandı"
    }

    func openFile(_ url: URL) {
        guard FileManager.default.fileExists(atPath: url.path) else {
            setError("Dosya artık konumunda bulunamıyor. Taşınmış veya silinmiş olabilir.", detail: url.path)
            return
        }
        NSWorkspace.shared.open(url)
    }

    func serverLatestClipboardEvent() -> (id: String, encText: String, timestamp: TimeInterval)? {
        stateLock.lock()
        defer { stateLock.unlock() }
        return latestClipboard
    }

    func serverWebAsset(named name: String) -> (data: Data, contentType: String)? {
        let contentType: String
        switch (name as NSString).pathExtension {
        case "html": contentType = "text/html; charset=utf-8"
        case "json": contentType = "application/manifest+json; charset=utf-8"
        case "png": contentType = "image/png"
        default: contentType = "application/octet-stream"
        }

        if let resURL = Bundle.main.resourceURL?.appendingPathComponent("web").appendingPathComponent(name),
           let data = try? Data(contentsOf: resURL) {
            return (data, contentType)
        }
        return EmbeddedWebAssets.asset(named: name)
    }

    // MARK: - Helpers

    func openDownloadsFolder() {
        try? FileManager.default.createDirectory(at: downloadsDir, withIntermediateDirectories: true)
        NSWorkspace.shared.open(downloadsDir)
    }

    func revealInFinder(_ url: URL) {
        guard FileManager.default.fileExists(atPath: url.path) else {
            openDownloadsFolder()
            return
        }
        NSWorkspace.shared.activateFileViewerSelecting([url])
    }

    func copyPairingURL() {
        guard !pairingURL.isEmpty else { return }
        clipboardMonitor.writeToMacClipboard(pairingURL)
        statusMessage = "Tamamlandı · Bağlantı adresi kopyalandı"
    }

    private func applyDockPolicy() {
        DispatchQueue.main.async {
            NSApp.setActivationPolicy(self.showInDock ? .regular : .accessory)
        }
    }

    private func updateLaunchAgent(enabled: Bool) {
        let agentsDir = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Library/LaunchAgents")
        let plistURL = agentsDir.appendingPathComponent("com.beamdrop.app.plist")
        if !enabled {
            try? FileManager.default.removeItem(at: plistURL)
            return
        }
        guard let execPath = Bundle.main.executablePath else { return }
        try? FileManager.default.createDirectory(at: agentsDir, withIntermediateDirectories: true)
        let plist: [String: Any] = [
            "Label": "com.beamdrop.app",
            "ProgramArguments": [execPath],
            "RunAtLoad": true,
            "KeepAlive": false
        ]
        if let data = try? PropertyListSerialization.data(fromPropertyList: plist, format: .xml, options: 0) {
            try? data.write(to: plistURL, options: .atomic)
        }
    }

    private func requestNotificationPermission() {
        guard Bundle.main.bundleIdentifier != nil else { return }
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound]) { _, _ in }
    }

    private func postNotification(title: String, body: String) {
        guard Bundle.main.bundleIdentifier != nil else { return }
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        content.sound = .default
        let req = UNNotificationRequest(identifier: UUID().uuidString, content: content, trigger: nil)
        UNUserNotificationCenter.current().add(req)
    }

    private static func generateQRCode(from string: String) -> NSImage? {
        guard let data = string.data(using: .utf8),
              let filter = CIFilter(name: "CIQRCodeGenerator") else {
            return nil
        }
        filter.setValue(data, forKey: "inputMessage")
        filter.setValue("M", forKey: "inputCorrectionLevel")
        guard let output = filter.outputImage else { return nil }

        let scale: CGFloat = 8.0
        let scaled = output.transformed(by: CGAffineTransform(scaleX: scale, y: scale))
        let rep = NSCIImageRep(ciImage: scaled)
        let img = NSImage(size: rep.size)
        img.addRepresentation(rep)
        return img
    }
}
