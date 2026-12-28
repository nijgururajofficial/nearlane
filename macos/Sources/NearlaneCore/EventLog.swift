import Foundation

/// What happened to the connection, for people reporting a problem. Kept on this Mac until someone exports it.
///
/// A fact can hold only a number, a yes or no, or text written in this source code (`StaticString`). There is no
/// way to pass in text from a notification, the clipboard, a file or a photo.
public final class EventLog: @unchecked Sendable {
    public struct Fact: Sendable {
        let text: String
        public static func count(_ key: StaticString, _ value: Int) -> Fact { Fact(text: "\(key)=\(value)") }
        public static func flag(_ key: StaticString, _ value: Bool) -> Fact { Fact(text: "\(key)=\(value)") }
        public static func code(_ key: StaticString, _ value: StaticString) -> Fact { Fact(text: "\(key)=\(value)") }
    }

    private let lock = NSLock()
    private let writer = DispatchQueue(label: "app.nearlane.log", qos: .utility)
    private let file: URL?
    private let limit: Int
    private var lines: [String] = []
    private var written = 0

    public init(file: URL? = nil, limit: Int = 2_000) {
        self.file = file
        self.limit = limit
        guard let file else { return }
        try? FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        if let old = try? String(contentsOf: file, encoding: .utf8) {
            lines = old.split(separator: "\n").suffix(limit).map(String.init)
            written = lines.count
        }
    }

    public func add(_ event: StaticString, _ facts: Fact...) {
        let time = Date().formatted(.iso8601.year().month().day().time(includingFractionalSeconds: true))
        let line = (["\(time)Z", "\(event)"] + facts.map(\.text)).joined(separator: " ")
        lock.withLock {
            lines.append(line)
            if lines.count > limit { lines.removeFirst() }
            written += 1
            guard let file else { return }
            // Start the file again once it holds twice what is worth keeping.
            let all = written > limit * 2 ? lines : nil
            if let all { written = all.count }
            writer.async {
                if all == nil, let handle = try? FileHandle(forWritingTo: file) {
                    defer { try? handle.close() }
                    _ = try? handle.seekToEnd()
                    try? handle.write(contentsOf: Data((line + "\n").utf8))
                } else {
                    try? Data(((all ?? [line]).joined(separator: "\n") + "\n").utf8).write(to: file, options: .atomic)
                }
            }
        }
    }

    public func clear() {
        lock.withLock {
            lines = []
            written = 0
            if let file { writer.async { try? FileManager.default.removeItem(at: file) } }
        }
    }

    /// `about` describes the app and system. Never put names people chose in it.
    public func export(about: [(String, String)]) -> String {
        let events = lock.withLock { lines }
        return (["Nearlane debug log",
                 "Contains no notification text, clipboard text, file names, file contents, photos, device names or addresses.", ""]
            + about.map { "\($0.0): \($0.1)" } + [""] + events).joined(separator: "\n") + "\n"
    }
}
