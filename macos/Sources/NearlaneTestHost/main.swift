import Foundation
import NearlaneCore

// Headless Mac host for the interop test.
//   NearlaneTestHost <state-directory>
// Commands on stdin: pair | confirm | cancel | unpair | echo | quit
//   send <path> | stop | again | photos | thumb <id> | fetch <id>   (stop and again act on the newest transfer)
//   dismiss <key> | act <key> <action> [text] | mute <package> | unmute <package> | icon <hash>
//   sound <sound|vibrate|silent|quiet|loud> | apps | only <package> | all   (quiet and loud switch Do Not Disturb)
//   sleep | wake | bye | log
//   paper <file or text or none> | picture <hash> [save to]
//   camera | front | mirror | unwatch | keyframe   (front is the front camera)
//   touch down|move|up <x> <y> | type <text> | press <key>   (while mirroring)
// Events on stdout, one per line.

setvbuf(stdout, nil, _IOLBF, 0)
let directory = URL(filePath: CommandLine.arguments[1])
let store = try TrustStore(storage: FileStorage(directory: directory))
// NEARLANE_TEST_VERSION pretends this Mac speaks only that protocol version.
let version = ProcessInfo.processInfo.environment["NEARLANE_TEST_VERSION"].flatMap(Int.init) ?? NearlaneProtocol.version
// NEARLANE_TEST_TIMEOUTS=<ask>,<stall>,<keep> makes files time out sooner, in seconds.
let times = (ProcessInfo.processInfo.environment["NEARLANE_TEST_TIMEOUTS"] ?? "").split(separator: ",").compactMap { Double($0) }
let timeouts = times.count == 3 ? FileTimeouts(ask: times[0], stall: times[1], keep: times[2]) : FileTimeouts()
let log = EventLog()
let host = HostServer(store: store, name: "Test Mac", appVersion: "test", advertise: false, log: log, versions: version...version, fileTimeouts: timeouts)
let latest = Latest()

final class Latest: @unchecked Sendable {
    private let lock = NSLock()
    private var snapshot = HostSnapshot()
    func swap(_ new: HostSnapshot) -> HostSnapshot { lock.withLock { let old = snapshot; snapshot = new; return old } }
    var device: Fingerprint? { lock.withLock { snapshot.devices.first?.id } }
}

host.onChange = { new in
    let old = latest.swap(new)
    if new.listening != old.listening, case .ready(let port) = new.listening { print("ready \(port)") }
    if new.pairing != old.pairing {
        switch new.pairing {
        case .idle: print("idle")
        case .showingQR(let payload, _): print("qr \(payload.url)")
        case .verifying(let code, let name, let here): if !here { print("code \(code) \(name)") }
        case .succeeded(let name): print("paired \(name)")
        case .failed(let why): print("failed \(why)")
        }
    }
    if new.devices.map(\.connectedSince) != old.devices.map(\.connectedSince) {
        print("devices \(new.devices.count) connected \(new.devices.filter { $0.connectedSince != nil }.count)")
    }
}
host.onNotification = { event in
    // Test data only. The app itself never prints notifications.
    switch event {
    case .state(_, let s): print("state access=\(s.access) active=\(s.active.joined(separator: ",")) muted=\(s.muted.map(\.packageName).joined(separator: ","))")
    case .posted(_, let n): print("posted \(n.key) \(n.text ?? "-") actions=\(n.actions.map(\.id).joined(separator: ","))")
    case .removed(_, let key): print("removed \(key)")
    }
}
host.onTool = { event in
    switch event {
    case .clipboard(_, let push): print("clip \(push.text)")
    case .shared(_, let text): print("shared \(text)")
    case .status(_, let s): print("status \(s.batteryPercent) \(s.charging)")
    case .sound(_, let s): print("sound \(s.mode.rawValue) \(s.doNotDisturb) \(s.canChange)")
    case .ringing(_, let on): print("ringing \(on)")
    case .photosChanged: print("photos changed")
    case .videoOffered(_, let source): print("offered \(source.rawValue)")
    case .video(_, let s): print("video \(describe(s))")
    case .wallpaper(_, let w): print("wallpaper \(w.hash ?? "-") \(w.colors.joined(separator: ","))")
    }
}
host.onVideoFrame = { _, frame in
    print("frame \(frame.number) key=\(frame.keyframe) turns=\(frame.turns) bytes=\(frame.data.count) sum=\(frame.data.reduce(0) { ($0 + Int($1)) % 65_521 })")
}
func describe(_ s: VideoState) -> String { "\(s.source.rawValue) \(s.state.rawValue) \(s.reason ?? "-") \(s.facing?.rawValue ?? "-")\(s.control.map { $0 ? " control" : " look" } ?? "")" }
func watch(_ source: VideoSource, _ facing: CameraFacing? = nil) {
    guard let fp = latest.device else { return }
    host.startVideo(fp, source, facing: facing) { answer in
        switch answer {
        case .state(let s): print("watching \(describe(s))")
        case .unsupported: print("watching unsupported")
        case .noAnswer: print("watching no answer")
        }
    }
}
let files = Files()

