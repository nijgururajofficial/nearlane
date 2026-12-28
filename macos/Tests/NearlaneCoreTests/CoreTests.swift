import Foundation
import Network
import Testing
import VideoToolbox
@testable import NearlaneCamera
@testable import NearlaneCore

private let protocolDirectory = URL(filePath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
    .deletingLastPathComponent().deletingLastPathComponent().appending(path: "protocol")

private func json(_ file: String) throws -> [String: Any] {
    let data = try Data(contentsOf: protocolDirectory.appending(path: file))
    return try #require(JSONSerialization.jsonObject(with: data) as? [String: Any])
}

private func roundTrip<P: MessagePayload>(_: P.Type, _ message: IncomingMessage) throws -> Data {
    let type = try #require(message.type)
    return try JSONEncoder().encode(Envelope(v: message.version, id: message.id, type: type,
                                             re: message.re, payload: message.payload(P.self)))
}

@Test func catalogueMatchesSwiftTypes() throws {
    let catalogue = try json("messages.json")
    #expect(catalogue["protocolVersion"] as? Int == NearlaneProtocol.version)
    let messages = try #require(catalogue["messages"] as? [[String: Any]])
    #expect(Set(messages.compactMap { $0["type"] as? String }) == Set(MessageType.allCases.map(\.rawValue)))
    for entry in messages {
        let name = try #require(entry["type"] as? String)
        let example = try #require(entry["example"])
        var object: [String: Any] = ["v": 1, "id": "m1", "type": name, "payload": example]
        if entry["reply"] as? Bool == true { object["re"] = "m0" }
        let message = try IncomingMessage(json: JSONSerialization.data(withJSONObject: object))
        let type = try #require(message.type)
        #expect(entry["status"] as? String == "implemented", "\(name)")
        let encoded = try JSONSerialization.jsonObject(with: roundTrip(type.payloadType, message)) as? NSDictionary
        #expect(encoded == object as NSDictionary, "\(name)")
    }
}

@Test func unknownTypeStillDecodes() throws {
    let message = try IncomingMessage(json: Data(#"{"v":1,"id":"x","type":"future.thing","payload":{"a":1}}"#.utf8))
    #expect(message.type == nil && message.rawType == "future.thing")
}

@Test func pairingVectors() throws {
    let v = try json("pairing-vectors.json")
    func bytes(_ key: String) throws -> Data {
        let text = try #require(v[key] as? String)
        return try #require(Data(base64URL: text))
    }
    let mac = try #require(Fingerprint(bytes("macFingerprint")))
    let phone = try #require(Fingerprint(bytes("phoneFingerprint")))
    let secrets = PairingSecrets(secret: try bytes("secret"), mac: mac, phone: phone)
    let phoneNonce = try bytes("phoneNonce"), macNonce = try bytes("macNonce")
    #expect(try secrets.phoneProof(phoneNonce: phoneNonce) == bytes("phoneProof"))
    #expect(try secrets.verifyPhoneProof(bytes("phoneProof"), phoneNonce: phoneNonce))
    #expect(try !secrets.verifyPhoneProof(bytes("macProof"), phoneNonce: phoneNonce))
    #expect(try secrets.macProof(phoneNonce: phoneNonce, macNonce: macNonce) == bytes("macProof"))
    #expect(secrets.code(phoneNonce: phoneNonce, macNonce: macNonce) == v["code"] as? String)
    let name = try #require(v["qrName"] as? String), hosts = try #require(v["qrHosts"] as? [String])
    let payload = PairingPayload(fingerprint: mac, secret: try bytes("secret"), name: name, hosts: hosts, port: 52345)
    #expect(payload.url == v["qr"] as? String)
}

@Test func framesSurviveArbitraryChunks() throws {
    let bodies = [Data(), Data("a".utf8), Data(repeating: 7, count: 70_000)]
    let stream = bodies.reduce(Data()) { $0 + FrameCodec.encode(.json, $1) }
    for size in [1000, 4096, 65_536] {
        var decoder = FrameDecoder(), out: [Data] = [], rest = stream
        while !rest.isEmpty {
            decoder.append(rest.prefix(size)); rest = Data(rest.dropFirst(size))
            while let frame = try decoder.next() { out.append(frame.body) }
        }
        #expect(out == bodies)
    }
}

/// Anyone on the network can send these before pairing. Decoding must not get slower the more of them wait.
@Test func manySmallFramesAreQuick() throws {
    var decoder = FrameDecoder()
    decoder.append((0..<200_000).reduce(into: Data()) { all, _ in all.append(contentsOf: [0, 0, 0, 1, 1]) })
    let start = ContinuousClock.now
    var count = 0
    while try decoder.next() != nil { count += 1 }
    #expect(count == 200_000)
    #expect(ContinuousClock.now - start < .seconds(5))
}

@Test func framesHaveALimitBeforeASession() throws {
    var decoder = FrameDecoder()
    decoder.maxLength = 10
    decoder.append(Data([0, 0, 0, 11, 1]))
    #expect(throws: FrameError.self) { try decoder.next() }
}

@Test func badFramesAreRejected() {
    var tooLong = FrameDecoder(); tooLong.append(Data([0xff, 0xff, 0xff, 0xff, 1]))
    #expect(throws: FrameError.self) { try tooLong.next() }
    var zero = FrameDecoder(); zero.append(Data([0, 0, 0, 0, 1]))
    #expect(throws: FrameError.badLength(0)) { try zero.next() }
    var kind = FrameDecoder(); kind.append(Data([0, 0, 0, 1, 9]))
    #expect(throws: FrameError.unknownKind(9)) { try kind.next() }
}

@Test func trustSurvivesReloadAndRemoval() throws {
    let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: directory) }
    let first = try TrustStore(storage: FileStorage(directory: directory))
    let fp = try #require(Fingerprint(Data(repeating: 3, count: 32)))
    try first.save(TrustedDevice(fingerprint: fp, name: "Pixel", pairedAt: .now, lastSeen: .now))
    let second = try TrustStore(storage: FileStorage(directory: directory))
    #expect(second.identity.fingerprint == first.identity.fingerprint)
    #expect(second.device(fp)?.name == "Pixel")
    try second.remove(fp)
    #expect(try TrustStore(storage: FileStorage(directory: directory)).devices.isEmpty)
}

@Test func certificateFingerprintMatchesKey() throws {
    let identity = try DeviceIdentity(rawPrivateKey: DeviceIdentity.generateKey())
    var certificate: SecCertificate?
    #expect(SecIdentityCopyCertificate(identity.secIdentity, &certificate) == errSecSuccess)
    let leaf = try #require(certificate)
    #expect(DeviceIdentity.fingerprint(of: leaf) == identity.fingerprint)
}

private func posted(_ key: String, _ text: String, at date: Date, silent: Bool = false) -> NotificationPosted {
    NotificationPosted(key: key, app: "Chat", packageName: "com.chat", title: "Alice", text: text,
                       postedAt: Int64(date.timeIntervalSince1970 * 1000), silent: silent, icon: nil, actions: [])
}

@Test func notificationLogDecidesWhatToShow() throws {
    let phone = try #require(Fingerprint(Data(repeating: 1, count: 32)))
    let now = Date()
    var log = NotificationLog()
    #expect(log.receive(posted("a", "one", at: now), from: phone, now: now) == .alert)
    #expect(log.receive(posted("a", "one", at: now), from: phone, now: now) == .none)
    let first = log.entries.map(\.id)
    #expect(log.receive(posted("a", "two", at: now), from: phone, now: now) == .alert)
    // An app that rewrites its notification leaves no copy behind.
    #expect(log.entries.map(\.id) == first && log.entries.map(\.posted.text) == ["two"])
    #expect(log.receive(posted("b", "x", at: now, silent: true), from: phone, now: now) == .quiet)
    #expect(log.receive(posted("c", "old", at: now - 600), from: phone, now: now) == .historyOnly)
    #expect(log.entries.last?.posted.key == "c")
    #expect(Set(log.sync(active: ["a"], on: phone)) == ["b", "c"])
    #expect(log.current("b", on: phone) == nil && log.current("a", on: phone)?.posted.text == "two")
    // After a reconnect the phone sends what is showing again. That must not alert twice.
    _ = log.sync(active: [], on: phone)
    #expect(log.receive(posted("a", "two", at: now), from: phone, now: now) == .none)
    #expect(log.current("a", on: phone) != nil)
    for i in 0..<300 { _ = log.receive(posted("n\(i)", "x", at: now), from: phone, now: now) }
    #expect(log.entries.count == NotificationLog.limit)
}

@Test func theSameNotificationTwiceAlertsOnce() throws {
    let phone = try #require(Fingerprint(Data(repeating: 1, count: 32)))
    let now = Date()
    var log = NotificationLog()
    #expect(log.receive(posted("a", "hi", at: now), from: phone, now: now) == .alert)
    #expect(log.receive(posted("b", "hi", at: now + 2), from: phone, now: now + 2) == .historyOnly)
    #expect(log.receive(posted("c", "something else", at: now + 2), from: phone, now: now + 2) == .alert)
    // Someone who says the same thing later means it.
    #expect(log.receive(posted("d", "hi", at: now + 60), from: phone, now: now + 60) == .alert)
}

@Test func longNotificationsAreCutShort() {
    let text = NotificationText(posted("k", String(repeating: "word ", count: 10_000), at: .now), hidden: false)
    #expect(text.body.count <= 300 && text.body.hasSuffix("…"))
    #expect(NotificationText(posted("k", "short", at: .now), hidden: false).body == "short")
}

@Test func notificationsAreGroupedWithoutRepeats() throws {
    let phone = try #require(Fingerprint(Data(repeating: 1, count: 32)))
    let now = Date()
    let reply = [NotificationActionInfo(id: "0", title: "Reply", reply: true)]
    var log = NotificationLog()
    func chat(_ key: String, _ title: String, _ text: String) {
        var n = posted(key, text, at: now); n.title = title; n.actions = reply
        _ = log.receive(n, from: phone, now: now)
    }
    func app(_ key: String, _ title: String, _ text: String) {
        var n = posted(key, text, at: now); n.title = title; n.packageName = "news"
        _ = log.receive(n, from: phone, now: now)
    }
    chat("alice", "Alice", "hi")
    chat("alice", "Alice (2 messages)", "are you there?")
    chat("bob", "Bob", "lunch?")
    // The second includes the first, as when an app shows several lines.
    chat("team", "Team", "one"); chat("team", "Team", "one\ntwo")
    app("n1", "Story", "text"); app("n2", "Other", "text"); app("n3", "Other", "text")
    var groups = NotificationGroup.groups(log.entries)
    #expect(groups.map(\.person) == [nil, "Team", "Bob", "Alice"])
    #expect(groups.map(\.entries.count) == [2, 1, 1, 2] && groups.map(\.activeCount) == [2, 1, 1, 1])
    #expect(groups.last?.entries.map(\.posted.text) == ["are you there?", "hi"])
    let shown = try #require(groups.first?.lead)
    #expect(log.alike(shown).count == 2)
    // Gone from the phone, then posted again with the same words: one entry, not two.
    log.end("n1", on: phone)
    app("n9", "Story", "text")
    #expect(log.entries.filter { $0.posted.title == "Story" }.count == 1)
    _ = log.sync(active: ["bob"], on: phone)
    groups = NotificationGroup.groups(log.entries)
    #expect(groups.first?.person == "Bob" && groups.filter(\.isActive).count == 1)
    var dumped = "\(groups)"
    dump(groups, to: &dumped)
    #expect(!dumped.contains("Alice"))
}

@Test func notificationContentStaysOutOfStrings() {
    let n = posted("k", "SECRET-BODY", at: .now)
    let action = NotificationAction(key: "k", action: "0", text: "SECRET-REPLY")
    var dumped = ""
    dump([n], to: &dumped); dump(action, to: &dumped)
    dumped += "\(n) \(action) \(Optional(n) as Any) \(String(reflecting: n)) \(String(reflecting: action))"
    #expect(!dumped.contains("SECRET") && !dumped.contains("Alice"))
    let hidden = NotificationText(n, hidden: true)
    #expect(hidden == NotificationText(n, hidden: true) && hidden.title == "Chat")
    #expect(!(hidden.title + hidden.subtitle + hidden.body).contains("SECRET"))
    #expect(NotificationText(n, hidden: false).body == "SECRET-BODY")
}

@Test func clipboardDoesNotLoop() throws {
    var mac = ClipboardGate(origin: try #require(Fingerprint(Data(repeating: 1, count: 32))))
    var phone = ClipboardGate(origin: try #require(Fingerprint(Data(repeating: 2, count: 32))))
    let first = mac.outgoing("hello")
    let push = try #require(first)
    #expect(phone.incoming(push) == "hello")
    // Applying it changes the phone's clipboard. That must not come back, and neither must an echo.
    #expect(phone.outgoing("hello") == nil)
    #expect(mac.incoming(push) == nil && phone.incoming(push) == nil)
    // Copying something else, then the first text again, is a real change.
    let second = phone.outgoing("other")
    let other = try #require(second)
    #expect(phone.outgoing("other") != nil, "It has not arrived yet, so it can be sent again")
    phone.delivered(other)
    #expect(phone.outgoing("other") == nil)
    #expect(mac.incoming(other) == "other")
    var asked = other; asked.asked = true
    #expect(mac.incoming(other) == nil && mac.incoming(asked) == "other")
    let long = String(repeating: "a", count: ClipboardGate.maxBytes + 1)
    #expect(mac.incoming(ClipboardPush(text: long, origin: "x", hash: ClipboardGate.hash(long))) == nil)
    #expect(mac.outgoing("other") == nil)
    #expect(mac.outgoing("hello") != nil)
    var damaged = push; damaged.text = "changed"
    #expect(phone.incoming(damaged) == nil)
    #expect(mac.outgoing("") == nil && mac.outgoing(String(repeating: "é", count: 65_537)) == nil)
    #expect(!"\(push) \(ShareText(text: "SECRET"))".contains("hello") && !"\(ShareText(text: "SECRET"))".contains("SECRET"))
}

@Test(arguments: [
    ("https://example.com/a?b=1", "https://example.com/a?b=1"), ("Look (HTTP://example.com/x).", "HTTP://example.com/x"),
    ("see https://en.wikipedia.org/wiki/A_(b) now", "https://en.wikipedia.org/wiki/A_(b)"),
    ("file:///etc/passwd", nil), ("javascript:alert(1)", nil), ("tel:123", nil), ("https://", nil), ("plain text", nil),
] as [(String, String?)]) func onlyWebLinksOpen(text: String, link: String?) {
    #expect(WebLink.first(in: text)?.absoluteString == link)
}

/// Uses the real login Keychain under a throwaway service name, so it only runs when asked.
@Test(.enabled(if: ProcessInfo.processInfo.environment["NEARLANE_KEYCHAIN_TEST"] != nil))
func keychainKeepsIdentityAndTrust() throws {
    let service = "app.nearlane.test.\(UUID().uuidString)"
    defer {
        for account in ["identity", "trusted-devices"] {
            SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: service,
                           kSecAttrAccount: account] as CFDictionary)
        }
    }
    let first = try TrustStore(storage: KeychainStorage(service: service))
    let fp = try #require(Fingerprint(Data(repeating: 9, count: 32)))
    try first.save(TrustedDevice(fingerprint: fp, name: "Pixel", pairedAt: .now, lastSeen: .now))
    let second = try TrustStore(storage: KeychainStorage(service: service))
    #expect(second.identity.fingerprint == first.identity.fingerprint)
    #expect(second.device(fp) != nil)
    try second.remove(fp)
    #expect(try TrustStore(storage: KeychainStorage(service: service)).devices.isEmpty)
}

@Test func fileNamesAreMadeSafe() {
    let cases = [
        "report.pdf": "report.pdf", "../../etc/passwd": "passwd", "/abs/x.txt": "x.txt", "C:\\dir\\y.txt": "y.txt", "": "File", "..": "File",
        ".bashrc": "bashrc", "a\u{0}b\n.txt": "ab.txt", "a:b.txt": "ab.txt", "photo\u{202E}gpj.app": "photogpj.app", "名前.png": "名前.png",
    ]
    for (raw, safe) in cases { #expect(FileNames.safe(raw) == safe, "\(raw)") }
    let long = FileNames.safe(String(repeating: "é", count: 300) + ".jpeg")
    #expect(long.utf8.count <= 200 && long.hasSuffix(".jpeg"))
}

@Test func existingFilesAreNeverReplaced() throws {
    let folder = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: folder) }
    try Data("mine".utf8).write(to: folder.appending(path: "a.txt"))
    try FileManager.default.createDirectory(at: folder.appending(path: "a 2.txt"), withIntermediateDirectories: true)
    #expect(try FileNames.claim("a.txt", in: folder).lastPathComponent == "a 3.txt")
    #expect(try FileNames.claim("noext", in: folder).lastPathComponent == "noext")
    #expect(try FileNames.claim("noext", in: folder).lastPathComponent == "noext 2")
    #expect(try Data(contentsOf: folder.appending(path: "a.txt")) == Data("mine".utf8))
}

