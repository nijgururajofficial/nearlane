import AppKit
import NearlaneCore
import os
import UserNotifications

/// Shows the phone's notifications natively and sends what the person does with them back to the phone.
///
/// Never log titles, text, replies or which apps they came from.
@MainActor
final class PhoneNotifications: NSObject, ObservableObject {
    enum ActionState: Equatable { case sending, done(String), failed(String) }

    @Published private(set) var log = NotificationLog() { didSet { groups = NotificationGroup.groups(log.entries) } }
    /// What the lists show.
    @Published private(set) var groups: [NotificationGroup] = []
    @Published private(set) var phones: [Fingerprint: NotificationState] = [:]
    @Published private(set) var authorization = UNAuthorizationStatus.notDetermined
    @Published private(set) var icons: [String: NSImage] = [:]
    @Published private(set) var actionStates: [UUID: ActionState] = [:]
    @Published var selection: UUID?

    var server: HostServer?
    weak var tools: PhoneTools?
    weak var files: PhoneFiles?
    /// Brings the main window forward on the notifications page.
    var openHistory: (() -> Void)?
    /// The same for the phone page, where received text is listed.
    var openPhonePage: (() -> Void)?

    private let center = UNUserNotificationCenter.current()
    private var categories: [String: UNNotificationCategory] = [:]
    private var iconFiles: [String: Data] = [:]
    private var iconFetches: [String: Task<Void, Never>] = [:]
    private var asked = false
    private let logger = Logger(subsystem: Bundle.main.bundleIdentifier ?? "app.nearlane.mac", category: "notifications")

