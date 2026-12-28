import NearlaneCore
import SwiftUI

struct NotificationsView: View {
    let phone: HostSnapshot.Device
    @State private var choosing = false
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var notifications: PhoneNotifications

    var body: some View {
        let groups = notifications.groups
        let firstOld = groups.first { !$0.isActive }?.id
        VStack(alignment: .leading, spacing: 14) {
            HStack(alignment: .top) {
                CardHeading(title: "Notifications", detail: "Reply where Android allows it. Dismissing here dismisses on the phone too. The list is kept until you quit Nearlane.")
                Spacer(minLength: 12)
                if notifications.log.entries.contains(where: { !$0.isActive }) {
                    Button("Clear Old") { notifications.clearHistory() }.buttonStyle(.pill)
                        .help("Remove notifications that are no longer on the phone")
                }
                Button("Choose Apps…") { choosing = true }.buttonStyle(.pill).disabled(!phone.connected)
                    .help("Choose which apps show notifications on this Mac")
            }
            if groups.isEmpty {
                EmptyNote(symbol: "bell", title: "No notifications", detail: "Your phone's notifications appear here as they arrive.")
            }
            LazyVStack(alignment: .leading, spacing: 14) {
                // One list, so a group that moves to Earlier updates instead of keeping its old buttons.
                ForEach(groups) { group in
                    Divider()
                    if group.id == firstOld {
                        Text("Earlier, no longer on the phone").font(.callout.weight(.semibold)).foregroundStyle(Theme.muted)
                            .accessibilityAddTraits(.isHeader)
                        Divider()
                    }
                    NotificationGroupView(group: group)
                }
            }
        }
        .card()
        .sheet(isPresented: $choosing) { AppChooser(phone: phone) }
    }
}

/// App icon, or the app's initial until the icon arrives.
struct AppIcon: View {
    @EnvironmentObject private var notifications: PhoneNotifications
    let app: String, hash: String?
    var size: CGFloat = 38

    var body: some View {
        Group {
            if let image = hash.flatMap({ notifications.icons[$0] }) {
                Image(nsImage: image).resizable()
            } else {
                Text(app.prefix(1).uppercased()).font(.body.weight(.bold)).foregroundStyle(Theme.blue)
                    .frame(maxWidth: .infinity, maxHeight: .infinity).background(Theme.blueTint)
            }
        }
        .frame(width: size, height: size).clipShape(RoundedRectangle(cornerRadius: size * 0.29, style: .continuous)).accessibilityHidden(true)
    }
}

/// The latest from a person or an app, with the rest a click away.
struct NotificationGroupView: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var notifications: PhoneNotifications
    @State private var open = false
    let group: NotificationGroup

    private var rest: ArraySlice<NotificationEntry> { group.entries.dropFirst() }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            NotificationItem(entry: group.lead, inSection: true).id(group.lead.id)
            if !rest.isEmpty {
                HStack(spacing: 14) {
                    Button { open.toggle() } label: {
                        Label(open ? "Hide \(rest.count) more" : "Show \(rest.count) more from \(from)", systemImage: open ? "chevron.up" : "chevron.down")
                    }
                    .foregroundStyle(Theme.blue)
                    if group.activeCount > 1, model.isConnected(group.lead.device) {
                        Button("Dismiss all \(group.activeCount)") { notifications.dismiss(group) }.foregroundStyle(Theme.muted)
                            .help("Also removes them from the phone")
                    }
                }
                .buttonStyle(.plain).font(.callout.weight(.semibold)).padding(.leading, 50)
                if open { ForEach(rest) { NotificationItem(entry: $0, nested: true) } }
            }
        }
        // A clicked banner may be for one that is folded away.
        .onChange(of: notifications.selection, initial: true) { _, id in if rest.contains(where: { $0.id == id }) { open = true } }
    }

    /// Someone's name counts as text, so it hides with it.
    private var from: String { hideText ? group.lead.posted.app : group.person ?? group.lead.posted.app }
    @HidesText private var hideText
}

