import AppKit
import NearlaneCore
import SwiftUI

extension VideoSource {
    var title: String { self == .camera ? "Phone Camera" : "Phone Screen" }
    var symbol: String { self == .camera ? "camera" : "rectangle.on.rectangle" }
}

/// Only the picture, so it can be shared or recorded as a window. The controls are in the title bar.
struct VideoWindow: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var video: PhoneVideo
    @AppStorage("videoOnTop") private var onTop = false
    @State private var window: NSWindow?

    var body: some View {
        ZStack {
            Color.black
            VideoPicture(screen: video.screen, phone: video.source == .screen ? video.phone : nil, takesKeys: video.isOperable).opacity(video.phase == .live && video.size != nil ? 1 : 0)
                .accessibilityLabel(video.source.title).accessibilityHidden(video.phase != .live)
            if video.phase != .live || video.size == nil { message }
        }
        .overlay(alignment: .bottom) { if video.refused { howToOperate } }
        .animation(.easeOut(duration: 0.2), value: video.refused)
        .frame(minWidth: 240, minHeight: 240)
        .navigationTitle(video.source.title)
        .toolbar { toolbar }
        .background { WindowFinder { window = $0; arrange() } }
        .onChange(of: video.size) { arrange() }
        .onChange(of: onTop) { arrange() }
        .onChange(of: video.isOperable) { arrange() }
        // Closing the window turns the camera off. Both, because this must never be missed.
        .onReceive(NotificationCenter.default.publisher(for: NSWindow.willCloseNotification)) { note in
            if let window, note.object as? NSWindow === window { video.stop() }
        }
        .onDisappear { video.stop() }
    }

    @ToolbarContentBuilder private var toolbar: some ToolbarContent {
        ToolbarItemGroup(placement: .primaryAction) {
            if video.isOperable {
                Button("Back", systemImage: "chevron.backward") { video.phone.press(.back) }.help("Back on the phone (Esc)")
                Button("Home", systemImage: "circle") { video.phone.press(.home) }.help("Home on the phone")
                Button("Recent Apps", systemImage: "square.on.square") { video.phone.press(.recents) }.help("Recent apps on the phone")
            }
            if video.phase == .live, video.source == .camera {
                Button("Switch Camera", systemImage: "arrow.triangle.2.circlepath.camera") { video.switchCamera() }.help("Use the phone's other camera")
            }
            Toggle(isOn: $onTop) { Label("Keep on Top", systemImage: onTop ? "pin.fill" : "pin") }.help("Keep this window above others")
            if video.isActive { Button("Stop", systemImage: "stop.fill") { video.stop() }.help("Stop showing the phone") }
        }
    }

    private var howToOperate: some View {
        Group {
            if video.control == nil { Text("Update Nearlane on the phone to click and type here.") }
            else { Text("To click and type here, open Nearlane on the phone and tap **Allow Control** under Show on your Mac.") }
        }
        .multilineTextAlignment(.center).fixedSize(horizontal: false, vertical: true).foregroundStyle(.white)
        .padding(12).background(.black.opacity(0.8), in: RoundedRectangle(cornerRadius: 12)).padding(12)
        .allowsHitTesting(false).transition(.opacity)
    }

    private var message: some View {
        VStack(spacing: 12) {
            switch video.phase {
            case .asking, .live: ProgressView().controlSize(.large)
            case .waiting:
                Image(systemName: "hand.tap").font(.system(size: 34))
                Text("Answer on your phone").font(.title3.weight(.bold))
                Text("Open Nearlane there if you don't see a question.")
            case .off: buttons
            case .ended(let why):
                Text(why).fontWeight(.semibold)
                buttons
            }
        }
        .multilineTextAlignment(.center).foregroundStyle(.white).padding(24).frame(maxWidth: 340)
        .environment(\.colorScheme, .dark)
    }

    @ViewBuilder private var buttons: some View {
        if let phone = model.snapshot.devices.first(where: { $0.id == video.device && $0.connected }) ?? model.target {
            Button("Use Phone Camera") { video.start(.camera, on: phone.id) }.buttonStyle(.pill)
            Button("Mirror Phone Screen") { video.start(.screen, on: phone.id) }.buttonStyle(.pill)
        } else {
            Text("Your phone isn't connected.")
        }
    }

    /// Gives the window the picture's shape, at about the size it already has.
    private func arrange() {
        guard let window else { return }
        window.level = onTop ? .floating : .normal
        // Makes room for the phone's buttons, which matter more.
        window.titleVisibility = video.isOperable ? .hidden : .visible
        guard let size = video.size, size.width > 0, size.height > 0 else { window.contentResizeIncrements = NSSize(width: 1, height: 1); return }
        let bar = window.frame.height - window.contentLayoutRect.height
        let limit = (window.screen ?? NSScreen.main)?.visibleFrame ?? window.frame
        let now = window.contentLayoutRect.size
        // Same area, so turning the phone doesn't make the window jump in size.
        let scale = min(sqrt(max(now.width * now.height, 200_000) / (size.width * size.height)),
                        limit.width * 0.9 / size.width, (limit.height * 0.9 - bar) / size.height)
        let fitted = NSSize(width: (size.width * scale).rounded(), height: (size.height * scale).rounded() + bar)
        var frame = NSRect(x: window.frame.midX - fitted.width / 2, y: window.frame.maxY - fitted.height, width: fitted.width, height: fitted.height)
        frame.origin.x = min(max(frame.minX, limit.minX), limit.maxX - frame.width)
        frame.origin.y = min(max(frame.minY, limit.minY), limit.maxY - frame.height)
        window.setFrame(frame, display: true, animate: false)
    }
}

/// Reports the window a view is in.
private struct WindowFinder: NSViewRepresentable {
    let found: (NSWindow?) -> Void

    func makeNSView(context _: Context) -> NSView { Finder(found) }
    func updateNSView(_: NSView, context _: Context) {}

    private final class Finder: NSView {
        let found: (NSWindow?) -> Void
        init(_ found: @escaping (NSWindow?) -> Void) { self.found = found; super.init(frame: .zero) }
        @available(*, unavailable) required init?(coder _: NSCoder) { nil }
        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            let window = window
            DispatchQueue.main.async { self.found(window) }
        }
    }
}
