import Foundation
import UniformTypeIdentifiers

enum TransferDirection: String, Codable {
    case macToPhone
    case phoneToMac
}

enum TransferKind: String, Codable {
    case file
    case clipboard
}

struct TransferItem: Identifiable {
    let id: String
    let kind: TransferKind
    let direction: TransferDirection
    let title: String
    let subtitle: String
    let fileURL: URL?
    let fileSize: Int64
    let mimeType: String
    let totalChunks: Int
    let timestamp: Date
    var isTempArchive: Bool = false
    /// Full clipboard text (title is only a short preview)
    var fullText: String? = nil

    var formattedSize: String {
        if kind == .clipboard { return "Metin" }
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
}

struct IncomingUploadSession {
    let id: String
    let filename: String
    let mimeType: String
    let expectedSize: Int64
    let totalChunks: Int
    let tempFileURL: URL
    var receivedChunks: Set<Int>
    let fileHandle: FileHandle
    var lastActivity: Date = Date()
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
        let trimmedRaw = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmedRaw.isEmpty || trimmedRaw == "." || trimmedRaw == ".." {
            return "dosya_\(Int(Date().timeIntervalSince1970))"
        }
        let base = (trimmedRaw as NSString).lastPathComponent
        let cleaned = base
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: ":", with: "_")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        if cleaned.isEmpty || cleaned == "." || cleaned == ".." {
            return "dosya_\(Int(Date().timeIntervalSince1970))"
        }
        return cleaned
    }
}
