import NearlaneCore
import SwiftUI

// MARK: Status icons

/// Wi-Fi, Bluetooth, mobile network and battery under the phone's picture. Read only. Hovering explains each one.
struct StatusIcons: View {
    let status: DeviceStatus

    var body: some View {
        HStack(spacing: 14) {
            icon(wifiHelp) { Image(systemName: onWifi ? "wifi" : "wifi.slash", variableValue: status.wifiLevel).foregroundStyle(ink(onWifi)) }
            if let on = status.bluetooth {
                icon(on ? "Bluetooth is on" : "Bluetooth is off") {
                    BluetoothMark().stroke(ink(on), style: StrokeStyle(lineWidth: 1.4, lineCap: .round, lineJoin: .round))
                        .frame(width: 8, height: 14)
                        .overlay { if !on { Slash().stroke(ink(on), style: StrokeStyle(lineWidth: 1.4, lineCap: .round)).frame(width: 15, height: 14) } }
                }
            }
            if let mobile = status.mobile {
                icon(mobileHelp(mobile)) {
                    if mobile == "airplane" {
                        Image(systemName: "airplane").foregroundStyle(Theme.ink)
                    } else {
                        Image(systemName: "cellularbars", variableValue: mobile == "on" ? Double(status.mobileBars ?? 0) / 4 : 0)
                            .foregroundStyle(ink(mobile == "on"))
                    }
                }
            }
            icon("Battery \(status.batteryPercent)%, \(status.power)") {
                HStack(spacing: 4) {
                    Image(systemName: status.batterySymbol).foregroundStyle(status.charging ? Theme.green : status.batteryPercent < 15 ? Theme.orange : Theme.ink)
                    Text("\(status.batteryPercent)%").font(.caption.weight(.semibold)).monospacedDigit()
                }
            }
        }
        .font(.system(size: 14, weight: .medium)).frame(height: 20)
    }

    private var onWifi: Bool { status.network == "wifi" }
    private var wifiHelp: String {
        switch status.network {
        case "wifi": status.connection
        case "ethernet": "Wired connection, not on Wi-Fi"
        default: "Not on Wi-Fi"
        }
    }

    private func mobileHelp(_ mobile: String) -> String {
        switch mobile {
        case "airplane": return "Airplane mode is on"
        case "none": return "No SIM"
        default:
            let signal = status.mobileBars.map { "\($0) of 4 bars" }
            return [status.carrier ?? "Mobile network", signal].compactMap { $0 }.joined(separator: ", ")
        }
    }

    private func ink(_ on: Bool) -> Color { on ? Theme.ink : Theme.muted.opacity(0.7) }

    private func icon(_ help: String, @ViewBuilder _ mark: () -> some View) -> some View {
        mark().frame(minWidth: 18, minHeight: 20).contentShape(Rectangle()).help(help)
            .accessibilityElement(children: .ignore).accessibilityLabel(help).accessibilityAddTraits(.isImage)
    }
}

/// Apple's symbols have no Bluetooth sign.
private struct BluetoothMark: Shape {
    func path(in r: CGRect) -> Path {
        Path { p in
            p.move(to: CGPoint(x: r.minX, y: r.minY + r.height * 0.27))
            p.addLine(to: CGPoint(x: r.maxX, y: r.minY + r.height * 0.73))
            p.addLine(to: CGPoint(x: r.midX, y: r.maxY))
            p.addLine(to: CGPoint(x: r.midX, y: r.minY))
            p.addLine(to: CGPoint(x: r.maxX, y: r.minY + r.height * 0.27))
            p.addLine(to: CGPoint(x: r.minX, y: r.minY + r.height * 0.73))
        }
    }
}

private struct Slash: Shape {
    func path(in r: CGRect) -> Path { Path { $0.move(to: r.origin); $0.addLine(to: CGPoint(x: r.maxX, y: r.maxY)) } }
}

// MARK: Sound

extension SoundMode {
    var title: String { switch self { case .sound: "Sound"; case .vibrate: "Vibrate"; case .silent: "Silent" } }
    var symbol: String { switch self { case .sound: "speaker.wave.2"; case .vibrate: "iphone.radiowaves.left.and.right"; case .silent: "speaker.slash" } }
    var next: SoundMode { switch self { case .sound: .vibrate; case .vibrate: .silent; case .silent: .sound } }
}

/// Two buttons for the phone's own settings: one steps through sound, vibrate and silent, the other is Do Not Disturb.
struct SoundButtons: View {
    @EnvironmentObject private var tools: PhoneTools
    let device: Fingerprint

