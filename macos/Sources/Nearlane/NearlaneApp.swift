import AppKit
import SwiftUI

@main
struct NearlaneApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) private var delegate
    @StateObject private var model = AppModel()
    @AppStorage(Appearance.key) private var appearance = Appearance.system

    var body: some Scene {
        Window("Nearlane", id: WindowID.main) {
            MainView().modifier(Models(model: model))
        }
        .defaultSize(width: 1_180, height: 760)
        .windowResizability(.contentMinSize)
        .commands {
            CommandGroup(before: .sidebar) {
                ForEach(Array(MainTab.allCases.enumerated()), id: \.element) { index, tab in
                    Button(tab.rawValue) { model.tab = tab; delegate.openMain?() }
                        .keyboardShortcut(KeyEquivalent(Character("\(index + 1)")))
                }
                Divider()
                Picker("Appearance", selection: $appearance) {
                    Text("Match System").tag(Appearance.system)
                    Text("Light").tag(Appearance.light)
                    Text("Dark").tag(Appearance.dark)
                }
                .onChange(of: appearance) { appearance.apply() }
                Divider()
            }
            CommandMenu("Phone") {
                ForEach(QuickAction.allCases) { action in
                    Button(action.title) { model.perform(action) }.keyboardShortcut(action.key, modifiers: QuickAction.modifiers)
                }
                .disabled(model.connectedCount == 0)
                Divider()
                Button("Use Phone Camera") { model.show(.camera) }.disabled(model.connectedCount == 0)
                Button("Mirror Phone Screen") { model.show(.screen) }.disabled(model.connectedCount == 0)
                Divider()
                Toggle("Sync Clipboard", isOn: Binding(get: { !model.tools.clipboard.paused }, set: { model.tools.clipboard.paused = !$0 }))
            }
            CommandGroup(replacing: .help) { Button("Privacy") { PrivacyPage.open() } }
            CommandGroup(replacing: .newItem) {
                Button("Send to Phone…") { delegate.openSend?() }.keyboardShortcut("s", modifiers: [.command, .shift])
                    .disabled(model.connectedCount == 0)
            }
        }

        Window("Send to Phone", id: WindowID.send) {
            SendView().modifier(Models(model: model))
        }
        .windowResizability(.contentSize)
        .defaultPosition(.center)

        Window("Phone Camera", id: WindowID.video) {
            VideoWindow().modifier(Models(model: model))
        }
        .defaultSize(width: 720, height: 480)
        .defaultPosition(.center)
        .commandsRemoved()

        Settings {
            SettingsView().modifier(Models(model: model))
        }

        MenuBarExtra {
            PopoverView().modifier(Models(model: model))
        } label: {
            MenuBarIcon(delegate: delegate).environmentObject(model)
        }
        .menuBarExtraStyle(.window)
    }
}

/// Everything the views read.
private struct Models: ViewModifier {
    let model: AppModel
    func body(content: Content) -> some View {
        content.environmentObject(model).environmentObject(model.notifications)
            .environmentObject(model.files).environmentObject(model.tools).environmentObject(model.tools.clipboard).environmentObject(model.tools.wallpaper)
            .environmentObject(model.login).environmentObject(model.shortcuts).environmentObject(model.video).environmentObject(model.webcam)
    }
}

enum WindowID {
    static let send = "send"
    static let main = "main"
    static let video = "video"
}

/// Shows the Dock icon only while a window is open. The menu bar item is always there.
final class AppDelegate: NSObject, NSApplicationDelegate {
    /// SwiftUI opens the main window by itself, a moment after launch. macOS 14 has no way to prevent that.
    private func closeFirstWindow() {
        Task { @MainActor in
            for _ in 0..<150 {
                if let window = NSApp.windows.first(where: { $0.isVisible && $0.styleMask.contains(.titled) }) { return window.close() }
                try? await Task.sleep(for: .milliseconds(20))
            }
        }
    }

    func applicationDidFinishLaunching(_: Notification) {
        Appearance.saved.apply()
        if LoginItem.openedThisLaunch {
            NSApp.setActivationPolicy(.accessory)
            closeFirstWindow()
        } else {
            NSApp.setActivationPolicy(.regular)
            NSApp.activate()
        }
        NotificationCenter.default.addObserver(
            self, selector: #selector(windowWillClose), name: NSWindow.willCloseNotification, object: nil)
    }

    /// Opening the app again from Finder or Spotlight brings the main window back.
    func applicationShouldHandleReopen(_: NSApplication, hasVisibleWindows: Bool) -> Bool {
        NSApp.setActivationPolicy(.regular)
        guard !hasVisibleWindows, let openMain else { return true }
        openMain()
        NSApp.activate()
        return false
    }

    /// Set by the menu bar label, which exists for the whole life of the app.
    var openMain: (() -> Void)?
    var openSend: (() -> Void)?

    func applicationShouldTerminateAfterLastWindowClosed(_: NSApplication) -> Bool { false }

    @objc private func windowWillClose(_ note: Notification) {
        guard let closing = note.object as? NSWindow, closing.styleMask.contains(.titled) else { return }
        let others = NSApp.windows.contains { $0 !== closing && $0.isVisible && $0.styleMask.contains(.titled) }
        if !others { NSApp.setActivationPolicy(.accessory) }
    }
}

private struct MenuBarIcon: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.openWindow) private var openWindow
    let delegate: AppDelegate

    var body: some View {
        Image(systemName: model.connectedCount > 0 ? "iphone.radiowaves.left.and.right" : "iphone.gen3")
            .accessibilityLabel("Nearlane, \(model.statusLine)")
            .onAppear {
                delegate.openMain = { openWindow(id: WindowID.main) }
                delegate.openSend = { openWindow(id: WindowID.send) }
                model.notifications.openHistory = { showMain(.notifications) }
                model.notifications.openPhonePage = { showMain(.today) }
                model.video.openWindow = {
                    NSApp.setActivationPolicy(.regular)
                    openWindow(id: WindowID.video)
                    NSApp.activate()
                }
            }
    }

    private func showMain(_ tab: MainTab) {
        model.tab = tab
        NSApp.setActivationPolicy(.regular)
        openWindow(id: WindowID.main)
        NSApp.activate()
    }
}