    override init() {
        super.init()
        center.delegate = self
        // Left over from the last run, when their history was forgotten.
        center.removeAllDeliveredNotifications()
        DistributedNotificationCenter.default().addObserver(
            self, selector: #selector(screenLocked), name: .init("com.apple.screenIsLocked"), object: nil)
        NotificationCenter.default.addObserver(
            self, selector: #selector(becameActive), name: NSApplication.didBecomeActiveNotification, object: nil)
    }

    // MARK: Permission on this Mac

    /// Asks once a phone is paired, when the reason for asking is clear.
    func requestPermissionIfNeeded() {
        guard !asked else { return }
        asked = true
        Task {
            _ = try? await center.requestAuthorization(options: [.alert, .sound])
            await refreshAuthorization()
        }
    }

    func refreshAuthorization() async {
        authorization = await center.notificationSettings().authorizationStatus
    }

    @objc private func becameActive() { Task { await refreshAuthorization() } }

    static func openSystemSettings() {
        let id = Bundle.main.bundleIdentifier ?? ""
        if let url = URL(string: "x-apple.systempreferences:com.apple.Notifications-Settings.extension?id=\(id)") {
            NSWorkspace.shared.open(url)
        }
    }

    // MARK: From the phone

    func handle(_ event: NotificationEvent) {
        switch event {
        case .state(let device, let state):
            phones[device] = state
            withdraw(log.sync(active: state.active, on: device), device)
        case .removed(let device, let key):
            log.end(key, on: device)
            withdraw([key], device)
        case .posted(let device, let posted):
            let delivery = log.receive(posted, from: device)
            loadIcon(posted.icon, from: device)
            // An updated notification keeps its ID. What was said about the old wording no longer applies.
            if delivery != .none, let entry = log.current(posted.key, on: device) { actionStates[entry.id] = nil }
            guard delivery == .alert || delivery == .quiet && FilterSettings.showSilent, let entry = log.current(posted.key, on: device) else { return }
            Task { await show(entry, quiet: delivery == .quiet) }
        }
    }

    func forget(_ device: Fingerprint) {
        withdraw(log.entries.filter { $0.device == device }.map(\.posted.key), device)
        log.forget(device)
        phones[device] = nil
    }

    func loadIcon(_ hash: String?, from device: Fingerprint) {
        guard let hash, iconFiles[hash] == nil, iconFetches[hash] == nil, let server else { return }
        iconFetches[hash] = Task {
            let data = await withCheckedContinuation { done in server.fetchIcon(device, hash: hash) { done.resume(returning: $0) } }
            if let data, let image = NSImage(data: data) {
                iconFiles[hash] = data
                icons[hash] = image
            }
            iconFetches[hash] = nil
        }
    }

    // MARK: Native notifications

    private static func identifier(_ device: Fingerprint, _ key: String) -> String { "\(device)|\(key)" }

    private func withdraw(_ keys: [String], _ device: Fingerprint) {
        let ids = keys.map { Self.identifier(device, $0) }
        center.removeDeliveredNotifications(withIdentifiers: ids)
        center.removePendingNotificationRequests(withIdentifiers: ids)
    }

    private func show(_ entry: NotificationEntry, quiet: Bool) async {
        // Wait briefly for an app's icon the first time it appears. Late icons still reach the history.
        if let hash = entry.posted.icon {
            for _ in 0..<10 where iconFetches[hash] != nil { try? await Task.sleep(for: .milliseconds(50)) }
        }
        guard log.current(entry.posted.key, on: entry.device) == entry else { return }
        await refreshAuthorization()
        let delay = Int(Date().timeIntervalSince(entry.date) * 1000)
        logger.info("Received \(delay) ms after the phone posted it")
        guard authorization == .authorized || authorization == .provisional else {
            logger.notice("macOS is not allowing Nearlane to show notifications")
            return
        }
        let hidden = Self.hidesText
        await add(entry, quiet: quiet, hidden: hidden)
    }

    private func add(_ entry: NotificationEntry, quiet: Bool, hidden: Bool) async {
        let text = NotificationText(entry.posted, hidden: hidden)
        let content = UNMutableNotificationContent()
        content.title = text.title
        content.subtitle = text.subtitle
        content.body = text.body
        content.threadIdentifier = "\(entry.device)|\(entry.posted.packageName)"
        content.categoryIdentifier = await category(for: entry.posted.actions)
        content.userInfo = ["entry": entry.id.uuidString]
        content.sound = quiet || !FilterSettings.playSound ? nil : .default
        content.interruptionLevel = quiet ? .passive : .active
        if let hash = entry.posted.icon, let icon = attachment(hash) { content.attachments = [icon] }
        // The same identifier replaces the older version of this notification.
        let request = UNNotificationRequest(identifier: Self.identifier(entry.device, entry.posted.key), content: content, trigger: nil)
        do {
            try await center.add(request)
        } catch {
            logger.error("Could not show a notification: \((error as NSError).code)")
        }
    }

    private func attachment(_ hash: String) -> UNNotificationAttachment? {
        guard let data = iconFiles[hash] else { return nil }
        // The system moves the file away, so it needs a new one each time.
        let file = FileManager.default.temporaryDirectory.appending(path: "\(UUID().uuidString).png")
        guard (try? data.write(to: file)) != nil else { return nil }
        return try? UNNotificationAttachment(identifier: hash, url: file)
    }

    /// Buttons come from categories, which must be registered first. Each distinct set of buttons gets one.
    private func category(for actions: [NotificationActionInfo]) async -> String {
        let id = "phone:" + actions.map { "\($0.id)/\($0.title)/\($0.reply)" }.joined(separator: "|")
        if categories[id] == nil {
            let buttons = actions.map { action in
                action.reply
                    ? UNTextInputNotificationAction(identifier: action.id, title: action.title, options: [],
                                                    textInputButtonTitle: "Send", textInputPlaceholder: "Reply")
                    : UNNotificationAction(identifier: action.id, title: action.title, options: [])
            }
            // customDismissAction reports an explicit dismissal. A banner that merely times out is not one.
            categories[id] = UNNotificationCategory(identifier: id, actions: buttons, intentIdentifiers: [],
                                                    hiddenPreviewsBodyPlaceholder: "New notification",
                                                    options: [.customDismissAction])
            center.setNotificationCategories(Set(categories.values))
            // Registration is asynchronous. Reading it back makes sure it has landed.
            _ = await center.notificationCategories()
        }
        return id
    }

    // MARK: Links and text from the phone

    private nonisolated static let sharePrefix = "share:"

    func show(_ item: ReceivedText) {
        Task { await add(item, hidden: Self.hidesText, quiet: false) }
    }

    func withdraw(_ item: ReceivedText) {
        center.removeDeliveredNotifications(withIdentifiers: [Self.sharePrefix + item.id.uuidString])
    }

    private func add(_ item: ReceivedText, hidden: Bool, quiet: Bool) async {
        await refreshAuthorization()
        guard authorization == .authorized || authorization == .provisional else { return }
        let id = item.link == nil ? "received-text" : "received-link"
        if categories[id] == nil {
            var buttons = [UNNotificationAction(identifier: "copy", title: "Copy"), UNNotificationAction(identifier: "dismiss", title: "Dismiss")]
            if item.link != nil { buttons.insert(UNNotificationAction(identifier: "open", title: "Open"), at: 0) }
            categories[id] = UNNotificationCategory(identifier: id, actions: buttons, intentIdentifiers: [], options: [.customDismissAction])
            center.setNotificationCategories(Set(categories.values))
            _ = await center.notificationCategories()
        }
        let content = UNMutableNotificationContent()
        content.title = item.link == nil ? "Text from your phone" : "Link from your phone"
        content.body = hidden ? Self.hiddenText : item.text.count > 300 ? item.text.prefix(299) + "…" : item.text
        content.categoryIdentifier = id
        content.sound = quiet ? nil : .default
        content.interruptionLevel = quiet ? .passive : .active
        try? await center.add(UNNotificationRequest(identifier: Self.sharePrefix + item.id.uuidString, content: content, trigger: nil))
    }

    private func respondToShare(_ id: String, action: String) {
        guard let tools, let item = tools.received.first(where: { $0.id.uuidString == id }) else { return }
        logger.info("Banner response for shared text: \(action, privacy: .public)")
        switch action {
        case "open": tools.open(item)
        case "copy": tools.copy(item)
        case "dismiss", UNNotificationDismissActionIdentifier: tools.dismiss(item)
        default: if item.link == nil { openPhonePage?() } else { tools.open(item) }
        }
    }

    // MARK: Feedback

    /// Answers a keyboard shortcut used in another app. Good news leaves by itself.
    func tell(_ title: String, _ body: String, brief: Bool) {
        Task {
            await refreshAuthorization()
            guard authorization == .authorized || authorization == .provisional else { return NSSound.beep() }
            let content = UNMutableNotificationContent()
            content.title = title
            content.body = body
            let id = "feedback"
            center.removeDeliveredNotifications(withIdentifiers: [id])
            try? await center.add(UNNotificationRequest(identifier: id, content: content, trigger: nil))
            guard brief else { return }
            try? await Task.sleep(for: .seconds(4))
            center.removeDeliveredNotifications(withIdentifiers: [id])
        }
    }

    // MARK: Received files

    private nonisolated static let filePrefix = "file:"

    func show(_ file: FileTransfer) {
        Task {
            await refreshAuthorization()
            guard authorization == .authorized || authorization == .provisional else { return }
            if categories["received-file"] == nil {
                categories["received-file"] = UNNotificationCategory(
                    identifier: "received-file", actions: [UNNotificationAction(identifier: "open", title: "Open")], intentIdentifiers: [])
                center.setNotificationCategories(Set(categories.values))
                _ = await center.notificationCategories()
            }
            let content = UNMutableNotificationContent()
            content.title = "File from your phone"
            content.body = Self.hidesText ? Self.hiddenText : file.name
            content.categoryIdentifier = "received-file"
            content.sound = .default
            try? await center.add(UNNotificationRequest(identifier: Self.filePrefix + file.id.uuidString, content: content, trigger: nil))
        }
    }

    private nonisolated static let hiddenText = "Open Nearlane to see it"

    private func respondToFile(_ id: String, action: String) {
        guard let files, let file = files.transfers.first(where: { $0.id.uuidString == id }) else { return }
        if action == "open" { if let url = files.location(file) { NSWorkspace.shared.open(url) } } else { files.reveal(file) }
    }

    // MARK: Lock screen

    private static var screenIsLocked: Bool {
        (CGSessionCopyCurrentDictionary() as? [String: Any])?["CGSSessionScreenIsLocked"] as? Bool ?? false
    }

    private static var hidesText: Bool { PrivacySettings.privacyMode || PrivacySettings.hideTextWhenLocked && screenIsLocked }

    @objc private func screenLocked() {
        if PrivacySettings.hideTextWhenLocked { hideDelivered() }
    }

    /// Rewrites what is already in Notification Center, which the lock screen or someone watching can see.
    func hideDelivered() {
        Task {
            let delivered = await center.deliveredNotifications().map(\.request)
            let shown = Set(delivered.map(\.identifier))
            for request in delivered where request.identifier.hasPrefix(Self.filePrefix) {
                guard let content = request.content.mutableCopy() as? UNMutableNotificationContent else { continue }
                content.body = Self.hiddenText
                content.sound = nil
                content.interruptionLevel = .passive
                try? await center.add(UNNotificationRequest(identifier: request.identifier, content: content, trigger: nil))
            }
            for entry in log.entries where entry.isActive && shown.contains(Self.identifier(entry.device, entry.posted.key)) {
                await add(entry, quiet: true, hidden: true)
            }
            for item in tools?.received ?? [] where shown.contains(Self.sharePrefix + item.id.uuidString) {
                await add(item, hidden: true, quiet: true)
            }
        }
    }

    // MARK: To the phone

    func dismiss(_ entry: NotificationEntry) {
        guard entry.isActive else { return }
        for same in log.alike(entry) {
            server?.dismissNotification(same.device, key: same.posted.key)
            log.end(same.posted.key, on: same.device)
            withdraw([same.posted.key], same.device)
        }
    }

    func dismiss(_ group: NotificationGroup) { group.entries.filter(\.isActive).forEach(dismiss) }
    func group(of entry: UUID) -> NotificationGroup? {
        groups.first { $0.entries.contains { $0.id == entry } }
    }

    func perform(_ action: NotificationActionInfo, on entry: NotificationEntry, text: String?, fromBanner: Bool = false) {
        guard let server else { return }
        actionStates[entry.id] = .sending
        server.performAction(entry.device, key: entry.posted.key, action: action.id, text: text) { [weak self] outcome in
            Task { @MainActor in self?.finished(outcome, action, entry, fromBanner) }
        }
    }

    private func finished(_ outcome: ActionOutcome, _ action: NotificationActionInfo, _ entry: NotificationEntry, _ fromBanner: Bool) {
        let problem: String
        switch outcome {
        case .done:
            actionStates[entry.id] = .done(action.reply ? "Reply sent" : "Done")
            return
        case .gone: problem = "It's no longer on the phone."
        case .failed: problem = "The app on the phone didn't accept it."
        case .notAllowed: problem = "It's turned off on the phone."
        case .noAnswer: problem = "The phone didn't answer."
        }
        let what = action.reply ? "Reply not sent" : "“\(action.title)” didn't work"
        actionStates[entry.id] = .failed("\(what). \(problem)")
        // The banner is gone by now, so say so where the person will see it.
        guard fromBanner else { return }
        let content = UNMutableNotificationContent()
        content.title = what
        content.body = "\(entry.posted.app): \(problem)"
        content.userInfo = ["entry": entry.id.uuidString]
        center.add(UNNotificationRequest(identifier: UUID().uuidString, content: content, trigger: nil))
    }

    func setMuted(_ packageName: String, _ muted: Bool, on device: Fingerprint) {
        server?.setMuted(device, packageName: packageName, muted: muted)
    }

    func setMuted(_ apps: [AppInfo], _ muted: Bool, on device: Fingerprint) {
        let names = Set(apps.map(\.packageName))
        // Shown at once. The phone then sends the list it has saved.
        phones[device]?.muted.removeAll { names.contains($0.packageName) }
        if muted { phones[device]?.muted += apps.map { MutedApp(packageName: $0.packageName, app: $0.app) } }
        server?.setMuted(device, packageNames: apps.map(\.packageName), muted: muted)
    }

    /// Nil when the phone did not answer.
    func apps(on device: Fingerprint) async -> [AppInfo]? {
        guard let server else { return nil }
        return await withCheckedContinuation { done in server.listApps(device) { done.resume(returning: $0) } }
    }

    func isMuted(_ entry: NotificationEntry) -> Bool {
        phones[entry.device]?.muted.contains { $0.packageName == entry.posted.packageName } ?? false
    }

    func clearHistory() { log.clear() }
}

extension PhoneNotifications: UNUserNotificationCenterDelegate {
    nonisolated func userNotificationCenter(_: UNUserNotificationCenter,
                                            willPresent notification: UNNotification) async -> UNNotificationPresentationOptions {
        notification.request.content.interruptionLevel == .passive ? [.list] : [.banner, .list, .sound]
    }

    nonisolated func userNotificationCenter(_: UNUserNotificationCenter, didReceive response: UNNotificationResponse) async {
        let request = response.notification.request.identifier
        if request.hasPrefix(Self.sharePrefix) {
            return await respondToShare(String(request.dropFirst(Self.sharePrefix.count)), action: response.actionIdentifier)
        }
        if request.hasPrefix(Self.filePrefix) {
            return await respondToFile(String(request.dropFirst(Self.filePrefix.count)), action: response.actionIdentifier)
        }
        let id = (response.notification.request.content.userInfo["entry"] as? String).flatMap(UUID.init(uuidString:))
        let text = (response as? UNTextInputNotificationResponse)?.userText
        await respond(to: id, action: response.actionIdentifier, text: text)
    }

    private func respond(to id: UUID?, action: String, text: String?) {
        let entry = log.entries.first { $0.id == id }
        let kind = switch action {
        case UNNotificationDefaultActionIdentifier: "open"
        case UNNotificationDismissActionIdentifier: "dismiss"
        default: text == nil ? "action" : "reply"
        }
        logger.info("Banner response: \(kind, privacy: .public), known: \(entry != nil)")
        switch action {
        case UNNotificationDefaultActionIdentifier:
            selection = entry?.id
            openHistory?()
        case UNNotificationDismissActionIdentifier:
            if let entry { dismiss(entry) }
        default:
            guard let entry, let button = entry.posted.actions.first(where: { $0.id == action }) else { return }
            perform(button, on: entry, text: text, fromBanner: true)
        }
    }
}
