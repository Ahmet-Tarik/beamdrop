import Foundation

enum TunnelState: Equatable {
    case off, starting, ready(URL), unavailable, error(String)

    var url: URL? {
        if case .ready(let url) = self { return url }
        return nil
    }

    var statusText: String {
        switch self {
        case .off: return "Uzak erişim kapalı"
        case .starting: return "Tünel başlatılıyor…"
        case .ready: return "Uzak tünel aktif"
        case .unavailable: return "cloudflared kurulu değil"
        case .error(let message): return "Tünel hatası: " + message
        }
    }
}

// Process ownership and state changes are confined to the main queue.
final class TunnelManager {
    static var executable: String? {
        ["/opt/homebrew/bin/cloudflared", "/usr/local/bin/cloudflared"]
            .first(where: FileManager.default.isExecutableFile(atPath:))
    }

    static func parseURL(_ line: String) -> URL? {
        let pattern = #"https://[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.trycloudflare\.com(?=$|[\s|])"#
        guard let range = line.range(of: pattern, options: .regularExpression) else { return nil }
        return URL(string: String(line[range]))
    }

    var onChange: ((TunnelState) -> Void)?
    private var state: TunnelState = .off {
        didSet { if state != oldValue { onChange?(state) } }
    }
    private var process: Process?
    private var pipe: Pipe?
    private var pending = Data()

    func start(port: UInt16) {
        stop()
        guard let path = Self.executable else { state = .unavailable; return }
        let child = Process()
        let output = Pipe()
        child.executableURL = URL(fileURLWithPath: path)
        child.arguments = ["tunnel", "--url", "https://127.0.0.1:\(port)", "--no-tls-verify", "--no-autoupdate"]
        child.standardError = output
        child.standardOutput = output
        process = child
        pipe = output
        state = .starting
        output.fileHandleForReading.readabilityHandler = { [weak self, weak child] handle in
            let data = handle.availableData
            if data.isEmpty { handle.readabilityHandler = nil; return }
            DispatchQueue.main.async {
                guard let self, let child, self.process === child, self.state == .starting else { return }
                self.pending.append(data)
                while let newline = self.pending.firstIndex(of: 10) {
                    let line = String(decoding: self.pending[..<newline], as: UTF8.self)
                    self.pending.removeSubrange(...newline)
                    if let url = Self.parseURL(line) { self.state = .ready(url); break }
                }
                if self.pending.count > 65536 { self.pending.removeAll() }
            }
        }
        child.terminationHandler = { [weak self] finished in
            DispatchQueue.main.async {
                guard let self, self.process === finished else { return }
                self.stop()
                self.state = .error("cloudflared kapandı (\(finished.terminationStatus))")
            }
        }
        do { try child.run() } catch {
            stop()
            state = .error(error.localizedDescription)
        }
    }

    func stop() {
        let child = process
        process = nil
        if let child, child.isRunning { child.terminate() }
        pipe?.fileHandleForReading.readabilityHandler = nil
        pipe = nil
        pending.removeAll()
        state = Self.executable == nil ? .unavailable : .off
    }
}
