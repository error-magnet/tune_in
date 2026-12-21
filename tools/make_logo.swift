// Renders the Tune In logo: the Android TV banner and the launcher icons.
// Run from the repo root:  swift tools/make_logo.swift
import AppKit
import CoreGraphics

let res = "app/src/main/res"
let amber = CGColor(red: 1.0, green: 0.70, blue: 0.0, alpha: 1)
let orange = CGColor(red: 1.0, green: 0.42, blue: 0.0, alpha: 1)
let bgCenter = CGColor(red: 0.20, green: 0.10, blue: 0.36, alpha: 1)
let bgEdge = CGColor(red: 0.05, green: 0.04, blue: 0.08, alpha: 1)

func context(_ w: Int, _ h: Int) -> CGContext {
    let ctx = CGContext(data: nil, width: w, height: h, bitsPerComponent: 8, bytesPerRow: 0,
                        space: CGColorSpaceCreateDeviceRGB(),
                        bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)!
    ctx.setShouldAntialias(true)
    ctx.interpolationQuality = .high
    return ctx
}

func save(_ ctx: CGContext, _ path: String) {
    let rep = NSBitmapImageRep(cgImage: ctx.makeImage()!)
    let url = URL(fileURLWithPath: path)
    try? FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
    try! rep.representation(using: .png, properties: [:])!.write(to: url)
    print("wrote \(path)")
}

/// Deep purple glow fading to near-black.
func background(_ ctx: CGContext, _ w: CGFloat, _ h: CGFloat, glowAt c: CGPoint) {
    let g = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: [bgCenter, bgEdge] as CFArray, locations: [0, 1])!
    ctx.drawRadialGradient(g, startCenter: c, startRadius: 0, endCenter: c, endRadius: max(w, h) * 0.75,
                           options: [.drawsAfterEndLocation])
}

/// The TV mark, fitted in a square of side `s` whose bottom-left corner is `o` (CG coords, y up).
func drawMark(_ ctx: CGContext, origin o: CGPoint, size s: CGFloat) {
    let stroke = s * 0.075
    let body = CGRect(x: o.x + s * 0.10, y: o.y + s * 0.10, width: s * 0.80, height: s * 0.58)
    let bodyPath = CGPath(roundedRect: body, cornerWidth: s * 0.13, cornerHeight: s * 0.13, transform: nil)

    // Soft amber glow behind the TV.
    ctx.saveGState()
    ctx.setShadow(offset: .zero, blur: s * 0.18, color: CGColor(red: 1, green: 0.55, blue: 0, alpha: 0.55))
    ctx.addPath(bodyPath)
    ctx.setLineWidth(stroke)
    ctx.setStrokeColor(amber)
    ctx.strokePath()
    ctx.restoreGState()

    // Antennas + their tips, drawn as one gradient-filled outline.
    let top = CGPoint(x: o.x + s * 0.50, y: body.maxY + stroke * 0.2)
    let left = CGPoint(x: o.x + s * 0.30, y: o.y + s * 0.93)
    let right = CGPoint(x: o.x + s * 0.70, y: o.y + s * 0.93)
    // Antenna lines stop at the edge of their ring tips instead of crossing them.
    func short(_ p: CGPoint) -> CGPoint {
        let dx = top.x - p.x, dy = top.y - p.y, len = (dx * dx + dy * dy).squareRoot()
        return CGPoint(x: p.x + dx / len * stroke * 0.75, y: p.y + dy / len * stroke * 0.75)
    }
    let antenna = CGMutablePath()
    antenna.move(to: short(left)); antenna.addLine(to: top); antenna.addLine(to: short(right))
    let outline = CGMutablePath()
    outline.addPath(bodyPath.copy(strokingWithWidth: stroke, lineCap: .round, lineJoin: .round, miterLimit: 10))
    outline.addPath(antenna.copy(strokingWithWidth: stroke * 0.85, lineCap: .round, lineJoin: .round, miterLimit: 10))
    for p in [left, right] {
        let ring = CGPath(ellipseIn: CGRect(x: p.x - stroke * 0.75, y: p.y - stroke * 0.75, width: stroke * 1.5, height: stroke * 1.5), transform: nil)
        outline.addPath(ring.copy(strokingWithWidth: stroke * 0.6, lineCap: .round, lineJoin: .round, miterLimit: 10))
    }
    ctx.saveGState()
    ctx.addPath(outline)
    ctx.clip()
    let g = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: [amber, orange] as CFArray, locations: [0, 1])!
    ctx.drawLinearGradient(g, start: CGPoint(x: o.x, y: o.y + s), end: CGPoint(x: o.x + s, y: o.y), options: [])
    ctx.restoreGState()

    // Play button in the screen, slightly right of centre so it looks optically centred.
    let cx = body.midX + s * 0.025, cy = body.midY
    let r = s * 0.16
    let tri = CGMutablePath()
    tri.move(to: CGPoint(x: cx - r * 0.75, y: cy + r))
    tri.addLine(to: CGPoint(x: cx + r, y: cy))
    tri.addLine(to: CGPoint(x: cx - r * 0.75, y: cy - r))
    tri.closeSubpath()
    let rounded = tri.copy(strokingWithWidth: s * 0.035, lineCap: .round, lineJoin: .round, miterLimit: 10)
    ctx.setFillColor(CGColor(gray: 1, alpha: 1))
    ctx.addPath(tri); ctx.fillPath()
    ctx.addPath(rounded); ctx.fillPath()
}