@Test func fileChunkLayoutMatchesTheProtocol() throws {
    let id = try #require(UUID(uuidString: "0f8fad5b-d9cb-469f-a165-70867728950e"))
    let body = FileChunk(id: id, offset: 0x0102030405, data: Data([9, 8])).body
    #expect(body == Data([0x0f, 0x8f, 0xad, 0x5b, 0xd9, 0xcb, 0x46, 0x9f, 0xa1, 0x65, 0x70, 0x86, 0x77, 0x28, 0x95, 0x0e, 0, 0, 0, 1, 2, 3, 4, 5, 9, 8]))
    let back = try #require(FileChunk(body))
    #expect(back.id == id && back.offset == 0x0102030405 && Data(back.data) == Data([9, 8]))
    #expect(FileChunk(body.prefix(24)) == nil)
    #expect(FileChunk(Data(repeating: 0xff, count: 40)) == nil)
}

// MARK: Camera and screen

private func part(_ flags: UInt8, _ number: UInt8, _ data: Data) -> Data { Data([flags, 1, 0, 0, 0, number]) + data }

@Test func videoPartsAreJoined() throws {
    var assembler = VideoAssembler()
    #expect(try assembler.add(part(3, 7, Data([1, 2]))) == nil)
    #expect(try assembler.add(part(1, 7, Data([3]))) == VideoFrame(number: 7, keyframe: true, turns: 1, data: Data([1, 2, 3])))
    #expect(try assembler.add(part(0, 8, Data([4])))?.keyframe == false)
    #expect(try assembler.add(part(2, 9, Data([5]))) == nil)
    #expect(throws: VideoAssembler.Failure.self) { try assembler.add(part(0, 10, Data([6]))) }
    #expect(throws: VideoAssembler.Failure.self) { try assembler.add(Data([1, 0, 0])) }
}

