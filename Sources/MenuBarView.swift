import AppKit
import SwiftUI
import UniformTypeIdentifiers

final class MenuUIState: ObservableObject {
    @Published var showQR: Bool = true
    @Published var showSettings: Bool = false
    @Published var isDropTargeted: Bool = false
    @Published var tab: Int = 0 // 0 = Dosyalar, 1 = Pano
}

struct MenuBarView: View {
    @ObservedObject var manager: TransferManager
    @ObservedObject var uiState = MenuUIState()
    @ObservedObject var thumbs = ThumbStore.shared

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
                        .fill(manager.connectedClientsCount > 0 ? Color.green : Color.orange)
                        .frame(width: 7, height: 7)
                    Text(manager.connectedClientsCount > 0 ? "Samsung Bağlı (\(manager.connectedClientsCount))" : "Bağlantı Bekleniyor")
                        .font(.system(size: 11))
                        .foregroundColor(.secondary)
                }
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

    private var qrCard: some View {
        VStack(spacing: 8) {
            HStack {
                Text("Samsung'u Bağla (QR Okut)")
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
                    .frame(width: 138, height: 138)
                    .padding(8)
                    .background(Color.white)
                    .cornerRadius(10)
                    .shadow(color: Color.black.opacity(0.08), radius: 3, y: 1)
            }

            Text("Telefondaki BeamDrop uygulamasıyla okut.")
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
                .font(.system(size: 24))
                .foregroundColor(uiState.isDropTargeted ? .accentColor : .secondary)

            Text(uiState.isDropTargeted ? "Bırak ve Şifreli Gönder!" : "Dosya veya Klasörü Buraya Sürükle")
                .font(.system(size: 12, weight: .semibold))

            Text("ya da ⌘V ile panodakini gönder (ekran görüntüsü, dosya, metin)")
                .font(.system(size: 10))
                .foregroundColor(.secondary)

            Button(action: chooseFiles) {
                Label("Dosya Seç...", systemImage: "folder")
                    .font(.system(size: 11, weight: .medium))
            }
            .buttonStyle(.borderedProminent)
            .controlSize(.small)
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, 10)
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
        .onDrop(of: [.fileURL], isTargeted: $uiState.isDropTargeted) { providers in
            handleDrop(providers: providers)
        }
    }

    private var tabPicker: some View {
        Picker("", selection: $uiState.tab) {
            Text("Dosyalar").tag(0)
            Text("Pano").tag(1)
        }
        .pickerStyle(.segmented)
        .labelsHidden()
    }

    private var fileItems: [TransferItem] { manager.transfers.filter { $0.kind == .file } }
    private var clipItems: [TransferItem] { manager.transfers.filter { $0.kind == .clipboard } }

    private var filesSection: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text("Son dosyalar")
                    .font(.system(size: 11, weight: .semibold))
                    .foregroundColor(.secondary)
                Spacer()
                Button("İndirilenler") { manager.openDownloadsFolder() }
                    .buttonStyle(.plain)
                    .font(.system(size: 10, weight: .medium))
                    .foregroundColor(.accentColor)
            }
            if fileItems.isEmpty {
                emptyText("Henüz dosya yok. Sürükle, seç ya da ⌘V ile ekran görüntüsü yapıştır.")
            } else {
                ForEach(fileItems.prefix(30)) { item in fileRow(item) }
            }
        }
    }

    private func fileRow(_ item: TransferItem) -> some View {
        HStack(spacing: 10) {
            thumbnail(for: item)
            VStack(alignment: .leading, spacing: 2) {
                Text(item.title)
                    .font(.system(size: 12, weight: .medium))
                    .lineLimit(1)
                    .truncationMode(.middle)
                HStack(spacing: 4) {
                    Image(systemName: item.direction == .macToPhone ? "arrow.up.right" : "arrow.down.left")
                        .font(.system(size: 8, weight: .bold))
                        .foregroundColor(item.direction == .macToPhone ? .blue : .green)
                    Text("\(item.direction == .macToPhone ? "Telefona" : "Telefondan") · \(item.formattedSize) · \(item.formattedTime)")
                        .font(.system(size: 10))
                        .foregroundColor(.secondary)
                }
            }
            Spacer(minLength: 4)
            if let url = item.fileURL, !item.isTempArchive {
                Button(action: { manager.revealInFinder(url) }) {
                    Image(systemName: "magnifyingglass").font(.system(size: 11))
                }
                .buttonStyle(.plain)
                .foregroundColor(.secondary)
                .help("Finder'da göster")
            }
        }
        .padding(6)
        .background(Color(NSColor.controlBackgroundColor))
        .cornerRadius(9)
        .contentShape(Rectangle())
        .onTapGesture { if let url = item.fileURL { manager.openFile(url) } }
        .help("Açmak için tıkla")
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
                    Image(systemName: "doc").font(.system(size: 14)).foregroundColor(.secondary)
                }
            }
        }
        .frame(width: 40, height: 40)
        .clipShape(RoundedRectangle(cornerRadius: 7))
        .onAppear { if let url = item.fileURL { thumbs.request(url) } }
    }

    private var clipboardSection: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Toggle(isOn: $manager.autoClipboardSync) {
                    Text("Kopyaladıklarımı telefona gönder").font(.system(size: 11))
                }
                .toggleStyle(.switch)
                .controlSize(.mini)
                Spacer()
                Button("Panodakini gönder") { manager.sendPasteboardContents() }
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
                Text("\(item.direction == .macToPhone ? "Mac" : "Telefon") · \(item.formattedTime)")
                    .font(.system(size: 10))
                Spacer()
                Image(systemName: "doc.on.doc").font(.system(size: 10))
            }
            .foregroundColor(.secondary)
        }
        .padding(9)
        .background(Color(NSColor.controlBackgroundColor))
        .cornerRadius(9)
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
                Text("Ayarlar")
                    .font(.system(size: 14, weight: .semibold))

                VStack(alignment: .leading, spacing: 10) {
                    Toggle("Mac → Samsung Otomatik Pano", isOn: $manager.autoClipboardSync)
                        .font(.system(size: 12))
                    Toggle("Samsung → Mac Panosunu Otomatik Kopyala", isOn: $manager.autoCopyIncomingClipboard)
                        .font(.system(size: 12))
                    Toggle("Dock'ta da İkon Göster", isOn: $manager.showInDock)
                        .font(.system(size: 12))
                    Toggle("Mac Açılışında Otomatik Başlat", isOn: $manager.launchAtLogin)
                        .font(.system(size: 12))
                }
                .padding(12)
                .background(Color(NSColor.controlBackgroundColor))
                .cornerRadius(10)

                VStack(alignment: .leading, spacing: 6) {
                    Text("Bağlantı & Güvenlik")
                        .font(.system(size: 12, weight: .semibold))
                    Text("Yerel IP: \(manager.localIP ?? "Bulunamadı") • Port: \(manager.serverPort)")
                        .font(.system(size: 11, design: .monospaced))
                        .foregroundColor(.secondary)
                    Text("Şifreleme: TLS + Uçtan Uca AES-256-GCM")
                        .font(.system(size: 11))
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

                        Button("Gelen Klasörü Aç") {
                            manager.openDownloadsFolder()
                        }
                        .buttonStyle(.bordered)
                        .controlSize(.small)
                    }
                    .padding(.top, 4)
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

    private func iconName(for item: TransferItem) -> String {
        if item.kind == .clipboard {
            return item.direction == .macToPhone ? "doc.on.clipboard" : "clipboard.fill"
        }
        return item.direction == .macToPhone ? "arrow.up.doc.fill" : "arrow.down.doc.fill"
    }

    private func chooseFiles() {
        let panel = NSOpenPanel()
        panel.canChooseFiles = true
        panel.canChooseDirectories = true
        panel.allowsMultipleSelection = true
        panel.prompt = "Şifreli Gönder"
        NSApp.activate(ignoringOtherApps: true)
        if panel.runModal() == .OK {
            manager.sendFiles(panel.urls)
        }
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
            }
        }
        return found
    }
}
