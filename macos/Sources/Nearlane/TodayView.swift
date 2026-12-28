import NearlaneCore
import SwiftUI
import UniformTypeIdentifiers

struct TodayView: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var notifications: PhoneNotifications
    @EnvironmentObject private var tools: PhoneTools
    @EnvironmentObject private var clipboard: ClipboardSync
    @EnvironmentObject private var video: PhoneVideo
    @Environment(\.openWindow) private var openWindow
    let phone: HostSnapshot.Device
    /// Whether there is room for two columns.
    let wide: Bool
    @Binding var tab: MainTab

    var body: some View {
        AwayCard(phone: phone)
        SetupCard(phone: phone)
        HStack(spacing: 12) {
            stat(status?.batterySymbol ?? "battery.75percent", "Battery", status.map { "\($0.batteryPercent)%" }, status?.power,
                 meter: status.map { Double($0.batteryPercent) / 100 }, tone: Theme.green)
            stat("internaldrive", "Storage", status?.storageFree, status?.storageTotal, meter: storageUsed, tone: Theme.blue)
            network
        }
        .fixedSize(horizontal: false, vertical: true)
        if wide {
            HStack(alignment: .top, spacing: 14) {
                VStack(spacing: 14) {
                    if !tools.received.isEmpty { ReceivedList() }
                    needsYou
                }
                VStack(spacing: 14) {
                    Group { send; ringCard; show(.camera); show(.screen) }.fixedSize(horizontal: false, vertical: true)
                    clipboardCard
                    DropShelf(phone: phone, compact: true, fill: true)
                }
                .frame(width: 330)
            }
            .frame(maxHeight: .infinity, alignment: .top)
        } else {
            HStack(spacing: 12) { send; ringCard }.fixedSize(horizontal: false, vertical: true)
            HStack(spacing: 12) { show(.camera); show(.screen) }.fixedSize(horizontal: false, vertical: true)
            if !tools.received.isEmpty { ReceivedList() }
            needsYou
            clipboardCard
            DropShelf(phone: phone, compact: true)
        }
    }

    private var send: some View {
        ActionCard(symbol: "paperplane", title: "Send link or text", detail: phone.connected ? "Straight to your phone" : "When connected",
                   tone: .blue, enabled: phone.connected) { openWindow(id: WindowID.send) }
    }

    private func show(_ source: VideoSource) -> some View {
        let active = video.isActive && video.device == phone.id && video.source == source
        let detail = !phone.connected ? "When connected" : active ? (video.phase == .live ? "Showing now" : "Answer on the phone")
            : source == .camera ? "In a window on this Mac" : "See the phone here"
        return ActionCard(symbol: source.symbol, title: source == .camera ? "Use phone camera" : "Mirror phone screen", detail: detail,
                          tone: active ? .green : .blue, enabled: phone.connected) {
            if active { video.openWindow?() } else { video.start(source, on: phone.id) }
        }
    }

    private var clipboardCard: some View {
        HStack(spacing: 14) {
            IconBadge(symbol: "doc.on.clipboard", tone: clipboard.paused ? .neutral : .green)
            ClipboardToggle().toggleStyle(RowSwitchStyle())
        }
        .card(padding: 14)
    }

    private var status: DeviceStatus? { tools.status[phone.id] }

    /// Share of the storage in use.
    private var storageUsed: Double? {
        guard let free = status?.storageFreeBytes, let total = status?.storageTotalBytes, total > 0 else { return nil }
        return min(1, max(0, 1 - Double(free) / Double(total)))
    }

    @ViewBuilder private var network: some View {
        let signal = status?.connection ?? "On your network"
        switch model.echo[phone.id] {
        case _ where !phone.connected: stat("wifi.slash", "Network", "Away", "Waiting for the phone")
        case .ok(let ms): stat("wifi", "Network", ms < 100 ? "Excellent" : ms < 400 ? "Good" : "Slow", "\(ms) ms, \(signal)")
        case .noAnswer: stat("wifi.exclamationmark", "Network", "No answer", "Try again in Details")
        case .running: stat("wifi", "Network", "Checking", "Measuring the lane")
        case nil: stat("wifi", "Network", "Connected", signal)
        }
    }

    private func stat(_ symbol: String, _ label: String, _ value: String?, _ detail: String?, meter: Double? = nil, tone: Color = Theme.blue) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Label(label, systemImage: symbol).font(.callout).foregroundStyle(Theme.muted)
            Text(value ?? (phone.connected ? "Not reported" : "When connected")).font(value == nil ? .body : .title3.weight(.bold))
                .foregroundStyle(value == nil ? Theme.muted : Theme.ink).lineLimit(1)
            if value != nil, let detail { Text(detail).font(.callout).lineLimit(1) }
            if let meter {
                GeometryReader { area in
                    Capsule().fill(Theme.line).overlay(alignment: .leading) { Capsule().fill(tone).frame(width: area.size.width * meter) }
                }
                .frame(height: 5).padding(.top, 3).accessibilityHidden(true)
            }
            Spacer(minLength: 0)
        }
        .card(padding: 14)
        .accessibilityElement(children: .combine)
    }

    // MARK: Actions and notifications

    private var ringCard: some View {
        let ring = tools.rings[phone.id]
        let detail = switch ring {
        case _ where !phone.connected: "When connected"
        case nil: "Even on silent"
        case .asking: "Asking the phone"
        case .ringing: "Ringing now"
        case .failed(let why): why
        }
        return ActionCard(symbol: ring == .ringing ? "bell.slash" : "bell.and.waves.left.and.right",
                          title: ring == .ringing ? "Stop ringing" : "Ring phone", detail: detail, tone: .orange,
                          enabled: phone.connected && ring != .asking) { tools.ring(phone.id, ring != .ringing) }
            .help("Plays a loud sound for up to a minute, even on silent")
    }

    /// What is still showing on this phone, newest first.
    private var waiting: [NotificationGroup] { notifications.groups.filter { $0.isActive && $0.lead.device == phone.id } }

    private var needsYou: some View {
        let shown = waiting.prefix(wide ? 6 : 3)
        return VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .firstTextBaseline) {
                CardHeading(title: "Needs you")
                Spacer()
                Button(waiting.count > shown.count ? "See all \(waiting.count)" : "See all") { tab = .notifications }
                    .buttonStyle(.plain).fontWeight(.semibold).foregroundStyle(Theme.blue)
            }
            if waiting.isEmpty {
                Text(phone.connected ? "All caught up." : "Notifications arrive when the phone is connected.").foregroundStyle(Theme.muted)
            }
            ForEach(shown) { group in
                Button { notifications.selection = group.lead.id; tab = .notifications } label: {
                    VStack(alignment: .leading, spacing: 4) {
                        NotificationSummary(entry: group.lead, lineLimit: 2)
                        if group.activeCount > 1 {
                            Text("and \(group.activeCount - 1) more").font(.callout.weight(.semibold)).foregroundStyle(Theme.muted).padding(.leading, 50)
                        }
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                if group.id != shown.last?.id { Divider() }
            }
        }
        .card(fill: wide)
    }
}

