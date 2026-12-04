import AppKit
import CoreImage
import Foundation
import UserNotifications

final class TransferManager: ObservableObject, HTTPServerDelegate {
    @Published var transfers: [TransferItem] = []
    @Published var connectedClientsCount: Int = 0
    @Published var serverPort: UInt16 = 8443
    @Published var localIP: String? = NetworkHelper.localIPv4Address()
    @Published var pairingURL: String = ""
    @Published var fingerprint: String = ""
    @Published var qrImage: NSImage?
    @Published var lastError: String?
    @Published var lastClipboardPreview: String = ""
    @Published var statusMessage: String = "Başlatılıyor..."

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
    private var ipWatchTimer: Timer?
    private let thumbQueue = DispatchQueue(label: "com.beamdrop.thumbs", qos: .utility)
    private let tempZipDir: URL

    var onActivityFlash: (() -> Void)?

    init() {
        let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first!
        self.supportDir = appSupport.appendingPathComponent("BeamDrop")
        let downloads = FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask).first!
        self.downloadsDir = downloads.appendingPathComponent("BeamDrop")
        self.tempZipDir = FileManager.default.temporaryDirectory.appendingPathComponent("BeamDropZips")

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
        clipboardMonitor.stop()
        server.stop()
        try? FileManager.default.removeItem(at: tempZipDir)
    }

    func startServer() {
        localIP = NetworkHelper.localIPv4Address()
        statusMessage = "Şifreli sunucu başlatılıyor..."
        server.start { [weak self] result in
            guard let self = self else { return }
            switch result {
            case .success(let port):
                self.serverPort = port
                self.lastError = nil
                self.updatePairingInfo()
                self.statusMessage = self.localIP != nil ? "Hazır (TLS + AES-256)" : "Wi-Fi bağlantısı bekleniyor"
            case .failure(let err):
                self.lastError = err.localizedDescription
                self.statusMessage = "Sunucu hatası"
            }
        }
    }

    func rotatePairingKey() {
        crypto.rotateKey()
        fingerprint = crypto.fingerprint
        stateLock.lock()
        latestClipboard = nil
        clipboardHistory.removeAll()
        thumbnails.removeAll()
        outgoingOffers.removeAll()
        stateLock.unlock()
        updatePairingInfo()
        statusMessage = "Yeni şifreleme anahtarı oluşturuldu"
    }

    private func checkIPChange() {
        let current = NetworkHelper.localIPv4Address()
        if current != localIP {
            localIP = current
            startServer()
        }
    }

    private func updatePairingInfo() {
        let host = localIP ?? "127.0.0.1"
        var url = "https://\(host):\(serverPort)/#key=\(crypto.keyBase64URL)"
        if let ca = certManager.caFingerprintBase64URL {
            url += "&ca=\(ca)"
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

    /// ⌘V in the BeamDrop window: send whatever is on the Mac clipboard (files, image or text).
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
            guard (try? png.write(to: url)) != nil else { return }
            self.prepareAndOfferFile(url, displayName: name, temp: true, fromClipboard: true)
        }
    }

    private func prepareAndOfferFile(_ url: URL, displayName forcedName: String? = nil, temp: Bool = false, fromClipboard: Bool = false) {
        let fm = FileManager.default
        var isDir: ObjCBool = false
        guard fm.fileExists(atPath: url.path, isDirectory: &isDir) else { return }

        var targetURL = url
        var isTemp = temp
        var displayName = forcedName ?? url.lastPathComponent

        if isDir.boolValue {
            let zipName = "\(url.lastPathComponent).zip"
            let zipURL = tempZipDir.appendingPathComponent("\(UUID().uuidString)_\(zipName)")
            let proc = Process()
            proc.executableURL = URL(fileURLWithPath: "/usr/bin/ditto")
            proc.arguments = ["-c", "-k", "--sequesterRsrc", "--keepParent", url.path, zipURL.path]
            try? proc.run()
            proc.waitUntilExit()
            guard proc.terminationStatus == 0, fm.fileExists(atPath: zipURL.path) else { return }
            targetURL = zipURL
            isTemp = true
            displayName = zipName
        }

        let size = (try? fm.attributesOfItem(atPath: targetURL.path)[.size] as? Int64) ?? 0
        let totalChunks = max(1, Int(ceil(Double(max(size, 1)) / Double(CryptoManager.chunkSize))))
        let mime = MimeTypeHelper.mimeType(for: targetURL)
        let id = UUID().uuidString

        let offer = OutgoingFileOffer(
            id: id,
            fileURL: targetURL,
            filename: displayName,
            mimeType: mime,
            fileSize: size,
            totalChunks: totalChunks,
            createdAt: Date(),
            isTempArchive: isTemp,
            fromClipboard: fromClipboard
        )

        let metaDict: [String: Any] = ["name": displayName, "mime": mime, "clip": fromClipboard]
        guard let metaData = try? JSONSerialization.data(withJSONObject: metaDict),
              let metaStr = String(data: metaData, encoding: .utf8),
              let encMeta = try? crypto.encryptString(metaStr) else {
            return
        }

        stateLock.lock()
        outgoingOffers.insert(offer, at: 0)
        if outgoingOffers.count > 30 {
            let dropped = outgoingOffers.removeLast()
            thumbnails.removeValue(forKey: dropped.id)
            if dropped.isTempArchive {
                try? FileManager.default.removeItem(at: dropped.fileURL)
            }
        }
        stateLock.unlock()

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
            subtitle: fromClipboard ? "Mac panosu → Samsung" : "Samsung'a gönderildi (şifreli)",
            fileURL: targetURL,
            fileSize: size,
            mimeType: mime,
            totalChunks: totalChunks,
            timestamp: offer.createdAt,
            isTempArchive: isTemp
        )

        DispatchQueue.main.async {
            self.transfers.insert(item, at: 0)
            if self.transfers.count > 120 { self.transfers.removeLast() }
            self.statusMessage = "Gönderildi: \(displayName)"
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
            subtitle: "Mac panosu → Samsung",
            fileURL: nil,
            fileSize: Int64(text.utf8.count),
            mimeType: "text/plain",
            totalChunks: 1,
            timestamp: Date(),
            fullText: text
        )

        DispatchQueue.main.async {
            self.lastClipboardPreview = shortPreview
            self.transfers.insert(item, at: 0)
            if self.transfers.count > 120 { self.transfers.removeLast() }
            self.onActivityFlash?()
        }
    }

    // MARK: - HTTPServerDelegate

    func serverDidUpdateClientCount(_ count: Int) {
        self.connectedClientsCount = count
        if count > 0 {
            self.statusMessage = "Samsung bağlı (şifreli)"
        } else {
            self.statusMessage = self.localIP != nil ? "Bağlantı bekleniyor" : "Wi-Fi bekleniyor"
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
            subtitle: autoCopyIncomingClipboard ? "Samsung → Mac panosuna kopyalandı" : "Samsung'dan metin geldi",
            fileURL: nil,
            fileSize: Int64(text.utf8.count),
            mimeType: "text/plain",
            totalChunks: 1,
            timestamp: Date(),
            fullText: text
        )

        self.lastClipboardPreview = shortPreview
        self.transfers.insert(item, at: 0)
        if self.transfers.count > 120 { self.transfers.removeLast() }
        self.statusMessage = "Samsung'dan pano alındı"
        self.onActivityFlash?()
        self.postNotification(title: "BeamDrop Pano", body: shortPreview)
    }

    func serverDidReceiveFile(at url: URL, filename: String, size: Int64, mimeType: String) {
        let item = TransferItem(
            id: UUID().uuidString,
            kind: .file,
            direction: .phoneToMac,
            title: filename,
            subtitle: "Samsung → İndirilenler/BeamDrop",
            fileURL: url,
            fileSize: size,
            mimeType: mimeType,
            totalChunks: 1,
            timestamp: Date()
        )
        self.transfers.insert(item, at: 0)
        if self.transfers.count > 120 { self.transfers.removeLast() }
        self.statusMessage = "Alındı: \(filename)"
        self.onActivityFlash?()
        self.postNotification(title: "Samsung'dan Dosya Geldi", body: filename)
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
        statusMessage = "Panoya kopyalandı"
    }

    func openFile(_ url: URL) {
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
        NSWorkspace.shared.open(downloadsDir)
    }

    func revealInFinder(_ url: URL) {
        NSWorkspace.shared.activateFileViewerSelecting([url])
    }

    func copyPairingURL() {
        guard !pairingURL.isEmpty else { return }
        clipboardMonitor.writeToMacClipboard(pairingURL)
        statusMessage = "Bağlantı adresi kopyalandı"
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