/// Icon, app, time and text, without buttons.
struct NotificationSummary: View {
    @HidesText private var hideText
    let entry: NotificationEntry
    var revealed = false
    /// Without a limit, long text folds and offers the rest.
    var lineLimit: Int?
    /// Under another one from the same app, so the icon and name are already there.
    var nested = false

    var body: some View {
        HStack(alignment: .top, spacing: 12) {
            if nested { Color.clear.frame(width: 38, height: 1) } else { AppIcon(app: entry.posted.app, hash: entry.posted.icon) }
            VStack(alignment: .leading, spacing: 2) {
                Text("\(Text(nested ? (entry.isActive ? "" : "Earlier  ") : "\(entry.posted.app)  ").fontWeight(.semibold))\(entry.date, format: .dateTime.hour().minute())")
                    .font(.callout).foregroundStyle(Theme.muted)
                if hideText && !revealed {
                    Text("Text hidden").foregroundStyle(Theme.muted)
                } else {
                    if let title = entry.posted.title { Text(title).fontWeight(.semibold).lineLimit(lineLimit) }
                    if let text = entry.posted.text {
                        Group {
                            if let lineLimit { Text(text).lineLimit(lineLimit).fixedSize(horizontal: false, vertical: true) } else { FoldingText(text: text) }
                        }
                        .foregroundStyle(Theme.muted)
                    }
                }
            }
            Spacer(minLength: 0)
        }
        .accessibilityElement(children: lineLimit == nil ? .contain : .combine)
    }
}

struct NotificationItem: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var notifications: PhoneNotifications
    @HidesText private var hideText
    @State private var revealed = false
    @State private var replying = false
    @State private var reply = ""
    @FocusState private var replyFocused: Bool
    let entry: NotificationEntry
    /// The section heading already says whether it is still on the phone.
    var inSection = false
    var nested = false

    private var usable: Bool { entry.isActive && model.isConnected(entry.device) }
    private var sending: Bool { notifications.actionStates[entry.id] == .sending }
    private var replyAction: NotificationActionInfo? { entry.posted.actions.first(where: \.reply) }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .top, spacing: 8) {
                NotificationSummary(entry: entry, revealed: revealed, nested: nested).textSelection(.enabled).opacity(entry.isActive ? 1 : 0.75)
                if !nested { MuteMenu(entry: entry) }
            }
            if hasControls {
                VStack(alignment: .leading, spacing: 8) {
                    status
                    if usable, replying, let action = replyAction { replyField(action) } else { buttons }
                }
                .padding(.leading, 50)
            }
        }
        .padding(8)
        // Marks the one a banner was clicked for.
        .background(notifications.selection == entry.id ? Theme.blueTint : .clear, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        .padding(-8)
    }

    private var hasControls: Bool {
        usable || entry.isActive || !inSection && !nested || notifications.actionStates[entry.id] != nil || (hideText && !revealed)
    }

    private var buttons: some View {
        HStack {
            if hideText, !revealed { Button("Show Text") { revealed = true }.buttonStyle(.pill) }
            if usable {
                if let replyAction {
                    Button(replyAction.title) { replying = true; replyFocused = true }.buttonStyle(.pillPrimary).disabled(sending)
                }
                ForEach(entry.posted.actions.filter { !$0.reply }, id: \.id) { action in
                    Button(action.title) { notifications.perform(action, on: entry, text: nil) }.buttonStyle(.pill).disabled(sending)
                }
                Button("Dismiss") { notifications.dismiss(entry) }.buttonStyle(.pill).help("Also removes it from the phone")
            }
        }
    }

    private func replyField(_ action: NotificationActionInfo) -> some View {
        HStack {
            TextField("Reply", text: $reply, axis: .vertical).lineLimit(1...5).textFieldStyle(.roundedBorder).controlSize(.large)
                .focused($replyFocused).onSubmit { send(action) }
            Button("Cancel") { replying = false }.buttonStyle(.pill).keyboardShortcut(.cancelAction)
            Button("Send") { send(action) }.buttonStyle(.pillPrimary)
                .disabled(reply.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || sending)
        }
    }

    @ViewBuilder private var status: some View {
        switch notifications.actionStates[entry.id] {
        case nil: EmptyView()
        case .sending: ProgressView().controlSize(.small)
        case .done(let text): Label(text, systemImage: "checkmark").foregroundStyle(Theme.green)
        case .failed(let text): Label(text, systemImage: "exclamationmark.triangle").foregroundStyle(Theme.orange)
        }
        if !entry.isActive, !inSection, !nested {
            Text("No longer on the phone.").font(.callout).foregroundStyle(Theme.muted)
        } else if entry.isActive, !model.isConnected(entry.device) {
            Text("Connect the phone to reply or dismiss.").font(.callout).foregroundStyle(Theme.muted)
        }
    }

    private func send(_ action: NotificationActionInfo) {
        let text = reply.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty, !sending else { return }
        reply = ""
        replying = false
        notifications.perform(action, on: entry, text: text)
    }
}