    var body: some View {
        let sound = tools.sounds[device]
        VStack(spacing: 5) {
            HStack(spacing: 8) {
                button(sound?.mode.title ?? "Sound", sound?.mode.symbol ?? "speaker.wave.2", on: false,
                       help: sound.map { "The phone is on \($0.mode.title.lowercased()). Click for \($0.mode.next.title.lowercased())." },
                       label: "Phone sound", value: sound?.mode.title) {
                    if let sound { tools.setSound(device, mode: sound.mode.next) }
                }
                button("DND", sound?.doNotDisturb == true ? "moon.fill" : "moon", on: sound?.doNotDisturb == true,
                       help: sound.map { "Do Not Disturb is \($0.doNotDisturb ? "on" : "off"). Click to turn it \($0.doNotDisturb ? "off" : "on")." },
                       label: "Do Not Disturb", value: sound.map { $0.doNotDisturb ? "On" : "Off" }) {
                    if let sound { tools.setSound(device, doNotDisturb: !sound.doNotDisturb) }
                }
            }
            .disabled(sound?.canChange != true)
            if let problem = tools.soundProblems[device] {
                Text(problem).font(.caption).foregroundStyle(Theme.orange).multilineTextAlignment(.center).fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    private func button(_ title: String, _ symbol: String, on: Bool, help: String?, label: String, value: String?, run: @escaping () -> Void) -> some View {
        Button(action: run) {
            HStack(spacing: 6) {
                Image(systemName: symbol).frame(width: 18)
                Text(title).lineLimit(1)
            }
            .font(.callout.weight(.semibold)).foregroundStyle(on ? Theme.blue : Theme.ink)
            .frame(maxWidth: .infinity, minHeight: 30)
            .background(on ? Theme.blueTint : Theme.raised, in: Capsule())
            .overlay { Capsule().strokeBorder(on ? Theme.blue.opacity(0.4) : Theme.line) }
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .help(tools.sounds[device]?.canChange == true ? help ?? "" : unavailable)
        .accessibilityLabel(label).accessibilityValue(value ?? "")
    }

    private var unavailable: String {
        tools.sounds[device] == nil ? "Update Nearlane on the phone to change its sound from here"
            : "Turn on notification access on the phone to change its sound from here"
    }
}

// MARK: Apps

/// Chooses which apps' notifications reach this Mac. The phone keeps the choice and holds back the rest.
struct AppChooser: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var notifications: PhoneNotifications
    @Environment(\.dismiss) private var dismiss
    let phone: HostSnapshot.Device
    @State private var search = ""
    @State private var apps: [AppInfo]?
    @State private var failed = false

    private var connected: Bool { model.isConnected(phone.id) }
    private var muted: Set<String> { Set(notifications.phones[phone.id]?.muted.map(\.packageName) ?? []) }

    var body: some View {
        let muted = muted
        VStack(alignment: .leading, spacing: 14) {
            CardHeading(title: "Notifications from \(phone.trusted.name)",
                        detail: "Choose which apps show notifications on this Mac. The phone doesn't send the rest. New apps start on.")
            if let apps, connected {
                TextField("Search apps", text: $search).textFieldStyle(.roundedBorder).controlSize(.large)
                list(apps, muted)
                HStack {
                    Text("\(apps.filter { !muted.contains($0.packageName) }.count) of \(apps.count) on").font(.callout).foregroundStyle(Theme.muted)
                    Spacer()
                    Button("Turn All Off") { set(apps, on: false) }.buttonStyle(.pill).disabled(apps.allSatisfy { muted.contains($0.packageName) })
                    Button("Turn All On") { set(apps, on: true) }.buttonStyle(.pill).disabled(muted.isEmpty)
                    done
                }
            } else {
                Group {
                    if !connected {
                        EmptyNote(symbol: "iphone.slash", title: "Phone not connected", detail: "Connect the phone to choose its apps.")
                    } else if failed {
                        VStack(spacing: 0) {
                            EmptyNote(symbol: "exclamationmark.triangle", title: "The phone didn't send its apps",
                                      detail: "Check that Nearlane is up to date on the phone.")
                            Button("Try Again") { Task { await load() } }.buttonStyle(.pill)
                        }
                    } else {
                        ProgressView("Getting the phone's apps…")
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                HStack { Spacer(); done }
            }
        }
        .padding(20).frame(width: 460, height: 560).foregroundStyle(Theme.ink).background(Theme.window).tint(Theme.blue)
        .task(id: connected) { if connected { await load() } }
    }

    private var done: some View { Button("Done") { dismiss() }.buttonStyle(.pillPrimary).keyboardShortcut(.cancelAction) }

    private func list(_ apps: [AppInfo], _ muted: Set<String>) -> some View {
        let query = search.trimmingCharacters(in: .whitespaces)
        let shown = query.isEmpty ? apps : apps.filter { $0.app.localizedCaseInsensitiveContains(query) }
        return ScrollView {
            LazyVStack(spacing: 0) {
                ForEach(shown, id: \.packageName) { app in
                    let on = !muted.contains(app.packageName)
                    Toggle(isOn: Binding(get: { on }, set: { set([app], on: $0) })) {
                        HStack(spacing: 12) {
                            AppIcon(app: app.app, hash: app.icon, size: 30)
                            Text(app.app).lineLimit(1)
                        }
                    }
                    .toggleStyle(RowSwitchStyle()).padding(.horizontal, 14).padding(.vertical, 8)
                    .onAppear { notifications.loadIcon(app.icon, from: phone.id) }
                    if app.packageName != shown.last?.packageName { Divider().padding(.leading, 56) }
                }
            }
            if shown.isEmpty { Text("No matching apps.").foregroundStyle(Theme.muted).padding(24) }
        }
        .frame(maxHeight: .infinity)
        .background(Theme.card, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        .overlay { RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(Theme.line) }
        .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
    }

    private func set(_ apps: [AppInfo], on: Bool) { notifications.setMuted(apps, !on, on: phone.id) }

    private func load() async {
        failed = false
        let new = await notifications.apps(on: phone.id)
        guard !Task.isCancelled else { return }
        if let new { apps = new.sorted { $0.app.localizedStandardCompare($1.app) == .orderedAscending } } else if apps == nil { failed = true }
    }
}