@Test func h264IsSplitAtStartCodes() {
    let stream = Data([0, 0, 0, 1, 0x67, 1, 0, 0, 1, 0x68, 2, 0, 0, 0, 1, 0x65, 0, 0, 3, 1])
    #expect(H264Reader.units(stream) == [Data([0x67, 1]), Data([0x68, 2]), Data([0x65, 0, 0, 3, 1])])
    // A slice of a larger buffer does not start at index 0.
    #expect(H264Reader.units((Data([9, 9]) + stream).dropFirst(2)).count == 3)
    #expect(H264Reader.units(Data([1, 2, 3])).isEmpty && H264Reader.units(Data([0, 0, 1])).isEmpty)
}

/// Compresses with macOS's encoder, repackages as the phone does, and checks that it decodes again.
@Test func h264FromThePhoneDecodes() throws {
    var made: CVPixelBuffer?
    CVPixelBufferCreate(nil, 640, 360, kCVPixelFormatType_32BGRA, [kCVPixelBufferIOSurfacePropertiesKey: [:]] as CFDictionary, &made)
    let source = try #require(made)
    CVPixelBufferLockBaseAddress(source, [])
    memset(CVPixelBufferGetBaseAddress(source), 200, CVPixelBufferGetDataSize(source))
    CVPixelBufferUnlockBaseAddress(source, [])
    var encoder: VTCompressionSession?
    VTCompressionSessionCreate(allocator: nil, width: 640, height: 360, codecType: kCMVideoCodecType_H264, encoderSpecification: nil,
                               imageBufferAttributes: nil, compressedDataAllocator: nil, outputCallback: nil, refcon: nil, compressionSessionOut: &encoder)
    let session = try #require(encoder)
    nonisolated(unsafe) var compressed: CMSampleBuffer?
    VTCompressionSessionEncodeFrame(session, imageBuffer: source, presentationTimeStamp: .zero, duration: .invalid, frameProperties: nil, infoFlagsOut: nil) { compressed = $2 }
    VTCompressionSessionCompleteFrames(session, untilPresentationTimeStamp: .invalid)
    let sample = try #require(compressed)

    let code = Data([0, 0, 0, 1])
    var stream = Data()
    let description = try #require(CMSampleBufferGetFormatDescription(sample))
    for index in 0..<2 {
        var set: UnsafePointer<UInt8>?, size = 0
        CMVideoFormatDescriptionGetH264ParameterSetAtIndex(description, parameterSetIndex: index, parameterSetPointerOut: &set, parameterSetSizeOut: &size,
                                                           parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil)
        stream += code + Data(bytes: try #require(set), count: size)
    }
    var units = try #require(try CMSampleBufferGetDataBuffer(sample)?.dataBytes())
    while units.count > 4 {
        let length = units.prefix(4).reduce(0) { $0 << 8 | Int($1) }
        stream += code + units.dropFirst(4).prefix(length)
        units = Data(units.dropFirst(4 + length))
    }

    var reader = H264Reader()
    let early = reader.sample(VideoFrame(number: 1, keyframe: false, turns: 0, data: code + Data([0x41, 1, 2])))
    #expect(early == nil)
    let decodable = reader.sample(VideoFrame(number: 2, keyframe: true, turns: 0, data: stream))
    let ready = try #require(decodable)
    #expect(reader.size == CGSize(width: 640, height: 360))
    var decoder: VTDecompressionSession?
    VTDecompressionSessionCreate(allocator: nil, formatDescription: try #require(CMSampleBufferGetFormatDescription(ready)), decoderSpecification: nil,
                                 imageBufferAttributes: nil, outputCallback: nil, decompressionSessionOut: &decoder)
    nonisolated(unsafe) var width = 0
    let decoding = try #require(decoder)
    VTDecompressionSessionDecodeFrame(decoding, sampleBuffer: ready, flags: [], infoFlagsOut: nil) { _, _, image, _, _ in
        width = image.map(CVPixelBufferGetWidth) ?? -1
    }
    VTDecompressionSessionWaitForAsynchronousFrames(decoding)
    #expect(width == 640)

    // The same picture on its way to the webcam: decoded, and light gray in the middle as it was made.
    let composed = PictureComposer().compose(ready, turns: 0), webcam = try #require(composed)
    CVPixelBufferLockBaseAddress(webcam, .readOnly)
    defer { CVPixelBufferUnlockBaseAddress(webcam, .readOnly) }
    let middle = CVPixelBufferGetBaseAddress(webcam)!.assumingMemoryBound(to: UInt8.self)[540 * CVPixelBufferGetBytesPerRow(webcam) + 960 * 4]
    #expect(abs(Int(middle) - 200) < 12, "\(middle)")
}

@Test func onlyPrivateNetworksAreNearby() throws {
    func nearby(_ host: String) -> Bool { LocalAddresses.isNearby(.hostPort(host: NWEndpoint.Host(host), port: 1)) }
    for host in ["192.168.1.2", "10.1.2.3", "172.16.0.1", "172.31.255.1", "169.254.3.4", "127.0.0.1", "::1", "fe80::1", "fd00::1", "::ffff:192.168.1.2"] { #expect(nearby(host), "\(host)") }
    for host in ["8.8.8.8", "172.32.0.1", "192.169.0.1", "100.64.0.1", "2001:db8::1", "::ffff:8.8.8.8", "example.com"] { #expect(!nearby(host), "\(host)") }
}

@Test func slowDecodersSkipToTheNextKeyframe() {
    let gate = FrameGate(limit: 2)
    #expect(gate.enter(keyframe: true) && gate.enter(keyframe: false))
    #expect(!gate.enter(keyframe: false))
    gate.leave(); gate.leave()
    #expect(!gate.enter(keyframe: false), "Can't be drawn without the one that was dropped")
    #expect(gate.enter(keyframe: true) && gate.enter(keyframe: false))
}

@Test func limitsAllowMoreLater() {
    var limit = RateLimit(count: 2, per: 10)
    #expect(limit.allow(at: 0) && limit.allow(at: 1) && !limit.allow(at: 9) && limit.allow(at: 10) && !limit.allow(at: 10.5))
}

@Test func secretsAndNamesStayOutOfStrings() throws {
    let payload = PairingPayload(fingerprint: try #require(Fingerprint(Data(repeating: 1, count: 32))), secret: Data("SECRET-SECRET-16".utf8), name: "SECRET", hosts: ["10.0.0.1"], port: 1)
    var snapshot = HostSnapshot()
    snapshot.pairing = .showingQR(payload, expires: .now)
    let offer = FileOffer(transferId: "x", name: "SECRET.pdf", size: 1, mimeType: "x/y")
    var dumped = ""
    dump(snapshot, to: &dumped); dump(offer, to: &dumped); dump(VideoType(text: "SECRET"), to: &dumped); dump(PairProof(nonce: "SECRET", proof: "SECRET"), to: &dumped)
    dumped += "\(snapshot) \(String(reflecting: snapshot)) \(payload) \(offer) \(String(reflecting: offer))"
    #expect(!dumped.contains("SECRET") && !dumped.contains(payload.secret.base64URL))
}
