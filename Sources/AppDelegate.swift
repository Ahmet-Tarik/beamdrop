import AppKit
import SwiftUI

final class StatusItemDropView: NSView {
    var onFilesDropped: (([URL]) -> Void)?
    var onTextDropped: ((String) -> Void)?
    var onClick: (() -> Void)?
    weak var targetButton: NSStatusBarButton?

    override init(frame frameRect: NSRect) {
        super.init(frame: frameRect)
        registerForDraggedTypes([.fileURL, .string])
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func mouseDown(with event: NSEvent) {
        onClick?()
    }

    override func rightMouseDown(with event: NSEvent) {
        onClick?()
    }

    override func draggingEntered(_ sender: NSDraggingInfo) -> NSDragOperation {
        let pb = sender.draggingPasteboard
        if pb.canReadObject(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) ||
           pb.string(forType: .string) != nil {
            targetButton?.highlight(true)
            return .copy
        }
        return []
    }

    override func draggingExited(_ sender: NSDraggingInfo?) {
        targetButton?.highlight(false)
    }

    override func draggingEnded(_ sender: NSDraggingInfo) {
        targetButton?.highlight(false)
    }

    override func performDragOperation(_ sender: NSDraggingInfo) -> Bool {
        targetButton?.highlight(false)
        let pb = sender.draggingPasteboard
        if let urls = pb.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL], !urls.isEmpty {
            onFilesDropped?(urls)
            return true
        }
        if let text = pb.string(forType: .string), !text.isEmpty {
            onTextDropped?(text)
            return true
        }
        return false
    }
}

final class AppDelegate: NSObject, NSApplicationDelegate {
    private var statusItem: NSStatusItem!
    private var popover: NSPopover!
    private var transferManager: TransferManager!
    private let uiState = MenuUIState()
    private var eventMonitor: Any?

    func applicationDidFinishLaunching(_ notification: Notification) {
        transferManager = TransferManager()

        let popover = NSPopover()
        popover.contentSize = NSSize(width: 368, height: 540)
        // Stays open while the user goes to Finder to drag files in; closed via the icon or Esc.
        popover.behavior = .applicationDefined
        popover.contentViewController = NSHostingController(rootView: MenuBarView(manager: transferManager, uiState: uiState))
        self.popover = popover

        statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        if let button = statusItem.button {
            configureStatusIcon(button: button, active: false)
            button.toolTip = "BeamDrop — Dosyayı buraya sürükle veya tıkla"

            let dropView = StatusItemDropView(frame: button.bounds)
            dropView.autoresizingMask = [.width, .height]
            dropView.targetButton = button
            dropView.onClick = { [weak self] in
                self?.togglePopover()
            }
            dropView.onFilesDropped = { [weak self] urls in
                self?.transferManager.sendFiles(urls)
                self?.flashIcon()
            }
            dropView.onTextDropped = { [weak self] text in
                self?.transferManager.sendClipboard(text)
                self?.flashIcon()
            }
            button.addSubview(dropView)
        }

        transferManager.onActivityFlash = { [weak self] in
            self?.flashIcon()
        }

        transferManager.start()

        eventMonitor = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { [weak self] event in
            guard let self = self, self.popover.isShown else { return event }
            if event.keyCode == 53 { // Esc: close Settings or QR first, then popover
                if self.uiState.showSettings {
                    self.uiState.showSettings = false
                    return nil
                }
                if self.uiState.showQR {
                    self.uiState.showQR = false
                    return nil
                }
                self.popover.performClose(nil)
                return nil
            }
            let mods = event.modifierFlags.intersection(.deviceIndependentFlagsMask)
            let key = event.charactersIgnoringModifiers?.lowercased()
            // ⌘O sends files
            if mods == .command, key == "o" {
                self.transferManager.chooseAndSendFiles()
                return nil
            }
            // ⌘⇧V sends clipboard anytime; ⌘V also sends clipboard when not typing in a text field
            if mods == [.command, .shift], key == "v" {
                self.transferManager.sendPasteboardContents()
                self.flashIcon()
                return nil
            }
            if mods == .command, key == "v",
               !(NSApp.keyWindow?.firstResponder is NSTextView) {
                self.transferManager.sendPasteboardContents()
                self.flashIcon()
                return nil
            }
            return event
        }
    }

    func applicationWillTerminate(_ notification: Notification) {
        if let monitor = eventMonitor {
            NSEvent.removeMonitor(monitor)
        }
        transferManager?.stop()
    }

    func application(_ sender: NSApplication, openFiles filenames: [String]) {
        let urls = filenames.map { URL(fileURLWithPath: $0) }
        transferManager?.sendFiles(urls)
        flashIcon()
        sender.reply(toOpenOrPrint: .success)
    }

    private func togglePopover() {
        guard let button = statusItem.button else { return }
        if popover.isShown {
            popover.performClose(nil)
        } else {
            NSApp.activate(ignoringOtherApps: true)
            popover.show(relativeTo: button.bounds, of: button, preferredEdge: .minY)
        }
    }

    private func configureStatusIcon(button: NSStatusBarButton, active: Bool) {
        let symbolName = active ? "arrow.up.arrow.down.circle.fill" : "paperplane.circle.fill"
        if let img = NSImage(systemSymbolName: symbolName, accessibilityDescription: "BeamDrop") {
            img.isTemplate = true
            button.image = img
        } else {
            button.title = "🔒"
        }
    }

    private func flashIcon() {
        guard let button = statusItem.button else { return }
        configureStatusIcon(button: button, active: true)
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.0) { [weak self] in
            guard let self = self, let btn = self.statusItem.button else { return }
            self.configureStatusIcon(button: btn, active: false)
        }
    }
}