private struct ActionCard: View {
    let symbol: String, title: String, detail: String
    let tone: Tone
    let enabled: Bool
    let run: () -> Void

    var body: some View {
        Button(action: run) {
            HStack(spacing: 12) {
                IconBadge(symbol: symbol, tone: enabled ? tone : .neutral)
                VStack(alignment: .leading, spacing: 2) {
                    Text(title).fontWeight(.semibold).lineLimit(1)
                    Text(detail).font(.callout).foregroundStyle(Theme.muted).lineLimit(2)
                }
                Spacer(minLength: 0)
            }
            .card(padding: 14, fill: true).contentShape(Rectangle())
        }
        .buttonStyle(.plain).disabled(!enabled)
    }
}

/// Wraps any label in a file chooser that sends what is picked.
struct SendButton<Label: View>: View {
    @EnvironmentObject private var files: PhoneFiles
    let phone: HostSnapshot.Device
    @ViewBuilder let label: (@escaping () -> Void) -> Label
    @State private var choosing = false

    var body: some View {
        label { choosing = true }
            .fileImporter(isPresented: $choosing, allowedContentTypes: [.item], allowsMultipleSelection: true) { result in
                if case .success(let urls) = result { files.send(urls, to: phone.id) }
            }
    }
}

struct DropShelf: View {
    @EnvironmentObject private var files: PhoneFiles
    let phone: HostSnapshot.Device
    var compact = false
    /// Takes the height that is left over, which makes it easier to hit.
    var fill = false
    @State private var targeted = false

    var body: some View {
        VStack(spacing: 6) {
            IconBadge(symbol: "square.and.arrow.down", tone: phone.connected ? .blue : .neutral, size: 46, round: true).padding(.bottom, 3)
            Text(compact ? "Drop shelf" : "Drop to send to \(phone.trusted.name)").font(compact ? .body.weight(.semibold) : .title3.weight(.bold))
            Text(phone.connected ? "Drop files here and they appear on your phone." : "Ready when the phone is back on your Wi-Fi.")
                .font(.callout).foregroundStyle(Theme.muted).multilineTextAlignment(.center)
            if !compact {
                SendButton(phone: phone) { choose in
                    Button("Choose Files…", action: choose).buttonStyle(.pillPrimary).disabled(!phone.connected)
                }
                .padding(.top, 8)
            }
        }
        .padding(20).frame(maxWidth: .infinity, maxHeight: fill ? .infinity : nil)
        .background(targeted ? Theme.blueTint : .clear, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
        .overlay {
            RoundedRectangle(cornerRadius: 20, style: .continuous)
                .strokeBorder(targeted ? Theme.blue : Theme.muted.opacity(0.4), style: StrokeStyle(lineWidth: 1.5, dash: [6, 5]))
        }
        .dropDestination(for: URL.self) { urls, _ in phone.connected && files.send(urls, to: phone.id) }
            isTargeted: { targeted = $0 && phone.connected }
    }
}
