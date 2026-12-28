import NearlaneCore
import SwiftUI

/// The wording and symbols shared by the main window and the popover.
extension DeviceStatus {
    var power: String {
        if charging { return batteryPercent >= 100 ? "charged" : "charging" }
        return pluggedIn ? "plugged in" : "on battery"
    }

    var batterySymbol: String {
        if charging { return "battery.100percent.bolt" }
        return switch batteryPercent {
        case ..<13: "battery.0percent"
        case ..<38: "battery.25percent"
        case ..<63: "battery.50percent"
        case ..<88: "battery.75percent"
        default: "battery.100percent"
        }
    }

    var connection: String {
        if network == "ethernet" { return "Wired connection" }
        guard let dbm = signalDbm else { return "Wi-Fi" }
        return switch dbm {
        case (-60)...: "Strong Wi-Fi"
        case (-72)...: "Fair Wi-Fi"
        default: "Weak Wi-Fi"
        }
    }

    /// How much of the Wi-Fi symbol to fill.
    var wifiLevel: Double {
        guard let dbm = signalDbm else { return 1 }
        return dbm >= -60 ? 1 : dbm >= -72 ? 0.6 : 0.3
    }

    var storageFree: String? { storageFreeBytes.map { "\(Self.gigabytes($0)) free" } }
    var storageTotal: String? { storageTotalBytes.map { "of \(Self.gigabytes($0))" } }
    private static func gigabytes(_ bytes: Int64) -> String {
        let count = Double(bytes) / 1_000_000_000
        return "\(count.formatted(.number.precision(.fractionLength(count < 10 ? 1 : 0)))) GB"
    }
}

/// Battery, storage, system and signal in a few short lines.
struct StatusSummary: View {
    let status: DeviceStatus

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Label("\(status.batteryPercent)%, \(status.power)", systemImage: status.batterySymbol)
            if let free = status.storageFree {
                Label([free, status.storageTotal].compactMap { $0 }.joined(separator: " "), systemImage: "internaldrive")
            }
            Label(status.connection, systemImage: "wifi")
            Label("\(status.model), Android \(status.osVersion)", systemImage: "info.circle")
        }
        .labelStyle(AlignedLabel())
    }
}

private struct AlignedLabel: LabelStyle {
    func makeBody(configuration: Configuration) -> some View {
        HStack(spacing: 8) {
            configuration.icon.frame(width: 22).foregroundStyle(.secondary)
            configuration.title
        }
    }
}

struct RingButton: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var tools: PhoneTools
    let device: Fingerprint

    var body: some View {
        let ring = tools.rings[device]
        VStack(alignment: .leading, spacing: 4) {
            Button(ring == .ringing ? "Stop Ringing" : "Ring Phone", systemImage: ring == .ringing ? "speaker.slash" : "speaker.wave.3") {
                tools.ring(device, ring != .ringing)
            }
            .buttonStyle(ring == .ringing ? .pillWarning : .pill)
            .disabled(!model.isConnected(device) || ring == .asking)
            .help("Plays a loud sound for up to a minute, even on silent")
            if case .failed(let why) = ring { Text(why).font(.callout) }
        }
    }
}

struct ClipboardToggle: View {
    @EnvironmentObject private var clipboard: ClipboardSync

    var body: some View {
        Toggle(isOn: Binding(get: { !clipboard.paused }, set: { clipboard.paused = !$0 })) {
            Text("Sync clipboard")
            Text(clipboard.paused ? "Paused. Nothing you copy is sent."
                 : "Text you copy on this Mac is sent automatically. Just paste on the phone.")
                .foregroundStyle(.secondary)
        }
        .help("Copies that apps mark as passwords are never sent.")
    }
}

struct ClipboardProblem: View {
    @EnvironmentObject private var clipboard: ClipboardSync

    var body: some View {
        if clipboard.needsPermission, clipboard.hasPhone, !clipboard.paused {
            Notice(title: "macOS isn't letting Nearlane read the clipboard", symbol: "doc.on.clipboard", steps: [
                "Click Open System Settings.", "Choose Paste from Other Apps under Privacy & Security.", "Set Nearlane to Allow.",
            ]) { Button("Open System Settings") { ClipboardSync.openSystemSettings() } }
        }
    }
}

