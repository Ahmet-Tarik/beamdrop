import AppKit
import SwiftUI
import UniformTypeIdentifiers

final class MenuUIState: ObservableObject {
    @Published var showQR: Bool = true
    @Published var showSettings: Bool = false
    @Published var showErrorDetail: Bool = false
    @Published var isDropTargeted: Bool = false
    @Published var tab: Int = 0 // 0 = Dosyalar, 1 = Pano
}

struct MenuBarView: View {
    @ObservedObject var manager: TransferManager
    @ObservedObject var uiState: MenuUIState
    @ObservedObject var thumbs = ThumbStore.shared

    init(manager: TransferManager, uiState: MenuUIState = MenuUIState()) {
        self.manager = manager
        self.uiState = uiState
    }

    var body: some View {
        VStack(spacing: 0) {
            headerView
            Divider()

            if uiState.showSettings {
                settingsView
            } else {
                mainContentView
            }

            Divider()
            footerView
        }
        .frame(width: 368, height: 540)
        .onChange(of: manager.connectedClientsCount) { _, newCount in
            if newCount > 0 && uiState.showQR {
                withAnimation(.easeInOut(duration: 0.2)) {
                    uiState.showQR = false
                }
            }
        }
    }

    private var connectionStatusLabel: String {
        let count = manager.connectedClientsCount
        if count == 0 {
            return manager.localIP == nil ? "Bağlantı koptu" : "Bağlanıyor..."
        }
        if count == 1, let first = manager.connectedDevices.first {
            return "\(first) · Bağlı"
        }
        return "\(count) Cihaz · Bağlı"
    }

    private var connectionDotColor: Color {
        if manager.lastError != nil { return .red }
        if manager.connectedClientsCount > 0 { return .green }
        return manager.localIP == nil ? .red : .orange
    }

    private var headerView: some View {
        HStack(spacing: 10) {
            ZStack {
                RoundedRectangle(cornerRadius: 8)
                    .fill(LinearGradient(colors: [Color.blue, Color.indigo], startPoint: .topLeading, endPoint: .bottomTrailing))
                    .frame(width: 30, height: 30)
                Image(systemName: "lock.fill")
                    .font(.system(size: 13, weight: .bold))
                    .foregroundColor(.white)
            }

            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 6) {
                    Text("BeamDrop")
                        .font(.system(size: 14, weight: .semibold))
                    Text("AES-256")
                        .font(.system(size: 9, weight: .bold, design: .monospaced))
                        .padding(.horizontal, 5)
                        .padding(.vertical, 1)
                        .background(Color.green.opacity(0.16))
                        .foregroundColor(.green)
                        .cornerRadius(4)
                }
                HStack(spacing: 5) {
                    Circle()
                        .fill(connectionDotColor)
                        .frame(width: 7, height: 7)
                    Text(connectionStatusLabel)
                        .font(.system(size: 11))
                        .foregroundColor(.secondary)
                        .lineLimit(1)
                }
                .help(manager.connectedDevices.isEmpty ? "Aynı Wi-Fi üzerinden bağlantı bekleniyor" : manager.connectedDevices.joined(separator: ", "))
            }

            Spacer()

            Button(action: {
                withAnimation(.easeInOut(duration: 0.2)) {
                    uiState.showSettings = false
                    uiState.showQR.toggle()
                }
            }) {
                Image(systemName: "qrcode")
                    .font(.system(size: 14, weight: .medium))
                    .frame(width: 28, height: 28)
                    .background(uiState.showQR && !uiState.showSettings ? Color.accentColor.opacity(0.18) : Color.clear)
                    .cornerRadius(6)
            }
            .buttonStyle(.plain)
            .help("QR Kod ve Eşleştirme")

