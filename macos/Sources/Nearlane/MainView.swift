import NearlaneCore
import SwiftUI

enum MainTab: String, CaseIterable, Identifiable {
    case today = "Today", notifications = "Notifications", files = "Files", photos = "Photos", clipboard = "Clipboard"
    var id: Self { self }
    var symbol: String {
        switch self {
        case .today: "house"
        case .notifications: "bell"
        case .files: "folder"
        case .photos: "photo"
        case .clipboard: "doc.on.clipboard"
        }
    }
}

struct MainView: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var notifications: PhoneNotifications
    @EnvironmentObject private var files: PhoneFiles
    @EnvironmentObject private var tools: PhoneTools
    @Environment(\.colorScheme) private var scheme
    @AppStorage(Appearance.key) private var appearance = Appearance.system
    @State private var selected: Fingerprint?
    @State private var showingDetails = false
    @State private var query = ""
    @FocusState private var searching: Bool

    private var phones: [HostSnapshot.Device] { model.snapshot.devices }
    private var phone: HostSnapshot.Device? {
        phones.first { $0.id == selected } ?? phones.first(where: \.connected) ?? phones.first
    }

    var body: some View {
        Group {
            if model.startupError == nil, let phone, model.snapshot.pairing == .idle {
                paired(phone)
            } else {
                VStack(spacing: 14) {
                    ProblemBanners()
                    if model.startupError == nil { PairingView() } else { Spacer() }
                }
                .frame(maxWidth: 720).padding(18)
            }
        }
        .foregroundStyle(Theme.ink)
        .frame(minWidth: 740, maxWidth: .infinity, minHeight: 600, maxHeight: .infinity, alignment: .top)
        .background(Theme.window)
        .tint(Theme.blue)
        .toolbar { toolbar }
        // Closing the window must not leave a QR code usable.
        .onDisappear { model.cancelPairing() }
        .onChange(of: phones.isEmpty) { if phones.isEmpty { showingDetails = false } }
        .sheet(isPresented: $showingDetails) {
            if let phone { DeviceDetails(phone: phone) }
        }
    }

    @ToolbarContentBuilder private var toolbar: some ToolbarContent {
        ToolbarItemGroup(placement: .primaryAction) {
            if !phones.isEmpty, model.snapshot.pairing == .idle {
                TextField("Search", text: $query)
                    .textFieldStyle(.roundedBorder).frame(width: 240).focused($searching)
                    .onExitCommand { query = ""; searching = false }
            }
            SettingsLink { Label("Settings", systemImage: "gearshape") }.help("Settings")
            Button {
                appearance = scheme == .dark ? .light : .dark
                appearance.apply()
            } label: {
                Label(scheme == .dark ? "Use Light Theme" : "Use Dark Theme", systemImage: scheme == .dark ? "sun.max" : "moon")
            }
            .help(scheme == .dark ? "Use the light theme" : "Use the dark theme")
        }
    }

    /// Wider than this, rows are hard to follow across.
    private static let contentWidth: CGFloat = 1_000
    /// From here on there is room for two columns.
    private static let twoColumns: CGFloat = 760
    private static let margin: CGFloat = 22

    private func paired(_ phone: HostSnapshot.Device) -> some View {
        HStack(spacing: 0) {
            sidebar(phone)
            Divider()
            GeometryReader { area in ScrollViewReader { scroller in ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    ProblemBanners()
                    NotificationProblems()
                    ClipboardProblem()
                    if !query.isEmpty {
                        SearchResults(query: query)
                    } else {
                        switch model.tab {
                        case .today: TodayView(phone: phone, wide: area.size.width - 2 * Self.margin >= Self.twoColumns, tab: $model.tab)
                        case .notifications: NotificationsView(phone: phone)
                        case .files: FilesView(phone: phone)
                        case .photos: PhotosView(phone: phone)
                        case .clipboard: ClipboardView()
                        }
                    }
                }
                .frame(maxWidth: Self.contentWidth, minHeight: max(0, area.size.height - 2 * Self.margin), alignment: .top)
                .padding(Self.margin).frame(maxWidth: .infinity)
            }
            .scrollBounceBehavior(.basedOnSize)
            // Files can be dropped anywhere on the page, not only on the drop shelf.
            .dropDestination(for: URL.self) { urls, _ in phone.connected && files.send(urls, to: phone.id) }
            // A clicked banner opens its notification.
            .onChange(of: notifications.selection, initial: true) { _, id in
                guard let id else { return }
                query = ""
                Task { scroller.scrollTo(notifications.group(of: id)?.lead.id ?? id, anchor: .center) }
            } } }
        }
        .background {
            Button("Search") { searching = true }.keyboardShortcut("k").hidden().accessibilityHidden(true)
        }
    }

    // MARK: Sidebar

    private func sidebar(_ phone: HostSnapshot.Device) -> some View {
        VStack(spacing: 0) {
            PhonePicture(wallpaper: tools.wallpapers[phone.id], connected: phone.connected)
                .frame(minHeight: 150, maxHeight: 290).padding(.top, 22)
            if phone.connected, let status = tools.status[phone.id] { StatusIcons(status: status).padding(.top, 14) }
            VStack(spacing: 5) {
                if phones.count > 1 {
                    Picker("Phone", selection: Binding(get: { phone.id }, set: { selected = $0 })) {
                        ForEach(phones) { Text($0.trusted.name).tag($0.id) }
                    }
                    .labelsHidden()
                } else {
                    Text(phone.trusted.name).font(.title3.weight(.bold)).lineLimit(1).accessibilityAddTraits(.isHeader)
                }
                if phone.connected { SoundButtons(device: phone.id).padding(.vertical, 5) }
                HStack(spacing: 6) {
                    if phone.connected { Circle().fill(Theme.green).frame(width: 8, height: 8).accessibilityHidden(true) }
                    Text(phone.connected ? "Connected" : "Last seen \(phone.trusted.lastSeen.formatted(.relative(presentation: .named)))")
                        .font(.callout).foregroundStyle(Theme.muted).lineLimit(1)
                }
                Button("Details") { showingDetails = true }.buttonStyle(.plain).font(.callout.weight(.semibold))
                    .foregroundStyle(Theme.blue).help("Connection test, keys and unpairing")
            }
            .padding(.vertical, 14)
            VStack(spacing: 3) { ForEach(MainTab.allCases) { row($0) } }
            Spacer(minLength: 12)
        }
        .padding(.horizontal, 12).frame(width: 218).frame(maxHeight: .infinity).background(Theme.card)
        // Measures the lane once per connection. "Test" in Details repeats it.
        .task(id: phone.connectedSince) {
            if phone.connected, model.echo[phone.id] == nil { model.testConnection(phone.id) }
        }
    }

    private func row(_ item: MainTab) -> some View {
        let current = model.tab == item && query.isEmpty
        let count = item == .notifications ? notifications.groups.reduce(0) { $0 + $1.activeCount } : 0
        return Button { model.tab = item; query = "" } label: {
            HStack(spacing: 10) {
                Image(systemName: item.symbol).frame(width: 20).foregroundStyle(current ? Theme.blue : Theme.muted).accessibilityHidden(true)
                Text(item.rawValue).lineLimit(1)
                Spacer(minLength: 0)
                if count > 0 {
                    Text("\(count)").font(.caption.weight(.bold)).foregroundStyle(Theme.onOrange)
                        .padding(.horizontal, 7).padding(.vertical, 2).background(Theme.orange, in: Capsule())
                }
            }
            .fontWeight(current ? .semibold : .medium)
            .padding(.horizontal, 10).frame(minHeight: 34)
            .background(current ? Theme.blueTint : .clear, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(current ? .isSelected : [])
    }
}

private struct ProblemBanners: View {
    @EnvironmentObject private var model: AppModel

    var body: some View {
        if let error = model.startupError {
            banner("Nearlane can't read its key from the Keychain", error) {
                Button("Try Again") { model.start() }.buttonStyle(.pill)
            }
        }
        if case .failed(let why) = model.snapshot.listening {
            banner("Phones can't reach this Mac", "\(why) Nearlane keeps trying.") {}
        }
        if model.snapshot.listening == .notAllowed {
            Notice(title: "macOS isn't letting Nearlane use the local network", symbol: "network.slash", steps: [
                "Click Open System Settings.", "Choose Local Network under Privacy & Security.", "Turn on Nearlane. It connects by itself after that.",
            ]) {
                Button("Open System Settings") {
                    if let url = URL(string: "x-apple.systempreferences:com.apple.settings.PrivacySecurity.extension?Privacy_LocalNetwork") { NSWorkspace.shared.open(url) }
                }
            }
        }
        if !model.snapshot.online { banner("This Mac isn't on a network", "Join the Wi-Fi your phone uses. Your phone reconnects by itself.") {} }
        if let problem = model.snapshot.problem { banner("Something needs attention", problem) {} }
    }

    private func banner(_ title: String, _ detail: String, @ViewBuilder action: () -> some View) -> some View {
        HStack(alignment: .top, spacing: 12) {
            IconBadge(symbol: "exclamationmark.triangle", tone: .orange)
            VStack(alignment: .leading, spacing: 2) {
                Text(title).fontWeight(.semibold)
                Text(detail).foregroundStyle(Theme.muted).fixedSize(horizontal: false, vertical: true)
            }
            Spacer(minLength: 0)
            action()
        }
        .card(padding: 14)
    }
}

extension HostSnapshot.Device {
    var connected: Bool { connectedSince != nil }
}