/// Text at the left, the switch at the row's right edge.
struct RowSwitchStyle: ToggleStyle {
    func makeBody(configuration: Configuration) -> some View {
        HStack(spacing: 16) {
            VStack(alignment: .leading, spacing: 2) { configuration.label }.accessibilityHidden(true)
            Spacer(minLength: 0)
            Toggle(isOn: configuration.$isOn) { configuration.label }.labelsHidden().toggleStyle(.switch).tint(Theme.green)
        }
    }
}

/// The lane, the sync switch and what it does.
struct ClipboardCard: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var clipboard: ClipboardSync
    @Environment(\.openWindow) private var openWindow

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            CardHeading(title: "Clipboard lane", detail: "Copy here, paste there. Nearlane passes on the latest copy and keeps no history.")
            LaneLine(live: clipboard.hasPhone && !clipboard.paused && !clipboard.needsPermission)
            ClipboardToggle().toggleStyle(RowSwitchStyle())
            Button("Send Link or Text…") { openWindow(id: WindowID.send) }.buttonStyle(.pill).disabled(model.connectedCount == 0)
        }
        .card()
    }
}

/// Links and text from the phone, waiting for a decision.
struct ReceivedList: View {
    @EnvironmentObject private var tools: PhoneTools

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            CardHeading(title: "From your phone")
            ForEach(tools.received) { Divider(); ReceivedItem(item: $0) }
        }
        .card()
    }
}

struct ReceivedItem: View {
    @HidesText private var hideText
    @EnvironmentObject private var tools: PhoneTools
    let item: ReceivedText

    var body: some View {
        HStack(alignment: .top, spacing: 12) {
            IconBadge(symbol: item.link == nil ? "text.alignleft" : "link")
            VStack(alignment: .leading, spacing: 8) {
                Text(hideText ? "Text hidden" : item.text).lineLimit(4).textSelection(.enabled).foregroundStyle(hideText ? Theme.muted : Theme.ink)
                HStack {
                    if let link = item.link {
                        Button("Open") { tools.open(item) }.buttonStyle(.pillPrimary).help(link.absoluteString)
                    }
                    Button("Copy") { tools.copy(item) }.buttonStyle(.pill)
                    Button("Dismiss") { tools.dismiss(item) }.buttonStyle(.pill)
                }
            }
            Spacer(minLength: 0)
        }
    }
}

struct SendView: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var tools: PhoneTools
    @Environment(\.dismissWindow) private var dismissWindow
    @State private var text = ""
    @State private var chosen: Fingerprint?
    @State private var sending = false
    @State private var problem: String?
    @FocusState private var focused: Bool

    private var phones: [HostSnapshot.Device] { model.snapshot.devices.filter { $0.connectedSince != nil } }
    private var target: HostSnapshot.Device? { phones.first { $0.id == chosen } ?? phones.first }
    private var trimmed: String { text.trimmingCharacters(in: .whitespacesAndNewlines) }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            TextField("Link or text", text: $text, prompt: Text("Paste a link or type something"), axis: .vertical)
                .lineLimit(3...8).labelsHidden().focused($focused)
            if phones.count > 1 {
                Picker("Send to", selection: Binding(get: { target?.id }, set: { chosen = $0 })) {
                    ForEach(phones) { Text($0.trusted.name).tag(Optional($0.id)) }
                }
            }
            HStack {
                if let problem { Label(problem, systemImage: "exclamationmark.triangle.fill") }
                else if target == nil { Text("Your phone isn't connected.").foregroundStyle(.secondary) }
                Spacer()
                if sending { ProgressView().controlSize(.small) }
                Button("Cancel", role: .cancel) { close() }.buttonStyle(.pill).keyboardShortcut(.cancelAction)
                Button("Send", action: send).buttonStyle(.pillPrimary).keyboardShortcut(.defaultAction)
                    .disabled(target == nil || trimmed.isEmpty || sending)
            }
        }
        .padding(20).frame(width: 420).foregroundStyle(Theme.ink).background(Theme.window)
        .onAppear { focused = true; problem = nil }
    }

    private func close() { dismissWindow(id: WindowID.send) }

    private func send() {
        guard let target, !trimmed.isEmpty, !sending else { return }
        guard trimmed.utf8.count <= ClipboardGate.maxBytes else { problem = "That's too long to send."; return }
        sending = true
        problem = nil
        Task {
            let sent = await tools.send(trimmed, to: target.id)
            sending = false
            if sent { text = ""; close() } else { problem = "Not sent. The phone didn't answer." }
        }
    }
}