            Button(action: {
                withAnimation(.easeInOut(duration: 0.2)) {
                    uiState.showSettings.toggle()
                }
            }) {
                Image(systemName: "gearshape")
                    .font(.system(size: 14, weight: .medium))
                    .frame(width: 28, height: 28)
                    .background(uiState.showSettings ? Color.accentColor.opacity(0.18) : Color.clear)
                    .cornerRadius(6)
            }
            .buttonStyle(.plain)
            .help("Ayarlar")
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 10)
    }

    private var mainContentView: some View {
        ScrollView {
            VStack(spacing: 12) {
                if let err = manager.lastError {
                    errorBanner(err)
                }

                if uiState.showQR {
                    qrCard
                }

                dropZoneCard
                tabPicker
                if uiState.tab == 0 { filesSection } else { clipboardSection }
            }
            .padding(12)
        }
    }

    private func errorBanner(_ message: String) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(alignment: .top, spacing: 8) {
                Image(systemName: "exclamationmark.triangle.fill")
                    .foregroundColor(.red)
                    .font(.system(size: 13))
                    .padding(.top, 1)
                VStack(alignment: .leading, spacing: 2) {
                    Text("Hata")
                        .font(.system(size: 11, weight: .bold))
                        .foregroundColor(.red)
                    Text(message)
                        .font(.system(size: 11))
                        .fixedSize(horizontal: false, vertical: true)
                }
                Spacer(minLength: 4)
                Button(action: {
                    uiState.showErrorDetail = false
                    manager.clearError()
                }) {
                    Image(systemName: "xmark")
                        .font(.system(size: 10, weight: .semibold))
                        .foregroundColor(.secondary)
                }
                .buttonStyle(.plain)
                .help("Kapat")
            }

            HStack(spacing: 8) {
                Button("Tekrar Dene") {
                    manager.startServer()
                }
                .buttonStyle(.bordered)
                .controlSize(.mini)

                if manager.lastErrorDetail != nil {
                    Button(uiState.showErrorDetail ? "Detayı Gizle" : "Teknik Detay") {
                        withAnimation(.easeInOut(duration: 0.15)) {
                            uiState.showErrorDetail.toggle()
                        }
                    }
                    .buttonStyle(.plain)
                    .font(.system(size: 10, weight: .medium))
                    .foregroundColor(.secondary)
                }
            }

            if uiState.showErrorDetail, let detail = manager.lastErrorDetail {
                Text(detail)
                    .font(.system(size: 10, design: .monospaced))
                    .foregroundColor(.secondary)
                    .textSelection(.enabled)
                    .padding(6)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(Color.primary.opacity(0.05))
                    .cornerRadius(6)
            }
        }
        .padding(10)
        .background(Color.red.opacity(0.08))
        .cornerRadius(10)
        .overlay(
            RoundedRectangle(cornerRadius: 10)
                .stroke(Color.red.opacity(0.3), lineWidth: 1)
        )
    }

    private var qrCard: some View {
        VStack(spacing: 8) {
            HStack {
                Text("Cihaz Bağla (QR Okut)")
                    .font(.system(size: 12, weight: .semibold))
                Spacer()
                Text("Kilit: \(manager.fingerprint)")
                    .font(.system(size: 10, weight: .medium, design: .monospaced))
                    .foregroundColor(.secondary)
            }

            if let qr = manager.qrImage {
                Image(nsImage: qr)
                    .interpolation(.none)
                    .resizable()
                    .scaledToFit()
                    .frame(width: 136, height: 136)
                    .padding(8)
                    .background(Color.white)
                    .cornerRadius(10)
                    .shadow(color: Color.black.opacity(0.08), radius: 3, y: 1)
            }

            Text("Telefondaki BeamDrop uygulamasıyla okut (Bonjour aktif).")
                .font(.system(size: 10))
                .foregroundColor(.secondary)
                .multilineTextAlignment(.center)

            HStack(spacing: 8) {
                Button(action: { manager.copyPairingURL() }) {
                    Label("Linki Kopyala", systemImage: "doc.on.doc")
                        .font(.system(size: 11, weight: .medium))
                }
                .buttonStyle(.bordered)
                .controlSize(.small)

                Button(action: { manager.rotatePairingKey() }) {
                    Label("Anahtarı Yenile", systemImage: "key.fill")
                        .font(.system(size: 11, weight: .medium))
                }
                .buttonStyle(.bordered)
                .controlSize(.small)
            }
        }
        .padding(12)
        .background(Color(NSColor.controlBackgroundColor))
        .cornerRadius(10)
        .overlay(
            RoundedRectangle(cornerRadius: 10)
                .stroke(Color.primary.opacity(0.08), lineWidth: 1)
        )
    }

    private var dropZoneCard: some View {
        VStack(spacing: 8) {
            Image(systemName: uiState.isDropTargeted ? "arrow.down.circle.fill" : "square.and.arrow.up.on.square")
                .font(.system(size: 22))
                .foregroundColor(uiState.isDropTargeted ? .accentColor : .secondary)

            Text(uiState.isDropTargeted ? "Bırak ve Şifreli Gönder!" : "Dosya, Klasör veya Görsel Sürükle")
                .font(.system(size: 12, weight: .semibold))

            Text("⌘O ile seç · ⌘⇧V ile panodakini gönder")
                .font(.system(size: 10))
                .foregroundColor(.secondary)

            Button(action: { manager.chooseAndSendFiles() }) {
                Label("Dosya Seç ve Gönder", systemImage: "folder")
                    .font(.system(size: 11, weight: .semibold))
            }
            .buttonStyle(.borderedProminent)
            .controlSize(.small)
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, 11)
        .padding(.horizontal, 10)
        .background(
            RoundedRectangle(cornerRadius: 10)
                .fill(uiState.isDropTargeted ? Color.accentColor.opacity(0.12) : Color(NSColor.controlBackgroundColor))
        )
        .overlay(
            RoundedRectangle(cornerRadius: 10)
                .strokeBorder(
                    uiState.isDropTargeted ? Color.accentColor : Color.primary.opacity(0.15),
                    style: StrokeStyle(lineWidth: 1.5, dash: [6, 4])
                )
        )
        .onDrop(of: [.fileURL, .image, .plainText], isTargeted: $uiState.isDropTargeted) { providers in
            handleDrop(providers: providers)
        }
    }

    private var tabPicker: some View {
        Picker("", selection: $uiState.tab) {
            Text("Dosyalar (\(fileItems.count))").tag(0)
            Text("Pano (\(clipItems.count))").tag(1)
        }
        .pickerStyle(.segmented)
        .labelsHidden()
    }

    private var fileItems: [TransferItem] { manager.transfers.filter { $0.kind == .file } }
    private var clipItems: [TransferItem] { manager.transfers.filter { $0.kind == .clipboard } }

    private var filesSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                VStack(alignment: .leading, spacing: 1) {
                    Text("Son dosyalar")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundColor(.secondary)
                    Text("Kayıt: ~/Downloads/BeamDrop")
                        .font(.system(size: 9, design: .monospaced))
                        .foregroundColor(.secondary.opacity(0.85))
                }
                Spacer()
                if !manager.transfers.isEmpty {
                    Button("Temizle") {
                        ThumbStore.shared.clear()
                        manager.clearHistory()
                    }
                    .buttonStyle(.plain)
                    .font(.system(size: 10, weight: .medium))
                    .foregroundColor(.secondary)
                }
                Button(action: { manager.openDownloadsFolder() }) {
                    Label("Klasörü Aç", systemImage: "folder")
                        .font(.system(size: 10, weight: .medium))
                }
                .buttonStyle(.bordered)
                .controlSize(.mini)
            }
            if fileItems.isEmpty {
                emptyText("Henüz dosya yok. Sürükle, ⌘O ile seç ya da ⌘⇧V ile panodan gönder.")
            } else {
                ForEach(fileItems.prefix(30)) { item in fileRow(item) }
            }
        }
    }

    private func fileRow(_ item: TransferItem) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 10) {
                thumbnail(for: item)
                VStack(alignment: .leading, spacing: 2) {
                    HStack(spacing: 5) {
                        Text(item.title)
                            .font(.system(size: 12, weight: .medium))
                            .lineLimit(1)
                            .truncationMode(.middle)
                        if item.fromClipboard {
                            Text("Pano")
                                .font(.system(size: 9, weight: .semibold))
                                .padding(.horizontal, 4)
                                .padding(.vertical, 1)
                                .background(Color.accentColor.opacity(0.15))
                                .foregroundColor(.accentColor)
                                .cornerRadius(4)
                        }
                    }
                    HStack(spacing: 4) {
                        Image(systemName: item.direction == .macToPhone ? "arrow.up.right" : "arrow.down.left")
                            .font(.system(size: 8, weight: .bold))
                            .foregroundColor(item.direction == .macToPhone ? .blue : .green)
                        if let status = item.statusText {
                            Text("\(item.state.label) \(status) · \(item.formattedSize)")
                                .font(.system(size: 10, weight: .medium))
                                .foregroundColor(.accentColor)
                        } else {
                            Text("\(item.state.label) · \(item.formattedSize) · \(item.formattedTime)")
                                .font(.system(size: 10))
                                .foregroundColor(.secondary)
                        }
                    }
                }
                Spacer(minLength: 4)
                if let url = item.fileURL, !item.isTempArchive {
                    Button(action: { manager.revealInFinder(url) }) {
                        Image(systemName: "folder").font(.system(size: 11))
                    }
                    .buttonStyle(.plain)
                    .foregroundColor(.secondary)
                    .help("Finder'da göster")
                } else if item.direction == .phoneToMac && item.progress == nil {
                    Button(action: { manager.openDownloadsFolder() }) {
                        Image(systemName: "folder").font(.system(size: 11))
                    }
                    .buttonStyle(.plain)
                    .foregroundColor(.secondary)
                    .help("~/Downloads/BeamDrop klasörünü aç")
                }
                if item.direction == .macToPhone && item.progress == nil {
                    Button(action: { manager.removeOffer(item.id) }) {
                        Image(systemName: "xmark.circle").font(.system(size: 11))
                    }
                    .buttonStyle(.plain)
                    .foregroundColor(.secondary)
                    .help("Paylaşımı kaldır")
                }
            }
            if let progress = item.progress {
                if item.bytesPerSecond > 0 {
                    Text(String(format: "%.1f MB/s", item.bytesPerSecond / 1_000_000))
                        .font(.caption.monospacedDigit()).foregroundColor(.secondary)
                }
                ProgressView(value: progress, total: 1.0)
                    .progressViewStyle(.linear)
                    .controlSize(.small)
            }
        }
        .padding(7)
        .background(Color(NSColor.controlBackgroundColor))
        .cornerRadius(9)
        .overlay(
            RoundedRectangle(cornerRadius: 9)
                .stroke(Color.primary.opacity(0.06), lineWidth: 1)
        )
        .contentShape(Rectangle())
        .onTapGesture { if let url = item.fileURL { manager.openFile(url) } }
        .contextMenu {
            if let url = item.fileURL {
                Button("Aç") { manager.openFile(url) }
                if !item.isTempArchive {
                    Button("Finder'da Göster") { manager.revealInFinder(url) }
                }
                if item.isImage {
                    Button("Mac Panosuna Kopyala") {
                        _ = manager.clipboardMonitor.writeImageToMacClipboard(at: url)
                        manager.statusMessage = "Tamamlandı · Görsel panoya kopyalandı"
                    }
                }
            }
            Button("İndirilenler Klasörünü Aç") { manager.openDownloadsFolder() }
            if item.direction == .macToPhone {
                Button("Paylaşımı Kaldır", role: .destructive) { manager.removeOffer(item.id) }
            }
        }
        .help(item.fileURL != nil ? "Açmak için tıkla" : "Aktarım devam ediyor")
    }

    @ViewBuilder
    private func thumbnail(for item: TransferItem) -> some View {
        Group {
            if let url = item.fileURL, let img = thumbs.images[url] {
                Image(nsImage: img)
                    .resizable()
                    .aspectRatio(contentMode: .fill)
            } else {
                ZStack {
                    Color.primary.opacity(0.06)
                    Image(systemName: item.progress != nil ? "arrow.triangle.2.circlepath" : "doc")
                        .font(.system(size: 14))
                        .foregroundColor(.secondary)
                }
            }
        }
        .frame(width: 40, height: 40)
        .clipShape(RoundedRectangle(cornerRadius: 7))
        .onAppear { if let url = item.fileURL { thumbs.request(url) } }
        .onChange(of: item.fileURL) { _, newURL in
            if let url = newURL { thumbs.request(url) }
        }
    }

    private var clipboardSection: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Toggle(isOn: $manager.autoClipboardSync) {
                    Text("Otomatik pano").font(.system(size: 11))
                }
                .toggleStyle(.switch)
                .controlSize(.mini)
                Spacer()
                if !clipItems.isEmpty {
                    Button("Temizle") {
                        ThumbStore.shared.clear()
                        manager.clearHistory()
                    }
                    .buttonStyle(.plain)
                    .font(.system(size: 10, weight: .medium))
                    .foregroundColor(.secondary)
                }
                Button("Panoyu Gönder") { manager.sendPasteboardContents() }
                    .buttonStyle(.bordered)
                    .controlSize(.mini)
            }
            if clipItems.isEmpty {
                emptyText("Kopyaladığın metinler burada yeniden eskiye sıralanır. Birine tıklayınca Mac panosuna kopyalanır.")
            } else {
                ForEach(clipItems.prefix(40)) { item in clipRow(item) }
            }
        }
    }

    private func clipRow(_ item: TransferItem) -> some View {
        let text = item.fullText ?? item.title
        return VStack(alignment: .leading, spacing: 4) {
            Text(text)
                .font(.system(size: 12))
                .lineLimit(3)
                .frame(maxWidth: .infinity, alignment: .leading)
            HStack(spacing: 4) {
                Image(systemName: item.direction == .macToPhone ? "laptopcomputer" : "iphone")
                    .font(.system(size: 9))
                Text("\(item.direction == .macToPhone ? "Mac" : "Cihaz") · \(item.state.label) · \(item.formattedTime)")
                    .font(.system(size: 10))
                Spacer()
                Image(systemName: "doc.on.doc").font(.system(size: 10))
            }
            .foregroundColor(.secondary)
        }
        .padding(9)
        .background(Color(NSColor.controlBackgroundColor))
        .cornerRadius(9)
        .overlay(
            RoundedRectangle(cornerRadius: 9)
                .stroke(Color.primary.opacity(0.06), lineWidth: 1)
        )
        .contentShape(Rectangle())
        .onTapGesture { manager.copyToMacClipboard(text) }
        .help("Mac panosuna kopyala")
    }

    private func emptyText(_ s: String) -> some View {
        Text(s)
            .font(.system(size: 11))
            .foregroundColor(.secondary)
            .multilineTextAlignment(.center)
            .frame(maxWidth: .infinity, alignment: .center)
            .padding(.vertical, 18)
    }

    private var settingsView: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                HStack {
                    Text("Ayarlar")
                        .font(.system(size: 14, weight: .semibold))
                    Spacer()
                    Button("Kapat (Esc)") {
                        uiState.showSettings = false
                    }
                    .buttonStyle(.plain)
                    .font(.system(size: 11))
                    .foregroundColor(.secondary)
                }

                VStack(alignment: .leading, spacing: 8) {
                    Text("Bağlı Cihazlar").font(.headline)
                    if manager.connectedClients.isEmpty {
                        Text("Bağlı cihaz yok").foregroundColor(.secondary)
                    }
                    ForEach(manager.connectedClients) { client in
                        HStack {
                            Text(client.name).lineLimit(1)
                            Text(client.via == "remote" ? "Uzak" : "Wi-Fi")
                                .font(.caption).padding(.horizontal, 6).padding(.vertical, 2)
                                .background(Color.secondary.opacity(0.15)).clipShape(Capsule())
                            Spacer()
                            Button("Çıkar") { manager.kickClient(id: client.id) }
                        }
                    }
                    Button("Tümünü Çıkar (Anahtarı Yenile)") { manager.kickAllClients() }
                }
                .padding(12)
                .background(Color(NSColor.controlBackgroundColor))
                .cornerRadius(10)

                VStack(alignment: .leading, spacing: 10) {
                    Toggle("Mac → Cihaz Otomatik Pano", isOn: $manager.autoClipboardSync)
                        .font(.system(size: 12))
                    Toggle("Cihaz → Mac Panosunu Otomatik Kopyala", isOn: $manager.autoCopyIncomingClipboard)
                        .font(.system(size: 12))
                    Toggle("Uzak Erişim (Mobil Veri / Farklı Wi-Fi)", isOn: $manager.remoteAccessEnabled)
                    Text(manager.tunnelState.statusText).font(.caption).foregroundColor(.secondary)
                    Toggle("Dock'ta da İkon Göster", isOn: $manager.showInDock)
                        .font(.system(size: 12))
                    Toggle("Mac Açılışında Otomatik Başlat", isOn: $manager.launchAtLogin)
                        .font(.system(size: 12))
                }
                .padding(12)
                .background(Color(NSColor.controlBackgroundColor))
                .cornerRadius(10)

                VStack(alignment: .leading, spacing: 6) {
                    Text("Bağlantı, Klasör & Güvenlik")
                        .font(.system(size: 12, weight: .semibold))
                    Text("Yerel IP: \(manager.localIP ?? "Bulunamadı") • Port: \(manager.serverPort)")
                        .font(.system(size: 11, design: .monospaced))
                        .foregroundColor(.secondary)
                    Text("Kayıt klasörü: ~/Downloads/BeamDrop")
                        .font(.system(size: 11, design: .monospaced))
                        .foregroundColor(.secondary)
                    Text("Keşif: Bonjour (_beamdrop._tcp) • Protokol v1.1")
                        .font(.system(size: 11))
                        .foregroundColor(.secondary)
                    Text("Şifreleme: TLS + Uçtan Uca AES-256-GCM")
                        .font(.system(size: 11))
                        .foregroundColor(.secondary)
                    Text("Kısayollar: ⌘O Dosya Gönder · ⌘⇧V Pano Gönder · Esc Kapat")
                        .font(.system(size: 10))
                        .foregroundColor(.secondary)
                    Text("1Password / gizli pano öğeleri otomatik atlanır.")
                        .font(.system(size: 10))
                        .foregroundColor(.secondary)

                    HStack(spacing: 8) {
                        Button("Sunucuyu Yenile") {
                            manager.startServer()
                        }
                        .buttonStyle(.bordered)
                        .controlSize(.small)

                        Button("Klasörü Aç") {
                            manager.openDownloadsFolder()
                        }
                        .buttonStyle(.bordered)
                        .controlSize(.small)
                    }
                    .padding(.top, 4)

                    if !manager.transfers.isEmpty {
                        Button("Aktarım Geçmişini Temizle") {
                            ThumbStore.shared.clear()
                            manager.clearHistory()
                        }
                        .buttonStyle(.bordered)
                        .controlSize(.small)
                    }
                }
                .padding(12)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(Color(NSColor.controlBackgroundColor))
                .cornerRadius(10)

                Button(role: .destructive) {
                    NSApp.terminate(nil)
                } label: {
                    Label("BeamDrop'u Kapat", systemImage: "power")
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(.bordered)
            }
            .padding(14)
        }
    }

    private var footerView: some View {
        HStack {
            Text(manager.lastError ?? manager.statusMessage)
                .font(.system(size: 10))
                .foregroundColor(manager.lastError != nil ? .red : .secondary)
                .lineLimit(1)
                .truncationMode(.tail)
            Spacer()
            Text("🔒 E2EE")
                .font(.system(size: 10, weight: .semibold))
                .foregroundColor(.green)
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 7)
    }

    private func handleDrop(providers: [NSItemProvider]) -> Bool {
        var found = false
        for provider in providers {
            if provider.canLoadObject(ofClass: URL.self) {
                found = true
                _ = provider.loadObject(ofClass: URL.self) { url, _ in
                    if let url = url {
                        DispatchQueue.main.async {
                            self.manager.sendFiles([url])
                        }
                    }
                }
            } else if provider.hasItemConformingToTypeIdentifier(UTType.image.identifier) {
                found = true
                provider.loadDataRepresentation(forTypeIdentifier: UTType.image.identifier) { data, _ in
                    guard let data = data,
                          let img = NSImage(data: data),
                          let tiff = img.tiffRepresentation,
                          let rep = NSBitmapImageRep(data: tiff),
                          let png = rep.representation(using: .png, properties: [:]) else { return }
                    DispatchQueue.main.async {
                        self.manager.sendClipboardImage(png)
                    }
                }
            } else if provider.canLoadObject(ofClass: String.self) {
                found = true
                _ = provider.loadObject(ofClass: String.self) { str, _ in
                    if let str = str, !str.isEmpty {
                        DispatchQueue.main.async {
                            self.manager.sendClipboard(str)
                        }
                    }
                }
            }
        }
        return found
    }
}
