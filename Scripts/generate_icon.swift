import AppKit

let outPath = CommandLine.arguments[1]
let size = 512
let rep = NSBitmapImageRep(
    bitmapDataPlanes: nil,
    pixelsWide: size,
    pixelsHigh: size,
    bitsPerSample: 8,
    samplesPerPixel: 4,
    hasAlpha: true,
    isPlanar: false,
    colorSpaceName: .deviceRGB,
    bytesPerRow: 0,
    bitsPerPixel: 0
)!

NSGraphicsContext.saveGraphicsState()
NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: rep)

let rect = NSRect(x: 0, y: 0, width: size, height: size)
let bgPath = NSBezierPath(roundedRect: rect.insetBy(dx: 24, dy: 24), xRadius: 108, yRadius: 108)
let grad = NSGradient(colors: [
    NSColor(calibratedRed: 0.14, green: 0.45, blue: 0.98, alpha: 1.0),
    NSColor(calibratedRed: 0.36, green: 0.28, blue: 0.94, alpha: 1.0)
])!
grad.draw(in: bgPath, angle: -45)

let cfg = NSImage.SymbolConfiguration(pointSize: 210, weight: .semibold)
if let sym = NSImage(systemSymbolName: "paperplane.fill", accessibilityDescription: nil)?.withSymbolConfiguration(cfg) {
    let tinted = NSImage(size: sym.size)
    tinted.lockFocus()
    NSColor.white.set()
    let symRect = NSRect(origin: .zero, size: sym.size)
    sym.draw(in: symRect)
    symRect.fill(using: .sourceAtop)
    tinted.unlockFocus()

    let drawRect = NSRect(
        x: (CGFloat(size) - sym.size.width) / 2 - 12,
        y: (CGFloat(size) - sym.size.height) / 2 + 12,
        width: sym.size.width,
        height: sym.size.height
    )
    tinted.draw(in: drawRect)
}

// Small green lock badge
let badgeRect = NSRect(x: 318, y: 56, width: 126, height: 126)
let badgePath = NSBezierPath(ovalIn: badgeRect)
NSColor(calibratedRed: 0.12, green: 0.78, blue: 0.42, alpha: 1.0).setFill()
badgePath.fill()
NSColor.white.setStroke()
badgePath.lineWidth = 10
badgePath.stroke()

let lockCfg = NSImage.SymbolConfiguration(pointSize: 56, weight: .bold)
if let lockSym = NSImage(systemSymbolName: "lock.fill", accessibilityDescription: nil)?.withSymbolConfiguration(lockCfg) {
    let tintedLock = NSImage(size: lockSym.size)
    tintedLock.lockFocus()
    NSColor.white.set()
    let r = NSRect(origin: .zero, size: lockSym.size)
    lockSym.draw(in: r)
    r.fill(using: .sourceAtop)
    tintedLock.unlockFocus()

    let drawLock = NSRect(
        x: badgeRect.midX - lockSym.size.width / 2,
        y: badgeRect.midY - lockSym.size.height / 2,
        width: lockSym.size.width,
        height: lockSym.size.height
    )
    tintedLock.draw(in: drawLock)
}

NSGraphicsContext.restoreGraphicsState()

if let pngData = rep.representation(using: .png, properties: [:]) {
    try pngData.write(to: URL(fileURLWithPath: outPath))
}
