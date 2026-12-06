import Foundation
import Network
import UniformTypeIdentifiers

struct ConnectedClientInfo: Identifiable {
    let id: String
    let name: String
    let via: String
    let connectedAt: TimeInterval

    var json: [String: Any] {
        ["id": id, "name": name, "via": via, "connectedAt": connectedAt]
    }
}

enum TransferDirection: String, Codable {
    case macToPhone
    case phoneToMac
}

enum TransferKind: String, Codable {
    case file
    case clipboard
}

enum TransferState: String, Codable {
    case active
    case completed
    case failed

    var label: String {
        switch self {
        case .active: return "Aktarılıyor"
        case .completed: return "Tamamlandı"
        case .failed: return "Hata"
        }
    }
}

struct TransferItem: Identifiable {
    let id: String
    let kind: TransferKind
    let direction: TransferDirection
    var title: String
    var subtitle: String
    var fileURL: URL?
    var fileSize: Int64
    let mimeType: String
    let totalChunks: Int
    let timestamp: Date
    var isTempArchive: Bool = false
    var fromClipboard: Bool = false
    /// Full clipboard text (title is only a short preview)
    var fullText: String? = nil
    /// Current transfer lifecycle state
    var state: TransferState = .completed
    /// Active transfer progress (0.0...1.0), nil when completed/idle
    var progress: Double? = nil
    /// Optional status label while in progress or failed
    var statusText: String? = nil

    var bytesPerSecond: Double = 0
    var sampledBytes: Int64 = 0
    var sampleTime = ProcessInfo.processInfo.systemUptime

    mutating func recordProgress(bytes: Int64) {
        let now = ProcessInfo.processInfo.systemUptime
        let elapsed = now - sampleTime
        if bytes > sampledBytes && elapsed > 0 {
            bytesPerSecond = Double(bytes - sampledBytes) / elapsed
            sampledBytes = bytes
            sampleTime = now
        }
    }

    var isImage: Bool { mimeType.hasPrefix("image/") }

    var formattedSize: String {
        if kind == .clipboard && fileURL == nil { return "Metin" }
        return ByteCountFormatter.string(fromByteCount: fileSize, countStyle: .file)
    }

    /// Creating a DateFormatter is expensive; the list re-renders often, so share one.
    private static let timeFormatter: DateFormatter = {
        let df = DateFormatter()
        df.dateFormat = "HH:mm"
        return df
    }()

    var formattedTime: String { Self.timeFormatter.string(from: timestamp) }
}

struct OutgoingFileOffer {
    let id: String
    let fileURL: URL
    let filename: String
    let mimeType: String
    let fileSize: Int64
    let totalChunks: Int
    let createdAt: Date
    let isTempArchive: Bool
    /// Came from the Mac clipboard (e.g. a screenshot): the phone also puts it on its own clipboard.
    var fromClipboard: Bool = false
    /// Pre-encrypted metadata JSON cached once at offer creation.
    let encMeta: String
}

final class IncomingUploadSession {
    let id: String
    let filename: String
    let mimeType: String
    let expectedSize: Int64
    let totalChunks: Int
    let tempFileURL: URL
    let fromClipboard: Bool
    var receivedChunks: Set<Int> = []
    var receivedBytes: Int64 = 0
    let fileHandle: FileHandle
    var lastActivity: Date = Date()
    var inFlightWrites: Int = 0
    var isClosed: Bool = false
    var pendingCancel: Bool = false
    var pendingFinishConn: NWConnection? = nil

    init(
        id: String,
        filename: String,
        mimeType: String,
        expectedSize: Int64,
        totalChunks: Int,
        tempFileURL: URL,
        fromClipboard: Bool,
        fileHandle: FileHandle
    ) {
        self.id = id
        self.filename = filename
        self.mimeType = mimeType
        self.expectedSize = expectedSize
        self.totalChunks = totalChunks
        self.tempFileURL = tempFileURL
        self.fromClipboard = fromClipboard
        self.fileHandle = fileHandle
    }
}

enum MimeTypeHelper {
    static func mimeType(for url: URL) -> String {
        let ext = url.pathExtension
        if !ext.isEmpty, let utType = UTType(filenameExtension: ext),
           let mime = utType.preferredMIMEType {
            return mime
        }
        return "application/octet-stream"
    }

    static func sanitizedFilename(_ raw: String) -> String {
        let noControls = String(raw.unicodeScalars.filter { $0.value >= 0x20 && $0.value != 0x7F })
        let trimmedRaw = noControls.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmedRaw.isEmpty || trimmedRaw == "." || trimmedRaw == ".." {
            return "dosya_\(Int(Date().timeIntervalSince1970))"
        }
        let normalizedSlashes = trimmedRaw.replacingOccurrences(of: "\\", with: "/")
        let base = (normalizedSlashes as NSString).lastPathComponent
        var cleaned = base
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: ":", with: "_")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        while cleaned.hasPrefix(".") {
            cleaned.removeFirst()
        }
        cleaned = cleaned.trimmingCharacters(in: .whitespacesAndNewlines)
        if cleaned.isEmpty {
            return "dosya_\(Int(Date().timeIntervalSince1970))"
        }
        if cleaned.count > 200 {
            let ext = (cleaned as NSString).pathExtension
            let stem = (cleaned as NSString).deletingPathExtension
            if !ext.isEmpty && ext.count < 24 {
                let maxStem = max(1, 200 - ext.count - 1)
                cleaned = "\(String(stem.prefix(maxStem))).\(ext)"
            } else {
                cleaned = String(cleaned.prefix(200))
            }
        }
        return cleaned
    }
}
