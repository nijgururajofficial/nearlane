import AppKit
import NearlaneCore
import SwiftUI
import UserNotifications

/// Which of the phone's notifications interrupt.
enum FilterSettings {
    static let showSilentKey = "showSilentNotifications"
    static let playSoundKey = "notificationSound"
    static var showSilent: Bool { UserDefaults.standard.object(forKey: showSilentKey) as? Bool ?? true }
    static var playSound: Bool { UserDefaults.standard.object(forKey: playSoundKey) as? Bool ?? true }
}

/// Whether text stays hidden in Nearlane's own windows.
@propertyWrapper struct HidesText: DynamicProperty {
    @AppStorage(PrivacySettings.hideInHistoryKey) private var inHistory = false
    @AppStorage(PrivacySettings.privacyModeKey) private var always = false
    var wrappedValue: Bool { inHistory || always }
}

enum PrivacySettings {
    static let privacyModeKey = "privacyMode"
    static var privacyMode: Bool { UserDefaults.standard.bool(forKey: privacyModeKey) }
    static let hideWhenLockedKey = "hideTextWhenLocked"
    static let hideInHistoryKey = "hideTextInHistory"
    /// On unless turned off.
    static var hideTextWhenLocked: Bool { UserDefaults.standard.object(forKey: hideWhenLockedKey) as? Bool ?? true }
}

struct SettingsView: View {
    var body: some View {
        TabView {
            GeneralSettings().tabItem { Label("General", systemImage: "gearshape") }
            NotificationSettings().tabItem { Label("Notifications", systemImage: "bell") }
            PrivacySettingsPage().tabItem { Label("Privacy", systemImage: "hand.raised") }
            HelpSettings().tabItem { Label("Help", systemImage: "questionmark.circle") }
        }
        .formStyle(.grouped).frame(width: 500, height: 540)
    }
}

/// The line under a group of settings.
private struct FootNote: View {
    let text: String
    init(_ text: String) { self.text = text }
    var body: some View { Text(text).multilineTextAlignment(.leading).frame(maxWidth: .infinity, alignment: .leading) }
}

private struct GeneralSettings: View {
    @EnvironmentObject private var login: LoginItem
    @EnvironmentObject private var shortcuts: Shortcuts
    @EnvironmentObject private var wallpaper: MacWallpaper

    var body: some View {
        Form {
            Section {
                Toggle(isOn: Binding(get: { login.isOn }, set: { login.set($0) })) {
                    Text("Open Nearlane at login")
                    Text("It starts in the menu bar, so your phone connects by itself.")
                }
                if login.status == .requiresApproval {
                    LabeledContent {
                        Button("Open Login Items") { LoginItem.openSystemSettings() }
                    } label: { Text("Waiting for your approval"); Text("Turn on Nearlane in System Settings, General, Login Items.") }
                }
                if let problem = login.problem { Label(problem, systemImage: "exclamationmark.triangle").foregroundStyle(Theme.orange) }
            }
            Section("Clipboard") { ClipboardToggle() }
            Section("Files") { SaveFolderRow() }
            if Webcam.isIncluded { WebcamSettings() }
            Section("Keyboard shortcuts") {
                Toggle(isOn: $shortcuts.everywhere) {
                    Text("Use these in any app")
                    Text(shortcuts.everywhere ? "They work even when Nearlane is in the background." : "They work only while Nearlane is in front.")
                }
                ForEach(QuickAction.allCases) { action in
                    LabeledContent {
                        Text(action.keys)
                    } label: {
                        Text(action.title)
                        if shortcuts.taken.contains(action) { Text("Another app uses these keys, so this works only in Nearlane.") }
                    }
                }
            }
            Section("Wallpaper") {
                Toggle(isOn: $wallpaper.shared) {
                    Text("Show this Mac's wallpaper on the phone")
                    Text("Sends a small copy, only to your paired phone.")
                }
            }
        }
        // It can be changed in System Settings meanwhile.
        .onAppear { login.refresh() }
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)) { _ in login.refresh() }
    }
}