func text(_ ctx: CGContext, _ s: NSAttributedString, at p: CGPoint) {
    NSGraphicsContext.saveGraphicsState()
    NSGraphicsContext.current = NSGraphicsContext(cgContext: ctx, flipped: false)
    s.draw(at: p)
    NSGraphicsContext.restoreGraphicsState()
}

func font(_ names: [String], _ size: CGFloat) -> NSFont {
    for n in names { if let f = NSFont(name: n, size: size) { return f } }
    return NSFont.boldSystemFont(ofSize: size)
}

// ---- Android TV banner (320 x 180 dp) ----
func banner(scale: CGFloat) -> CGContext {
    let w = 320 * scale, h = 180 * scale
    let ctx = context(Int(w), Int(h))
    background(ctx, w, h, glowAt: CGPoint(x: w * 0.22, y: h * 0.5))
    let markSize = h * 0.60
    drawMark(ctx, origin: CGPoint(x: w * 0.06, y: (h - markSize) / 2 - h * 0.02), size: markSize)

    let x = w * 0.09 + markSize
    let avail = w * 0.94 - x
    func wordmark(_ size: CGFloat) -> NSMutableAttributedString {
        let f = font(["Futura-Bold", "AvenirNext-Heavy"], size)
        let m = NSMutableAttributedString(string: "TUNE ", attributes: [.font: f, .foregroundColor: NSColor.white, .kern: size * 0.04])
        m.append(NSAttributedString(string: "IN", attributes: [.font: f, .foregroundColor: NSColor(cgColor: amber)!, .kern: size * 0.04]))
        return m
    }
    var size = h * 0.24
    while wordmark(size).size().width > avail { size *= 0.97 }
    let word = wordmark(size)
    func tagline(_ ts: CGFloat) -> NSAttributedString {
        NSAttributedString(string: "MOVIES · ALWAYS ON", attributes: [
            .font: font(["AvenirNext-DemiBold", "Futura-Medium"], ts), .foregroundColor: NSColor(white: 1, alpha: 0.6), .kern: ts * 0.22,
        ])
    }
    var ts = size * 0.30
    while tagline(ts).size().width > word.size().width { ts *= 0.97 }
    let tag = tagline(ts)
    let wordH = word.size().height
    let blockH = wordH + tag.size().height * 0.9
    let y0 = (h - blockH) / 2
    text(ctx, tag, at: CGPoint(x: x + h * 0.012, y: y0))
    text(ctx, word, at: CGPoint(x: x, y: y0 + tag.size().height * 0.8))
    return ctx
}

// ---- Launcher icons ----
/// Full icon with background (legacy launchers, phones, Play-style previews).
func icon(px: Int, round: Bool) -> CGContext {
    let s = CGFloat(px)
    let ctx = context(px, px)
    let shape = round ? CGPath(ellipseIn: CGRect(x: 0, y: 0, width: s, height: s), transform: nil)
        : CGPath(roundedRect: CGRect(x: 0, y: 0, width: s, height: s), cornerWidth: s * 0.22, cornerHeight: s * 0.22, transform: nil)
    ctx.addPath(shape); ctx.clip()
    background(ctx, s, s, glowAt: CGPoint(x: s / 2, y: s / 2))
    drawMark(ctx, origin: CGPoint(x: s * 0.14, y: s * 0.12), size: s * 0.72)
    return ctx
}

/// Adaptive icon foreground (108 dp canvas, mark inside the 66 dp safe zone).
func foreground(px: Int) -> CGContext {
    let s = CGFloat(px)
    let ctx = context(px, px)
    drawMark(ctx, origin: CGPoint(x: s * 0.22, y: s * 0.20), size: s * 0.56)
    return ctx
}

func adaptiveBackground(px: Int) -> CGContext {
    let s = CGFloat(px)
    let ctx = context(px, px)
    background(ctx, s, s, glowAt: CGPoint(x: s / 2, y: s / 2))
    return ctx
}

let densities: [(String, CGFloat)] = [("mdpi", 1), ("hdpi", 1.5), ("xhdpi", 2), ("xxhdpi", 3), ("xxxhdpi", 4)]
for (d, k) in densities {
    save(icon(px: Int(48 * k), round: false), "\(res)/mipmap-\(d)/ic_launcher.png")
    save(icon(px: Int(48 * k), round: true), "\(res)/mipmap-\(d)/ic_launcher_round.png")
    save(foreground(px: Int(108 * k)), "\(res)/mipmap-\(d)/ic_launcher_foreground.png")
    save(adaptiveBackground(px: Int(108 * k)), "\(res)/mipmap-\(d)/ic_launcher_background.png")
}
// Banner: Android TV picks drawable-xhdpi (320x180 px); higher densities for crisp 4K launchers.
save(banner(scale: 1), "\(res)/drawable-mdpi/banner.png")
save(banner(scale: 2), "\(res)/drawable-xhdpi/banner.png")
save(banner(scale: 4), "\(res)/drawable-xxxhdpi/banner.png")
// Big previews for sharing / checking.
save(banner(scale: 4), "art/banner_1280x720.png")
save(icon(px: 512, round: false), "art/icon_512.png")
