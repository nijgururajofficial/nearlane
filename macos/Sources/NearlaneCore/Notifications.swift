import Foundation

public enum NotificationEvent: Sendable {
    case state(Fingerprint, NotificationState)
    case posted(Fingerprint, NotificationPosted)
    case removed(Fingerprint, key: String)
}

/// What happened to an action or reply. Raw values are wire names, except `noAnswer`.
public enum ActionOutcome: String, Sendable { case done, gone, failed, notAllowed = "not_allowed", noAnswer }

public struct NotificationEntry: Identifiable, Equatable, Sendable {
    public let id: UUID
    public let device: Fingerprint
    public internal(set) var posted: NotificationPosted
    /// Still showing on the phone, and this is its latest version, so it can be dismissed or acted on.
    public internal(set) var isActive: Bool
    public var date: Date { Date(timeIntervalSince1970: Double(posted.postedAt) / 1000) }
}

/// Notification history, newest first. Lives in memory only.
public struct NotificationLog: Sendable {
    public enum Delivery: Equatable, Sendable {
        /// Show a banner with sound.
        case alert
        /// Add to Notification Center without interrupting.
        case quiet
        /// Too old to interrupt anyone. Happens when a phone reconnects.
        case historyOnly
        /// Nothing new to show.
        case none
    }

    static let limit = 200
    static let alertWindow: TimeInterval = 120
    /// Some apps post the same thing twice under different keys.
    static let repeatWindow: TimeInterval = 10
    public private(set) var entries: [NotificationEntry] = []
    public init() {}

    public func current(_ key: String, on device: Fingerprint) -> NotificationEntry? {
        entries.first { $0.device == device && $0.posted.key == key && $0.isActive }
    }

    public mutating func receive(_ posted: NotificationPosted, from device: Fingerprint, now: Date = .now) -> Delivery {
        var id = UUID()
        if let i = entries.firstIndex(where: { $0.device == device && $0.posted.key == posted.key }) {
            let old = entries[i].posted
            let sameText = old.title == posted.title && old.text == posted.text
            if sameText, entries[i].isActive || old.postedAt == posted.postedAt {
                entries[i].posted = posted
                entries[i].isActive = true
                return .none
            }
            if entries[i].isActive, !posted.isMessage {
                // The app changed its notification. The phone no longer shows the old wording, so neither does the Mac.
                id = entries.remove(at: i).id
            } else {
                entries[i].isActive = false
            }
        }
        let twin = entries.contains {
            $0.device == device && $0.posted.key != posted.key && $0.posted.packageName == posted.packageName
                && $0.posted.title == posted.title && $0.posted.text == posted.text
                && abs($0.date.timeIntervalSince1970 - Double(posted.postedAt) / 1000) < Self.repeatWindow
        }
        // An older entry with nothing the new one doesn't say.
        entries.removeAll { !$0.isActive && $0.device == device && posted.repeats($0.posted) }
        let entry = NotificationEntry(id: id, device: device, posted: posted, isActive: true)
        entries.insert(entry, at: entries.firstIndex { $0.posted.postedAt <= posted.postedAt } ?? entries.count)
        if entries.count > Self.limit { entries.removeLast(entries.count - Self.limit) }
        if twin || now.timeIntervalSince(entry.date) > Self.alertWindow { return .historyOnly }
        return posted.silent ? .quiet : .alert
    }

    /// This and whatever else on the phone has the same text. The lists show those once.
    public func alike(_ entry: NotificationEntry) -> [NotificationEntry] {
        entries.filter {
            $0.isActive && $0.device == entry.device && $0.posted.packageName == entry.posted.packageName
                && $0.posted.title == entry.posted.title && $0.posted.text == entry.posted.text
        }
    }

    /// Marks a notification as gone from the phone.
    public mutating func end(_ key: String, on device: Fingerprint) {
        for i in entries.indices where entries[i].device == device && entries[i].posted.key == key {
            entries[i].isActive = false
        }
    }

