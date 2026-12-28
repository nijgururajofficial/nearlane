import AppKit
import ImageIO
import NearlaneCore
import SwiftUI
import UniformTypeIdentifiers

/// What a phone looks like. Kept in memory only.
struct PhoneWallpaper {
    var hash: String?
    var colors: [Color] = []
    var image: NSImage?
}

/// Sends a small copy of this Mac's wallpaper to its phones. macOS doesn't announce wallpaper changes, so it looks
/// every 30 seconds while a phone is connected.
@MainActor
final class MacWallpaper: ObservableObject {
    static let offKey = "wallpaperHidden"

    @Published var shared = !UserDefaults.standard.bool(forKey: offKey) {
        didSet { UserDefaults.standard.set(!shared, forKey: Self.offKey); seen = nil; apply() }
    }
    var server: HostServer?
    var hasPhone = false { didSet { if hasPhone != oldValue { apply() } } }

    private struct Source: Equatable { let url: URL; let dark: Bool }
    private struct Seen: Equatable { let source: Source; let modified: Date? }
    private var seen: Seen?
    private var working = false
    private var timer: Timer?

    private func apply() {
        timer?.invalidate()
        timer = nil
        guard shared else { server?.setWallpaper(nil); return }
        guard hasPhone else { return }
        check()
        let timer = Timer(timeInterval: 30, repeats: true) { [weak self] _ in MainActor.assumeIsolated { self?.check() } }
        timer.tolerance = 10
        RunLoop.main.add(timer, forMode: .common)
        self.timer = timer
    }

    private func check() {
        guard !working, let screen = NSScreen.screens.first, let url = NSWorkspace.shared.desktopImageURL(for: screen) else { return }
        let source = Source(url: url, dark: NSApp.effectiveAppearance.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua)
        let last = seen
        working = true
        // Reading can wait on a question from macOS when the picture is in Desktop, Documents or Downloads.
        Task.detached(priority: .utility) {
            let now = Seen(source: source, modified: try? url.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate)
            let jpeg = now == last ? nil : Self.jpeg(url, dark: source.dark)
            await self.finish(now, jpeg)
        }
    }

    private func finish(_ now: Seen, _ jpeg: Data?) {
        working = false
        guard shared, now != seen else { return }
        seen = now
        server?.setWallpaper(jpeg)
    }

    private nonisolated static func jpeg(_ url: URL, dark: Bool) -> Data? {
        guard let source = CGImageSourceCreateWithURL(url as CFURL, nil),
              let image = thumbnail(source, at: index(in: source, dark: dark)) else { return nil }
        for quality in [0.8, 0.5, 0.25] {
            let data = NSMutableData()
            guard let out = CGImageDestinationCreateWithData(data, UTType.jpeg.identifier as CFString, 1, nil) else { return nil }
            CGImageDestinationAddImage(out, image, [kCGImageDestinationLossyCompressionQuality: quality] as CFDictionary)
            if CGImageDestinationFinalize(out), data.length <= HostServer.maxWallpaperBytes { return data as Data }
        }
        return nil
    }

    /// Wallpapers with a light and a dark picture say which is which in their metadata.
    private nonisolated static func index(in source: CGImageSource, dark: Bool) -> Int {
        guard CGImageSourceGetCount(source) > 1, let meta = CGImageSourceCopyMetadataAtIndex(source, 0, nil),
              let text = CGImageMetadataCopyStringValueWithPath(meta, nil, "apple_desktop:apr" as CFString) as String?,
              let data = Data(base64Encoded: text),
              let plist = try? PropertyListSerialization.propertyList(from: data, format: nil) as? [String: Int],
              let index = plist[dark ? "d" : "l"], (0..<CGImageSourceGetCount(source)).contains(index)
        else { return CGImageSourceGetPrimaryImageIndex(source) }
        return index
    }

    nonisolated static func thumbnail(_ source: CGImageSource, at index: Int = 0) -> CGImage? {
        CGImageSourceCreateThumbnailAtIndex(source, index, [
            kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: 1200,
        ] as CFDictionary)
    }
}

/// The phone, wearing its own wallpaper.
struct PhonePicture: View {
    let wallpaper: PhoneWallpaper?
    let connected: Bool

    var body: some View {
        GeometryReader { area in
            let width = area.size.width
            let shape = RoundedRectangle(cornerRadius: width * 0.16, style: .continuous)
            Color.clear
                .overlay { screen }
                .overlay(alignment: .top) {
                    VStack(spacing: width * 0.13) {
                        Circle().fill(.black).frame(width: width * 0.07)
                        TimelineView(.everyMinute) { time in
                            Text(time.date, format: .dateTime.hour(.defaultDigits(amPM: .omitted)).minute())
                                .font(.system(size: width * 0.24, weight: .semibold)).monospacedDigit()
                                .foregroundStyle(.white).shadow(color: .black.opacity(0.45), radius: 3)
                        }
                    }
                    .padding(.top, width * 0.09)
                }
                .clipShape(shape)
                .overlay { shape.strokeBorder(Color(white: 0.12), lineWidth: width * 0.035) }
                .overlay { shape.strokeBorder(.white.opacity(0.18), lineWidth: 1) }
                .saturation(connected ? 1 : 0.2).opacity(connected ? 1 : 0.6)
                .shadow(color: .black.opacity(0.22), radius: 10, y: 5)
        }
        .aspectRatio(9 / 19.5, contentMode: .fit)
        .accessibilityHidden(true)
    }

    @ViewBuilder private var screen: some View {
        if let image = wallpaper?.image {
            Image(nsImage: image).resizable().scaledToFill()
        } else {
            let colors = wallpaper?.colors ?? []
            LinearGradient(colors: colors.isEmpty ? [Color(hex: 0x3F74E8), Color(hex: 0x9CC0FF)] : colors.count == 1 ? colors + colors : colors,
                           startPoint: .topLeading, endPoint: .bottomTrailing)
        }
    }
}

extension Color {
    fileprivate init(hex: Int) {
        self.init(.sRGB, red: Double(hex >> 16 & 255) / 255, green: Double(hex >> 8 & 255) / 255, blue: Double(hex & 255) / 255)
    }
    /// `#RRGGBB`
    init?(wire: String) {
        guard wire.count == 7, wire.first == "#", let hex = Int(wire.dropFirst(), radix: 16), hex >= 0 else { return nil }
        self.init(hex: hex)
    }
}