final class Files: @unchecked Sendable {
    private let lock = NSLock()
    private var last: [FileTransfer] = []
    func update(_ new: [FileTransfer]) {
        let old = lock.withLock { let old = last; last = new; return old }
        for t in new where old.first(where: { $0.id == t.id })?.state != t.state { print("transfer \(t.incoming ? "in" : "out") \(t.state) \(t.bytes)/\(t.size) \(t.name)") }
        if let t = new.first, t.state == .active, t.bytes > 0 { print("progress \(t.bytes) \(Int(t.bytesPerSecond))") }
    }
    var newest: UUID? { lock.withLock { last.first?.id } }
}
host.onTransfers = { files.update($0) }
host.setSaveFolder(directory.appending(path: "saved"))
host.start()

while let line = readLine() {
    let words = line.split(separator: " ", maxSplits: 3).map(String.init)
    if words.count > 1, words[0] == "paper" { host.setWallpaper(words[1] == "none" ? nil : FileManager.default.contents(atPath: words[1]) ?? Data(line.dropFirst(6).utf8)); continue }
    if words.count > 1, let fp = latest.device {
        switch words[0] {
        case "dismiss": host.dismissNotification(fp, key: words[1])
        case "act": host.performAction(fp, key: words[1], action: words[2], text: words.count > 3 ? words[3] : nil) { print("result \($0.rawValue)") }
        case "mute", "unmute": host.setMuted(fp, packageName: words[1], muted: words[0] == "mute")
        case "only": host.listApps(fp) { host.setMuted(fp, packageNames: ($0 ?? []).map(\.packageName).filter { $0 != words[1] }, muted: true) }
        case "sound": host.setSound(fp, mode: SoundMode(rawValue: words[1]), doNotDisturb: words[1] == "quiet" ? true : words[1] == "loud" ? false : nil) {
            print("sounded \($0.map { "\($0.mode.rawValue) \($0.doNotDisturb) \($0.canChange)" } ?? "nothing")")
        }
        case "clip":
            let gate = ClipboardGate(origin: host.fingerprint)
            if let push = gate.outgoing(String(line.dropFirst(5))) { host.pushClipboard(push) { print("pushed \($0)") } }
        case "share": host.share(fp, text: String(line.dropFirst(6))) { print("share \($0)") }
        case "picture": host.fetchWallpaper(fp, hash: words[1]) { jpeg in
            if words.count > 2 { FileManager.default.createFile(atPath: words[2], contents: jpeg) }
            print("picture \(jpeg?.count ?? -1)")
        }
        case "send": host.sendFile(fp, URL(filePath: String(line.dropFirst(5))))
        case "thumb": host.fetchPhotoImage(fp, id: words[1], maxPixels: 320) { print("thumb \($0?.count ?? -1)") }
        case "fetch":
            host.listPhotos(fp) { list in
                guard let photo = list?.photos.first(where: { $0.id == words[1] }) else { return print("fetched no such photo") }
                host.downloadPhoto(fp, photo, to: directory.appending(path: "photos")) { print("fetched \($0?.lastPathComponent ?? "nothing")") }
            }
        case "touch": if let phase = VideoTouch.Phase(rawValue: words[1]), let x = Double(words[2]), let y = Double(words[3]) { host.touch(fp, VideoTouch(phase, x: x, y: y)) }
        case "type": host.type(fp, String(line.dropFirst(5)))
        case "press": if let key = VideoKey.Key(rawValue: words[1]) { host.press(fp, key) }
        case "icon": host.fetchIcon(fp, hash: words[1]) { print("icon \($0?.count ?? -1)") }
        default: print("unknown \(line)")
        }
        continue
    }
    switch line {
    case "ring", "hush": if let fp = latest.device { host.ring(fp, line == "ring") { print("rang \($0.map(String.init) ?? "nothing")") } }
    case "apps": if let fp = latest.device { host.listApps(fp) { print("apps \(($0 ?? []).map { "\($0.packageName)=\($0.app)" }.joined(separator: ","))") } }
    case "all": if let fp = latest.device { host.listApps(fp) { host.setMuted(fp, packageNames: ($0 ?? []).map(\.packageName), muted: false) } }
    case "photos": if let fp = latest.device { host.listPhotos(fp) { print("photos \($0?.access ?? "-") \(($0?.photos ?? []).map(\.id).joined(separator: ","))") } }
    case "camera": watch(.camera, .back)
    case "front": watch(.camera, .front)
    case "mirror": watch(.screen)
    case "unwatch": if let fp = latest.device { host.stopVideo(fp) }
    case "keyframe": if let fp = latest.device { host.requestKeyframe(fp) }
    case "stop": if let id = files.newest { host.cancelTransfer(id) }
    case "again": if let id = files.newest { host.retryTransfer(id) }
    case "pause", "resume": host.setClipboardPaused(line == "pause")
    case "pair": host.beginPairing()
    case "confirm": host.confirmPairing()
    case "cancel": host.cancelPairing()
    case "unpair": if let fp = latest.device { host.unpair(fp) }
    case "echo": if let fp = latest.device { host.echo(fp) { print("echo \($0 == nil ? "timeout" : "ok")") } }
    case "sleep": host.sleep(); print("slept")
    case "wake": host.wake()
    case "log": print("log \(log.export(about: []).replacingOccurrences(of: "\n", with: "|"))")
    case "bye": host.quit(); exit(0)
    case "quit": exit(0)
    default: print("unknown \(line)")
    }
}
