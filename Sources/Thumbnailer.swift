import AppKit
import QuickLookThumbnailing

/// Small previews for files: JPEG bytes for the phone, NSImages for the menu-bar window.
enum Thumbnailer {
    /// Real content thumbnail (photo, video frame, PDF page…) as JPEG, or nil for files without one.
    static func jpeg(for url: URL, maxPixel: CGFloat = 480) -> Data? {
        let req = QLThumbnailGenerator.Request(
            fileAt: url,
            size: CGSize(width: maxPixel, height: maxPixel),
            scale: 1,
            representationTypes: .thumbnail
        )
        let sem = DispatchSemaphore(value: 0)
        var out: Data?
        QLThumbnailGenerator.shared.generateBestRepresentation(for: req) { rep, _ in
            if let cg = rep?.cgImage {
                out = NSBitmapImageRep(cgImage: cg).representation(using: .jpeg, properties: [.compressionFactor: 0.8])
            }
            sem.signal()
        }
        _ = sem.wait(timeout: .now() + 5)
        return out
    }
}

/// Loads thumbnails (or file icons) for the popover list and publishes them as they arrive.
final class ThumbStore: ObservableObject {
    static let shared = ThumbStore()
    @Published private(set) var images: [URL: NSImage] = [:]
    private var requested = Set<URL>()

    func request(_ url: URL) {
        guard !requested.contains(url) else { return }
        requested.insert(url)
        let req = QLThumbnailGenerator.Request(
            fileAt: url,
            size: CGSize(width: 88, height: 88),
            scale: NSScreen.main?.backingScaleFactor ?? 2,
            representationTypes: .all
        )
        QLThumbnailGenerator.shared.generateBestRepresentation(for: req) { [weak self] rep, _ in
            guard let image = rep?.nsImage else { return }
            DispatchQueue.main.async { self?.images[url] = image }
        }
    }

    func clear() {
        requested.removeAll()
        images.removeAll()
    }
}
