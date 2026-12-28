import NearlaneCore
import SwiftUI
import UserNotifications

/// The getting started list. Shown while nothing is paired, then on Today until everything is done or it is hidden.
struct SetupSteps: View {
    static let hiddenKey = "setupHidden"
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var notifications: PhoneNotifications
    @EnvironmentObject private var files: PhoneFiles
    /// Nil before pairing.
    let phone: HostSnapshot.Device?

    static func finished(_ phone: HostSnapshot.Device, _ notifications: PhoneNotifications, _ files: PhoneFiles) -> Bool {
        files.everSent && notifications.authorization == .authorized && notifications.phones[phone.id]?.access != false
    }

    private var paired: Bool { phone != nil }
    private var onMac: Bool { notifications.authorization == .authorized || notifications.authorization == .provisional }
    private var onPhone: Bool { phone.flatMap { notifications.phones[$0.id]?.access } ?? false }

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            step(1, "Install Nearlane on both", paired, "It's on this Mac. Now install it on your Android phone and open it there.") { EmptyView() }
            step(2, "Join the same Wi-Fi", paired, model.snapshot.online ? "This Mac is on a network. Check that the phone is on the same one, not on mobile data or a guest network."
                 : "This Mac isn't on a network. Join the Wi-Fi your phone uses.") { EmptyView() }
            step(3, "Scan the code", paired, "The phone's camera reads a code from this screen, once.") {
                Button("Pair a Phone") { model.startPairing() }.buttonStyle(.pillPrimary).keyboardShortcut(.defaultAction).disabled(!model.snapshot.online)
            }
            step(4, "Allow notifications", onMac && onPhone, notificationHint) {
                if paired, notifications.authorization == .denied {
                    Button("Open System Settings") { PhoneNotifications.openSystemSettings() }.buttonStyle(.pill)
                }
            }
            step(5, "Send your first file", files.everSent, "Choose one, or drop it anywhere on this window. It lands in Downloads on the phone.") {
                if let phone { Button("Choose Files…") { model.chooseFiles(for: phone) }.buttonStyle(.pill).disabled(!phone.connected) }
            }
        }
        .task { await notifications.refreshAuthorization() }
    }

    private var notificationHint: String {
        guard paired else { return "After pairing, both devices ask. Say yes to see your phone's notifications here." }
        if !onMac { return "On this Mac, allow notifications for Nearlane." }
        return phone?.connected == true ? "On the phone, open Nearlane and tap Set Up next to “Allow notifications”." : "Connect the phone to finish this."
    }

    private func step(_ number: Int, _ title: String, _ done: Bool, _ detail: String, @ViewBuilder action: () -> some View) -> some View {
        HStack(alignment: .top, spacing: 12) {
            Group {
                if done { Image(systemName: "checkmark").foregroundStyle(Theme.green) } else { Text("\(number)") }
            }
            .font(.callout.weight(.bold)).frame(width: 26, height: 26)
            .background(done ? Theme.greenTint : Theme.raised, in: Circle())
            .overlay { if !done { Circle().strokeBorder(Theme.line) } }
            .accessibilityLabel(done ? "Done" : "Step \(number)")
            VStack(alignment: .leading, spacing: 2) {
                Text(title).fontWeight(.semibold).foregroundStyle(done ? Theme.muted : Theme.ink)
                if !done {
                    Text(detail).font(.callout).foregroundStyle(Theme.muted).fixedSize(horizontal: false, vertical: true)
                    action().padding(.top, 6)
                }
            }
            .padding(.top, 3)
            Spacer(minLength: 0)
        }
    }
}

struct SetupCard: View {
    @EnvironmentObject private var notifications: PhoneNotifications
    @EnvironmentObject private var files: PhoneFiles
    @AppStorage(SetupSteps.hiddenKey) private var hidden = false
    let phone: HostSnapshot.Device

    var body: some View {
        if !hidden, !SetupSteps.finished(phone, notifications, files) {
            VStack(alignment: .leading, spacing: 16) {
                HStack(alignment: .firstTextBaseline) {
                    CardHeading(title: "Get started")
                    Spacer()
                    Button("Hide") { hidden = true }.buttonStyle(.plain).fontWeight(.semibold).foregroundStyle(Theme.blue)
                        .help("You can bring it back in Settings, Help")
                }
                SetupSteps(phone: phone)
            }
            .card()
        }
    }
}

/// Why the phone is away and what to try, in the order that usually helps.
struct AwayCard: View {
    @EnvironmentObject private var model: AppModel
    let phone: HostSnapshot.Device

    var body: some View {
        // Problems on this Mac have a banner of their own.
        if !phone.connected, model.snapshot.online, case .ready = model.snapshot.listening {
            let away = AwayText(model.snapshot, phone)
            if phone.outdated == nil {
                VStack(alignment: .leading, spacing: 12) {
                    CardHeading(title: "Your phone isn't connected", detail: away.detail)
                    VStack(alignment: .leading, spacing: 5) {
                        Text("1. Unlock the phone and open Nearlane. It says there what's wrong.")
                        Text("2. Check that the phone is on the same Wi-Fi as this Mac, not on mobile data or a guest network.")
                        Text("3. If this keeps happening, look at “Runs in the background” on the phone's Home tab.")
                    }
                    .foregroundStyle(Theme.muted).fixedSize(horizontal: false, vertical: true)
                }
                .card()
            } else {
                CardHeading(title: away.title, detail: away.detail).card()
            }
        }
    }
}

extension AppModel {
    /// The log with a short description of this Mac and the app's state. No names or addresses.
    func debugLogText() -> String {
        let info = Bundle.main.infoDictionary
        let listening = switch snapshot.listening {
        case .starting: "starting"
        case .ready: "ready"
        case .failed: "failed"
        case .notAllowed: "not allowed"
        case .asleep: "asleep"
        }
        let system = ProcessInfo.processInfo.operatingSystemVersion
        return log.export(about: [
            ("App", "\(info?["CFBundleShortVersionString"] ?? "dev") (\(info?["CFBundleVersion"] ?? "-"))"),
            ("macOS", "\(system.majorVersion).\(system.minorVersion).\(system.patchVersion)"),
            ("Network", snapshot.online ? "yes" : "none"),
            ("Listening", listening),
            ("Phones paired", "\(snapshot.devices.count)"),
            ("Phones connected", "\(connectedCount)"),
            ("macOS notifications", notifications.authorization == .authorized ? "allowed" : notifications.authorization == .denied ? "denied" : "other"),
            ("Phone notification access", snapshot.devices.map { notifications.phones[$0.id].map { $0.access ? "on" : "off" } ?? "unknown" }.joined(separator: ", ")),
            ("Clipboard sync", tools.clipboard.paused ? "paused" : "on"),
            ("Clipboard allowed", tools.clipboard.needsPermission ? "no" : "yes"),
            ("Opens at login", login.isOn ? "yes" : "no"),
        ])
    }
}