    /// Ends everything the phone no longer shows. Returns the keys to withdraw.
    public mutating func sync(active: [String], on device: Fingerprint) -> [String] {
        let keep = Set(active)
        let gone = entries.filter { $0.device == device && $0.isActive && !keep.contains($0.posted.key) }.map(\.posted.key)
        gone.forEach { end($0, on: device) }
        return gone
    }

    public mutating func forget(_ device: Fingerprint) { entries.removeAll { $0.device == device } }
    public mutating func clear() { entries.removeAll { !$0.isActive } }
}

extension NotificationPosted {
    /// Something a person can be answered on, such as a chat.
    var isMessage: Bool { actions.contains(where: \.reply) }

    /// Messaging apps put a count after the name, as in "Alice (3 messages)".
    var sender: String {
        let title = (title ?? "").trimmingCharacters(in: .whitespaces)
        guard title.hasSuffix(")"), let open = title.lastIndex(of: "("), title[title.index(after: open)...].first?.isNumber == true else { return title }
        let name = title[..<open].trimmingCharacters(in: .whitespaces)
        return name.isEmpty ? title : name
    }

    /// Whether this says everything `other` said, line by line.
    func repeats(_ other: NotificationPosted) -> Bool {
        func lines(_ text: String?) -> Set<Substring> { Set((text ?? "").split(separator: "\n")) }
        return packageName == other.packageName && sender == other.sender && lines(other.text).isSubset(of: lines(text))
    }
}

/// What one person sent in one app, or everything from an app whose notifications are not messages.
public struct NotificationGroup: Identifiable, Equatable, Sendable {
    public let id: String
    /// Nil when the group is an app.
    public let person: String?
    /// What is still on the phone comes first, then newest first. The same text appears once. Never empty.
    public private(set) var entries: [NotificationEntry]

    public var lead: NotificationEntry { entries[0] }
    public var isActive: Bool { lead.isActive }
    public var activeCount: Int { entries.filter(\.isActive).count }

    /// Takes entries newest first and keeps that order. Groups with something still on the phone come first.
    public static func groups(_ all: [NotificationEntry]) -> [NotificationGroup] {
        var order: [String] = [], groups: [String: NotificationGroup] = [:]
        for entry in all.filter(\.isActive) + all.filter({ !$0.isActive }) {
            let sender = entry.posted.sender
            let person = entry.posted.isMessage && !sender.isEmpty ? sender : nil
            let id = "\(entry.device)|\(entry.posted.packageName)|\(person ?? "")"
            guard let known = groups[id] else {
                order.append(id)
                groups[id] = NotificationGroup(id: id, person: person, entries: [entry])
                continue
            }
            if !known.entries.contains(where: { $0.posted.title == entry.posted.title && $0.posted.text == entry.posted.text }) {
                groups[id]?.entries.append(entry)
            }
        }
        return order.compactMap { groups[$0] }
    }
}

/// The person's name must not reach a log either.
extension NotificationGroup: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public var description: String { "NotificationGroup(\(entries.count) entries, content hidden)" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: ["count": entries.count]) }
}

/// The text of a native notification.
public struct NotificationText: Equatable, Sendable {
    public var title: String, subtitle: String, body: String

    /// More than a banner can show. The history has the rest.
    static let maxTitle = 100, maxBody = 300

    private static func short(_ text: String, _ limit: Int) -> String {
        text.count > limit ? text.prefix(limit - 1).trimmingCharacters(in: .whitespacesAndNewlines) + "…" : text
    }

    /// With `hidden`, only the app's name is revealed. Titles are hidden too, because they are usually a person's name.
    public init(_ posted: NotificationPosted, hidden: Bool) {
        if hidden {
            (title, subtitle, body) = (posted.app, "", "New notification")
        } else if let title = posted.title, !title.isEmpty {
            (self.title, subtitle, body) = (Self.short(title, Self.maxTitle), posted.app, Self.short(posted.text ?? "", Self.maxBody))
        } else {
            (title, subtitle, body) = (posted.app, "", Self.short(posted.text ?? "", Self.maxBody))
        }
    }
}