/// Muting is rare, so it stays out of the way.
private struct MuteMenu: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var notifications: PhoneNotifications
    let entry: NotificationEntry

    var body: some View {
        let muted = notifications.isMuted(entry), connected = model.isConnected(entry.device)
        HStack(spacing: 6) {
            if muted {
                Image(systemName: "bell.slash").foregroundStyle(Theme.muted).help("\(entry.posted.app) is muted")
                    .accessibilityLabel("\(entry.posted.app) is muted")
            }
            Menu {
                Button(muted ? "Unmute \(entry.posted.app)" : "Mute \(entry.posted.app)") {
                    notifications.setMuted(entry.posted.packageName, !muted, on: entry.device)
                }
                .disabled(!connected)
                if !connected { Text("Connect the phone to change this") }
            } label: {
                Image(systemName: "ellipsis").foregroundStyle(Theme.muted).frame(width: 28, height: 24).contentShape(Rectangle())
            }
            .menuStyle(.button).buttonStyle(.plain).menuIndicator(.hidden).fixedSize()
            .accessibilityLabel("More for \(entry.posted.app)")
        }
    }
}

/// Says exactly what to do when either device is blocking notifications.
struct NotificationProblems: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var notifications: PhoneNotifications

    var body: some View {
        Group {
            if notifications.authorization == .denied, !model.snapshot.devices.isEmpty {
                Notice(title: "macOS is blocking Nearlane's notifications", steps: [
                    "Click Open System Settings.", "Turn on “Allow notifications” for Nearlane.",
                ]) { Button("Open System Settings") { PhoneNotifications.openSystemSettings() } }
            }
            ForEach(model.snapshot.devices.filter { $0.connectedSince != nil && notifications.phones[$0.id]?.access == false }) { device in
                Notice(title: "Notification access is off on \(device.trusted.name)", steps: [
                    "On the phone, open Nearlane.", "On Home, find the card about notification access and tap Open Settings.",
                    "Turn on “Allow notification access”, then tap Allow.",
                ]) { EmptyView() }
            }
        }
    }
}

struct Notice<Action: View>: View {
    let title: String
    var symbol = "bell.slash"
    let steps: [String]
    @ViewBuilder let action: Action

    var body: some View {
        HStack(alignment: .top, spacing: 12) {
            IconBadge(symbol: symbol, tone: .orange)
            VStack(alignment: .leading, spacing: 4) {
                Text(title).fontWeight(.semibold)
                ForEach(Array(steps.enumerated()), id: \.offset) { Text("\($0.offset + 1). \($0.element)").foregroundStyle(Theme.muted) }
                action.buttonStyle(.pill).padding(.top, 4)
            }
            Spacer(minLength: 0)
        }
        .card(padding: 14)
    }
}
