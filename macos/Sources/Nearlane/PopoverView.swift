import NearlaneCore
import SwiftUI

/// The menu bar popover.
struct PopoverView: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var notifications: PhoneNotifications
    @Environment(\.openWindow) private var openWindow
    @Environment(\.dismiss) private var dismiss

    private var recent: [NotificationEntry] { notifications.groups.filter(\.isActive).prefix(3).map(\.lead) }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            if model.snapshot.devices.isEmpty || model.startupError != nil {
                Text(model.statusLine).font(.headline)
                Text(model.startupError == nil ? "Pair your Android phone to see it here." : "Open Nearlane to see what went wrong.").foregroundStyle(Theme.muted)
                Button(model.startupError == nil ? "Pair a Phone…" : "Open Nearlane") {
                    show(WindowID.main)
                    if model.startupError == nil { model.startPairing() }
                }
                .buttonStyle(.pillPrimary)
            } else {
                ForEach(model.snapshot.devices) { PopoverPhone(device: $0, sendFile: sendFile) }
                recentList
                ClipboardToggle().toggleStyle(RowSwitchStyle()).card(padding: 12)
            }
            HStack {
                Button("Open Nearlane") { model.tab = .today; show(WindowID.main) }.buttonStyle(.pill)
                Spacer()
                SettingsLink { Image(systemName: "gearshape") }.buttonStyle(.plain).help("Settings").accessibilityLabel("Settings")
                    .simultaneousGesture(TapGesture().onEnded { NSApp.setActivationPolicy(.regular); NSApp.activate() })
                Button { NSApp.terminate(nil) } label: { Image(systemName: "power") }.buttonStyle(.plain).padding(.leading, 8)
                    .help("Quit Nearlane").accessibilityLabel("Quit Nearlane")
            }
            .foregroundStyle(Theme.muted)
        }
        .padding(14).frame(width: 340).foregroundStyle(Theme.ink)
    }

    private var recentList: some View {
        VStack(alignment: .leading, spacing: 9) {
            HStack(alignment: .firstTextBaseline) {
                Text("Recent notifications").fontWeight(.semibold).accessibilityAddTraits(.isHeader)
                Spacer()
                Button("See all") { open(nil) }.buttonStyle(.plain).font(.callout.weight(.semibold)).foregroundStyle(Theme.blue)
            }
            if recent.isEmpty { Text(model.connectedCount > 0 ? "All caught up." : "They arrive when the phone is connected.").font(.callout).foregroundStyle(Theme.muted) }
            ForEach(recent) { entry in
                Button { open(entry) } label: { NotificationSummary(entry: entry, lineLimit: 1).contentShape(Rectangle()) }.buttonStyle(.plain)
            }
        }
        .card(padding: 12)
    }

    private func open(_ entry: NotificationEntry?) {
        notifications.selection = entry?.id
        model.tab = .notifications
        show(WindowID.main)
    }

    private func sendFile(_ phone: HostSnapshot.Device) {
        dismiss()
        model.chooseFiles(for: phone)
    }

    private func show(_ id: String) {
        dismiss()
        NSApp.setActivationPolicy(.regular)
        openWindow(id: id)
        NSApp.activate()
    }
}

private struct PopoverPhone: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var tools: PhoneTools
    @EnvironmentObject private var video: PhoneVideo
    @Environment(\.dismiss) private var dismiss
    let device: HostSnapshot.Device
    let sendFile: (HostSnapshot.Device) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 8) {
                Text(device.trusted.name).font(.headline).lineLimit(1)
                Spacer(minLength: 8)
                if device.connected, let status = tools.status[device.id] {
                    Label("\(status.batteryPercent)%", systemImage: status.batterySymbol).font(.callout).foregroundStyle(Theme.muted)
                        .accessibilityLabel("Battery \(status.batteryPercent)%, \(status.power)")
                }
            }
            if device.connected {
                HStack(spacing: 6) {
                    Circle().fill(Theme.green).frame(width: 8, height: 8).accessibilityHidden(true)
                    Text(["Connected", tools.status[device.id]?.connection].compactMap { $0 }.joined(separator: ", ")).font(.callout).foregroundStyle(Theme.muted)
                }
                if tools.sounds[device.id] != nil { SoundButtons(device: device.id) }
            } else {
                let away = AwayText(model.snapshot, device)
                Text(away.title).font(.callout.weight(.semibold))
                Text(away.detail).font(.callout).foregroundStyle(Theme.muted).fixedSize(horizontal: false, vertical: true)
            }
            HStack(alignment: .top) {
                Button("Send File…", systemImage: "paperplane") { sendFile(device) }.buttonStyle(.pillPrimary).disabled(!device.connected)
                RingButton(device: device.id)
            }
            HStack {
                Button("Camera", systemImage: VideoSource.camera.symbol) { dismiss(); video.start(.camera, on: device.id) }.help("Use the phone as a camera")
                Button("Mirror", systemImage: VideoSource.screen.symbol) { dismiss(); video.start(.screen, on: device.id) }.help("Show the phone's screen on this Mac")
            }
            .buttonStyle(.pill).disabled(!device.connected)
        }
        .card(padding: 12)
    }
}

/// Why a phone is away, as far as this Mac can tell.
struct AwayText {
    let title: String, detail: String

    init(_ snapshot: HostSnapshot, _ device: HostSnapshot.Device) {
        if !snapshot.online {
            (title, detail) = ("This Mac isn't on a network", "Join the Wi-Fi your phone uses.")
        } else if snapshot.listening == .notAllowed {
            (title, detail) = ("Local network access is off", "Open Nearlane to see how to allow it.")
        } else if device.outdated == .phone {
            (title, detail) = ("Update Nearlane on the phone", "It has an older version that can't talk to this one. The pairing is kept.")
        } else if device.outdated == .mac {
            (title, detail) = ("Update Nearlane on this Mac", "The phone has a newer version that can't talk to this one. The pairing is kept.")
        } else {
            (title, detail) = ("Not connected", "Last seen \(device.trusted.lastSeen.formatted(.relative(presentation: .named))). It reconnects when both are on the same Wi-Fi.")
        }
    }
}