private struct NotificationSettings: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var notifications: PhoneNotifications
    @AppStorage(FilterSettings.showSilentKey) private var showSilent = true
    @AppStorage(FilterSettings.playSoundKey) private var playSound = true
    @State private var choosing: HostSnapshot.Device?

    var body: some View {
        Form {
            Section("On this Mac") {
                if notifications.authorization == .denied {
                    LabeledContent {
                        Button("Open System Settings") { PhoneNotifications.openSystemSettings() }
                    } label: { Text("macOS is blocking Nearlane's notifications"); Text("Turn on “Allow notifications” for Nearlane.") }
                }
                Toggle("Play a sound", isOn: $playSound)
                Toggle(isOn: $showSilent) {
                    Text("Include silent notifications")
                    Text("Ones that make no sound on the phone go quietly to Notification Center. Turn this off to see them only in Nearlane.")
                }
            }
            ForEach(model.snapshot.devices) { device in
                Section("Apps on \(device.trusted.name)") {
                    LabeledContent {
                        Button("Choose Apps…") { choosing = device }.disabled(!device.connected)
                    } label: {
                        Text("Choose which apps show notifications")
                        Text(device.connected ? "The phone doesn't send the rest." : "Connect the phone to change this.")
                    }
                    ForEach(notifications.phones[device.id]?.muted ?? [], id: \.packageName) { app in
                        LabeledContent("\(app.app) is muted") {
                            Button("Unmute") { notifications.setMuted(app.packageName, false, on: device.id) }.disabled(!device.connected)
                        }
                    }
                }
            }
        }
        .sheet(item: $choosing) { AppChooser(phone: $0) }
        .task { await notifications.refreshAuthorization() }
    }
}

private struct PrivacySettingsPage: View {
    @EnvironmentObject private var notifications: PhoneNotifications
    @AppStorage(PrivacySettings.privacyModeKey) private var privacyMode = false
    @AppStorage(PrivacySettings.hideWhenLockedKey) private var hideWhenLocked = true
    @AppStorage(PrivacySettings.hideInHistoryKey) private var hideInHistory = false

    var body: some View {
        Form {
            Section {
                Toggle(isOn: $privacyMode) {
                    Text("Privacy mode")
                    Text("Banners show only the app's name. In Nearlane, text stays hidden until you click Show Text. Good for sharing your screen.")
                }
                .onChange(of: privacyMode) { if privacyMode { notifications.hideDelivered() } }
            }
            Section("When privacy mode is off") {
                Toggle("Hide text while this Mac is locked", isOn: $hideWhenLocked)
                Toggle("Hide text in Nearlane's lists", isOn: $hideInHistory)
            }
            .disabled(privacyMode)
            Section {
                LabeledContent {
                    Button("Read More") { PrivacyPage.open() }
                } label: {
                    Text("How Nearlane handles your data")
                    Text("Everything goes straight between your phone and this Mac. There is no account and no cloud, and Nearlane forgets notifications when you quit.")
                }
            }
        }
    }
}

private struct HelpSettings: View {
    @EnvironmentObject private var model: AppModel
    @AppStorage(SetupSteps.hiddenKey) private var hidden = false
    @State private var result: String?

    var body: some View {
        Form {
            Section {
                LabeledContent {
                    Button("Export…") { export() }
                } label: {
                    Text("Debug log")
                    Text("If something doesn't work, export this and send it with your report.")
                }
                if let result { Text(result) }
            } footer: {
                FootNote("The log lists when the phone connected, how long for, and what went wrong. It never contains notification text, clipboard text, file names, file contents, photos, device names or addresses. It stays on this Mac until you export it.")
            }
            Section {
                LabeledContent {
                    Button("Show Again") { hidden = false; model.tab = .today }.disabled(!hidden)
                } label: { Text("Getting started list"); Text("The five steps from installing to sending your first file.") }
            }
            Section("Phone keeps disconnecting?") {
                Text("Phones save battery by stopping apps. On the phone, open Nearlane and look at “Runs in the background” on Home. It has the steps for your phone's maker.")
                Text("Guest networks and some office networks keep devices apart. Both need to be on the same ordinary Wi-Fi.")
            }
            Section {
                LabeledContent("Version", value: Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "dev")
            }
        }
    }

    private func export() {
        let panel = NSSavePanel()
        panel.nameFieldStringValue = "nearlane-mac-log.txt"
        panel.allowedContentTypes = [.plainText]
        panel.message = "Choose where to save the debug log."
        guard panel.runModal() == .OK, let url = panel.url else { return }
        do {
            try Data(model.debugLogText().utf8).write(to: url, options: .atomic)
            result = "Saved."
            NSWorkspace.shared.activateFileViewerSelecting([url])
        } catch { result = "It couldn't be saved there. Try another folder." }
    }
}

/// The privacy page from site/, packed into the app and opened in the browser. Nothing is loaded from the internet.
enum PrivacyPage {
    static func open() {
        if let page = Bundle.main.url(forResource: "privacy", withExtension: "html", subdirectory: "site") { NSWorkspace.shared.open(page) }
    }
}
