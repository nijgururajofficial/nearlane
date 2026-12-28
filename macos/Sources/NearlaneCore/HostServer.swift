import CryptoKit
import Foundation
import Network

public struct HostSnapshot: Equatable, Sendable {
    public enum Listening: Equatable, Sendable {
        case starting, ready(port: UInt16), failed(String)
        /// macOS is not letting the app use the local network.
        case notAllowed
        /// The Mac is asleep, or about to be.
        case asleep
    }
    public enum Pairing: Equatable, Sendable {
        case idle
        case showingQR(PairingPayload, expires: Date)
        case verifying(code: String, deviceName: String, confirmedHere: Bool)
        case succeeded(deviceName: String)
        case failed(String)
    }
    public struct Device: Equatable, Identifiable, Sendable {
        public var trusted: TrustedDevice
        public var connectedSince: Date?
        /// The phone called and was turned away because one of the two apps is too old.
        public var outdated: Outdated?
        public var id: Fingerprint { trusted.fingerprint }
    }
    public enum Outdated: Equatable, Sendable { case phone, mac }
    public var listening = Listening.starting
    /// False without a Wi-Fi or wired address.
    public var online = true
    public var pairing = Pairing.idle
    public var devices: [Device] = []
    /// A storage problem the user should know about.
    public var problem: String?
    public init() {}
}

/// Advertises over Bonjour, accepts mutually authenticated TLS 1.3 and owns pairing and trust.
/// All state is confined to `queue`.
public final class HostServer: @unchecked Sendable {
    private struct Candidate { let peer: PeerConnection; let fingerprint: Fingerprint; let code: String
        var confirmedHere = false; var confirmedThere = false }
    private struct Offer { let payload: PairingPayload; let expires: Date }

    private static let maxUnpairedConnections = 16
    private let queue = DispatchQueue(label: "app.nearlane.host")
    private let store: TrustStore
    private let name: String
    private let appVersion: String
    private let advertise: Bool

    private var listener: NWListener?
    private let log: EventLog
    private let versions: ClosedRange<Int>
    private let pathMonitor = NWPathMonitor()
    private var addresses: [String] = []
    private var asleep = false
    private var outdated: [Fingerprint: HostSnapshot.Outdated] = [:]
    private var stopped = true
    private var port: UInt16?
    private var peers: [ObjectIdentifier: PeerConnection] = [:]
    private var offer: Offer?
    private var candidate: Candidate?
    private var offerTimer: DispatchWorkItem?
    private struct PendingReply { let peer: ObjectIdentifier; let answers: Set<MessageType>; let done: (IncomingMessage?) -> Void }
    private var pending: [String: PendingReply] = [:]
    private var snapshot = HostSnapshot() { didSet { if snapshot != oldValue { onChange?(snapshot) } } }

    /// Called on a private queue.
    public var onChange: (@Sendable (HostSnapshot) -> Void)?
    /// Clipboard, shared text, status and ringing, in order. Called on the same private queue.
    public var onTool: (@Sendable (ToolEvent) -> Void)?
    /// Pictures from the phone that was asked for them. Called on the same private queue.
    public var onVideoFrame: (@Sendable (Fingerprint, VideoFrame) -> Void)?
    private var clipboardPaused = false
    private var wallpaper: (state: WallpaperState, jpeg: Data)?
    /// Made in `init`, not lazily: the app and the queue both use it at launch and could each have made their own.
    private(set) var files: FileEngine!
    /// Notification traffic from paired phones, in order. Called on the same private queue.
    public var onNotification: (@Sendable (NotificationEvent) -> Void)?

    public init(store: TrustStore, name: String, appVersion: String, advertise: Bool = true, log: EventLog = EventLog(),
                versions: ClosedRange<Int> = NearlaneProtocol.supportedVersions, fileTimeouts: FileTimeouts = FileTimeouts()) {
        self.log = log
        self.versions = versions
        self.store = store
        self.name = String(name.prefix(64))
        self.appVersion = appVersion
        self.advertise = advertise
        files = FileEngine(host: self, queue: queue, timeouts: fileTimeouts)
    }

    public var fingerprint: Fingerprint { store.identity.fingerprint }

    // MARK: Listening

    public func start() {
        queue.async { [self] in
            guard stopped else { return }
            stopped = false
            refreshDevices()
            addresses = LocalAddresses.ipv4()
            snapshot.online = !addresses.isEmpty
            pathMonitor.pathUpdateHandler = { [weak self] _ in self?.networkChanged() }
            pathMonitor.start(queue: queue)
            listen(on: store.port)
        }
    }

    /// Announces the Mac again when its address changes. Phones only look again when something new is announced.
    private func networkChanged() {
        let now = LocalAddresses.ipv4()
        guard now != addresses else { return }
        addresses = now
        log.add("network_changed", .flag("online", !now.isEmpty))
        snapshot.online = !now.isEmpty
        if case .showingQR = snapshot.pairing { endPairing(.failed("This Mac's network changed. Show a new code.")) }
        guard !stopped, !asleep else { return }
        relisten()
    }

    private func relisten() {
        listener?.cancel()
        listener = nil
        // Lets the old announcement be withdrawn first.
        queue.asyncAfter(deadline: .now() + 0.3) { [weak self] in
            guard let self, self.listener == nil else { return }
            self.listen(on: self.store.port)
        }
    }

    /// Call when the Mac is about to sleep. Returns once connected phones have been told, or after half a second.
    public func sleep() { leave(.sleep) }

    /// Call when the Mac wakes. Connections from before would only look alive.
    public func wake() {
        queue.async { [self] in
            guard asleep, !stopped else { return }
            asleep = false
            log.add("mac_woke")
            addresses = LocalAddresses.ipv4()
            snapshot.online = !addresses.isEmpty
            snapshot.listening = .starting
            peers.values.forEach { $0.close("mac_slept") }
            relisten()
        }
    }

    /// Call when the app quits. Same as `sleep`, for good.
    public func quit() { leave(.quit) }

    private func leave(_ reason: Bye.Reason) {
        let told = DispatchGroup()
        queue.sync { [self] in
            log.add("leaving", .code("why", reason == .sleep ? "sleep" : "quit"))
            asleep = true
            snapshot.listening = .asleep
            listener?.cancel()
            listener = nil
            if snapshot.pairing != .idle { dropCandidate(); endPairing(.idle) }
            if reason == .quit { files.quit() }
            for peer in peers.values where peer.phase == .session {
                told.enter()
                let previous = peer.onClose
                peer.onClose = { previous?(); told.leave() }
                peer.finish(.bye, Bye(reason: reason))
            }
            refreshDevices()
        }
        _ = told.wait(timeout: .now() + 0.5)
    }

    public func stop() {
        queue.async { [self] in
            stopped = true
            pathMonitor.cancel()
            listener?.cancel()
            listener = nil
            peers.values.forEach { $0.close() }
        }
    }

    private func parameters() -> NWParameters {
        let tls = NWProtocolTLS.Options()
        let sec = tls.securityProtocolOptions
        sec_protocol_options_set_min_tls_protocol_version(sec, .TLSv13)
        sec_protocol_options_set_max_tls_protocol_version(sec, .TLSv13)
        sec_protocol_options_add_tls_application_protocol(sec, NearlaneProtocol.alpn)
        sec_protocol_options_set_tls_tickets_enabled(sec, false)
        sec_protocol_options_set_tls_resumption_enabled(sec, false)
        sec_protocol_options_set_local_identity(sec, sec_identity_create(store.identity.secIdentity)!)
        sec_protocol_options_set_peer_authentication_required(sec, true)
        // TLS proves the phone holds its key. Whether that key is trusted is decided after `hello`, so an
        // unpaired phone can be told `not_paired` instead of seeing an unexplained handshake failure.
        sec_protocol_options_set_verify_block(sec, { _, trust, done in
            let chain = SecTrustCopyCertificateChain(sec_trust_copy_ref(trust).takeRetainedValue()) as? [SecCertificate]
            done(chain?.first.flatMap(DeviceIdentity.fingerprint(of:)) != nil)
        }, queue)
        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true
        let params = NWParameters(tls: tls, tcp: tcp)
        params.allowLocalEndpointReuse = true
        return params
    }

    private func listen(on preferred: UInt16?) {
        guard !stopped, !asleep else { return }
        do {
            let endpointPort = preferred.flatMap(NWEndpoint.Port.init(rawValue:)) ?? .any
            let listener = try NWListener(using: parameters(), on: endpointPort)
            if advertise {
                let tag = fingerprint.serviceTag
                listener.service = NWListener.Service(
                    name: "Nearlane-\(tag)", type: NearlaneProtocol.bonjourType,
                    txtRecord: NWTXTRecord(["v": "\(NearlaneProtocol.version)", "id": tag]))
            }
            listener.newConnectionHandler = { [weak self] in self?.accept($0) }
            listener.stateUpdateHandler = { [weak self, weak listener] state in
                guard let self, let listener, self.listener === listener else { return }
                switch state {
                case .ready:
                    guard let port = listener.port?.rawValue else { return }
                    self.port = port
                    self.snapshot.listening = .ready(port: port)
                    self.log.add("listening")
                    self.attempt { try self.store.setPort(port) }
                case .waiting(let error), .failed(let error):
                    self.retryListening(after: error, triedPreferred: preferred != nil)
                default: break
                }
            }
            self.listener = listener
            listener.start(queue: queue)
        } catch {
            retryListening(after: error, triedPreferred: preferred != nil)
        }
    }

    private func retryListening(after error: Error, triedPreferred: Bool) {
        listener?.cancel()
        listener = nil
        port = nil
        let denied: Bool
        if case .dns(let code)? = error as? NWError { denied = code == -65_570 } else { denied = false }
        let next = denied ? HostSnapshot.Listening.notAllowed : .failed(error.localizedDescription)
        if snapshot.listening != next { log.add("not_listening", .flag("denied", denied), .count("code", (error as NSError).code)) }
        snapshot.listening = next
        // Falling back to any port is safe: phones find the new one through Bonjour.
        queue.asyncAfter(deadline: .now() + (triedPreferred ? 0.2 : 3)) { [weak self] in
            guard let self, self.listener == nil else { return }
            self.listen(on: triedPreferred ? nil : self.store.port)
        }
    }

    // MARK: Connections

    private func accept(_ connection: NWConnection) {
        // The listener is on every interface, so a router or VPN could let someone in from elsewhere.
        guard LocalAddresses.isNearby(connection.endpoint),
              peers.values.filter({ $0.phase != .session }).count < Self.maxUnpairedConnections
        else { return connection.cancel() }
        let peer = PeerConnection(connection: connection, queue: queue)
        let key = ObjectIdentifier(peer)
        peers[key] = peer
        peer.onMessage = { [weak self, weak peer] message in
            guard let self, let peer else { return }
            do { try self.handle(message, from: peer) } catch { peer.close() }
        }
        peer.onChunk = { [weak self, weak peer] in if let fp = peer?.fingerprint { self?.files.receive($0, from: fp) } }
        peer.onVideo = { [weak self, weak peer] in if let peer { self?.receiveVideo($0, from: peer) } }
        peer.onClose = { [weak self] in
            guard let self, let peer = self.peers.removeValue(forKey: key) else { return }
            // First, so the answers given up on below don't count as failures of their own.
            if let fp = peer.fingerprint, self.session(fp) == nil { self.files.disconnected(fp, comesBack: self.store.device(fp) != nil) }
            for (id, reply) in self.pending where reply.peer == key {
                self.pending[id] = nil
                reply.done(nil)
            }
            if self.candidate?.peer === peer { self.endPairing(.failed("The phone disconnected before pairing finished.")) }
            if peer.wasSession {
                self.log.add("disconnected", .code("why", peer.ending), .count("lasted_seconds", Int(Date().timeIntervalSince(peer.connectedAt))))
            }
            self.refreshDevices()
        }
        peer.start()
    }

    private func refreshDevices() {
        let sessions = peers.values.filter { $0.phase == .session }
        snapshot.devices = store.devices.sorted { $0.pairedAt < $1.pairedAt }.map { device in
            .init(trusted: device,
                  connectedSince: sessions.first { $0.fingerprint == device.fingerprint }?.connectedAt,
                  outdated: outdated[device.fingerprint])
        }
    }

    private func fail(_ peer: PeerConnection, _ code: String, _ text: String, re: String?) {
        peer.finish(.error, ErrorPayload(code: code, message: text), re: re)
    }

    private func handle(_ message: IncomingMessage, from peer: PeerConnection) throws {
        guard let fp = peer.fingerprint else { return peer.close() }
        guard peer.phase == .awaitingHello || message.version == peer.version else { return peer.close("bad_message") }
        switch (peer.phase, message.type) {
        case (.awaitingHello, .hello):
            try handleHello(message, from: peer, fp)

        case (.readyToPair, .pairRequest):
            try handlePairRequest(message, from: peer, fp)
        case (.pairing, .pairConfirm):
            guard candidate?.peer === peer else { return peer.close() }
            candidate?.confirmedThere = true
            completePairingIfConfirmed()
        case (.pairing, .pairReject):
            guard candidate?.peer === peer else { return peer.close() }
            endPairing(.failed("Pairing was cancelled on the phone."))
            peer.close()

        case (.session, .ping):
            peer.send(.pong, EmptyPayload(), re: message.id)
        case (.session, .echo):
            peer.send(.echoReply, try message.payload(Echo.self), re: message.id)
        case (.session, .echoReply), (.session, .notificationResult), (.session, .iconData),
             (.session, .clipboardResult), (.session, .shareAck), (.session, .wallpaperData),
             (.session, .fileAccept), (.session, .fileReject), (.session, .fileResult),
             (.session, .photosListResult), (.session, .photosImageData), (.session, .appsListResult):
            resolve(message, from: peer)
        case (.session, .clipboardPush):
            let push = try message.payload(ClipboardPush.self)
            // Phones only pass on what was copied on them, so the origin has to be the key they connected with.
            guard ClipboardGate.fits(push.text), push.origin == fp.description, peer.clips.allow() else {
                peer.send(.clipboardResult, ClipboardResult(status: "refused"), re: message.id)
                return
            }
            peer.send(.clipboardResult, ClipboardResult(status: clipboardPaused ? "paused" : "done"), re: message.id)
            if !clipboardPaused { onTool?(.clipboard(fp, push)) }
        case (.session, .shareText):
            let text = try message.payload(ShareText.self).text
            guard ClipboardGate.fits(text) else {
                peer.send(.error, ErrorPayload(code: ErrorCode.badRequest, message: "That text is too long."), re: message.id)
                return
            }
            onTool?(.shared(fp, text: text))
            peer.send(.shareAck, EmptyPayload(), re: message.id)
        case (.session, .deviceStatus):
            let status = try message.payload(DeviceStatus.self)
            if let idle = status.idle, idle != peer.relaxed {
                peer.relaxed = idle
                peer.startPinging(relaxed: idle)
            }
            onTool?(.status(fp, status))
        case (.session, .soundState):
            onTool?(.sound(fp, try message.payload()))
            resolve(message, from: peer)
        case (.session, .ringState):
            onTool?(.ringing(fp, try message.payload(RingState.self).ringing))
            resolve(message, from: peer)
        case (.session, .wallpaperState):
            onTool?(.wallpaper(fp, try message.payload()))
        case (.session, .wallpaperGet):
            let hash = try message.payload(WallpaperGet.self).hash
            let jpeg = wallpaper.flatMap { $0.state.hash == hash ? $0.jpeg : nil } ?? Data()
            peer.send(.wallpaperData, WallpaperData(hash: hash, jpeg: jpeg.base64URL), re: message.id)
        case (.session, .fileOffer), (.session, .fileComplete), (.session, .fileCancel), (.session, .fileRetry):
            try files.handle(message, from: fp)
        case (.session, .videoOffer):
            onTool?(.videoOffered(fp, try message.payload(VideoOffer.self).source))
        case (.session, .videoState):
            let state = try message.payload(VideoState.self)
            if state.state == .ended { peer.video = nil }
            // An answer goes to whoever asked.
            if message.re != nil { resolve(message, from: peer) } else { onTool?(.video(fp, state)) }
        case (.session, .photosChanged):
            onTool?(.photosChanged(fp))
        case (.session, .notificationState):
            onNotification?(.state(fp, try message.payload()))
        case (.session, .notificationPosted):
            onNotification?(.posted(fp, try message.payload()))
        case (.session, .notificationRemoved):
            onNotification?(.removed(fp, key: try message.payload(NotificationKey.self).key))
        case (.session, .unpair):
            // Acknowledge only once the pin is really gone. Otherwise the phone keeps retrying.
            guard attempt({ try store.remove(fp) }) else { return peer.close() }
            peer.finish(.unpairAck, EmptyPayload(), re: message.id)
            refreshDevices()
        case (.session, .error):
            resolve(message, from: peer)
        case (.session, .pong), (.session, .pairConfirm):
            break
        case (.session, _):
            peer.send(.error, ErrorPayload(code: ErrorCode.unsupportedType,
                                           message: "\(message.rawType) is not supported by this version."),
                      re: message.id)

        case (.closing, _):
            if message.type == .unpairAck { peer.close() }
        default:
            fail(peer, ErrorCode.unexpectedMessage, "Unexpected \(message.rawType).", re: message.id)
        }
    }

    private func handleHello(_ message: IncomingMessage, from peer: PeerConnection, _ fp: Fingerprint) throws {
        let hello = try message.payload(Hello.self)
        let version = min(hello.maxVersion, versions.upperBound)
        guard version >= max(hello.minVersion, versions.lowerBound) else {
            let old = hello.maxVersion < versions.lowerBound
            log.add("version_mismatch", .flag("phone_is_older", old))
            if store.device(fp) != nil {
                outdated[fp] = old ? .phone : .mac
                refreshDevices()
            }
            return peer.finish(.error, ErrorPayload(code: ErrorCode.incompatibleVersion, message: "Update Nearlane on both devices.",
                                                    minVersion: versions.lowerBound, maxVersion: versions.upperBound), re: message.id)
        }
        peer.version = version
        peer.name = Self.cleanName(hello.name)
        switch hello.intent {
        case .pair:
            guard offer != nil else {
                return fail(peer, ErrorCode.pairingUnavailable,
                            "The pairing code expired. Show a new one on the Mac.", re: message.id)
            }
            peer.phase = .readyToPair
        case .session:
            guard store.device(fp) != nil else {
                return fail(peer, ErrorCode.notPaired, "This phone is not paired with this Mac.", re: message.id)
            }
        }
        peer.send(.helloAck, HelloAck(version: version, name: name, platform: "macos", appVersion: appVersion),
                  re: message.id)
        if hello.intent == .session { beginSession(peer, fp) }
    }

    private func beginSession(_ peer: PeerConnection, _ fp: Fingerprint) {
        // A phone that changed networks reconnects before its old socket times out.
        peers.values.filter { $0 !== peer && $0.phase == .session && $0.fingerprint == fp }.forEach { $0.close("replaced") }
        peer.phase = .session
        peer.wasSession = true
        outdated[fp] = nil
        log.add("connected")
        peer.connectedAt = Date()
        peer.startPinging()
        if let wallpaper { peer.send(.wallpaperState, wallpaper.state) }
        files.connected(fp)
        if var device = store.device(fp) {
            device.name = peer.name
            device.lastSeen = Date()
            attempt { try store.save(device) }
        }
        refreshDevices()
    }

    private static func cleanName(_ raw: String) -> String {
        let cleaned = raw.unicodeScalars.filter { !$0.properties.isDefaultIgnorableCodePoint
            && $0.properties.generalCategory != .control }
        let name = String(String.UnicodeScalarView(cleaned)).trimmingCharacters(in: .whitespacesAndNewlines)
        return name.isEmpty ? "Android phone" : String(name.prefix(64))
    }

    @discardableResult
    private func attempt(_ work: () throws -> Void) -> Bool {
        do { try work(); snapshot.problem = nil; return true } catch {
            snapshot.problem = "Could not update trusted devices: \(error.localizedDescription)"
            return false
        }
    }

    // MARK: Pairing

    /// Shows a fresh single-use QR code. Replaces any earlier one.
    public func beginPairing(validFor seconds: TimeInterval = 120) {
        queue.async { [self] in
            dropCandidate()
            guard let port else {
                return endPairing(.failed("Nearlane is not listening on the network yet. Try again in a moment."))
            }
            let hosts = LocalAddresses.ipv4()
            guard !asleep else { return }
            guard !hosts.isEmpty else {
                return endPairing(.failed(LocalAddresses.hasOnlyPublic
                    ? "This network gives your Mac a public internet address. For safety, Nearlane works only on private networks, such as home Wi-Fi."
                    : "Connect this Mac to Wi-Fi, then try again."))
            }
            let payload = PairingPayload(fingerprint: fingerprint, secret: .random(16), name: name, hosts: hosts, port: port)
            let expires = Date().addingTimeInterval(seconds)
            offer = Offer(payload: payload, expires: expires)
            snapshot.pairing = .showingQR(payload, expires: expires)
            schedulePairingTimeout(seconds, "The QR code expired.")
        }
    }

    public func cancelPairing() {
        queue.async { [self] in dropCandidate(); endPairing(.idle) }
    }

    /// The person at the Mac says the codes match.
    public func confirmPairing() {
        queue.async { [self] in
            guard var c = candidate, !c.confirmedHere else { return }
            c.confirmedHere = true
            candidate = c
            snapshot.pairing = .verifying(code: c.code, deviceName: c.peer.name, confirmedHere: true)
            completePairingIfConfirmed()
        }
    }

    private func schedulePairingTimeout(_ seconds: TimeInterval, _ text: String) {
        offerTimer?.cancel()
        let work = DispatchWorkItem { [weak self] in self?.dropCandidate(); self?.endPairing(.failed(text)) }
        offerTimer = work
        queue.asyncAfter(deadline: .now() + seconds, execute: work)
    }

    private func dropCandidate() {
        guard let peer = candidate?.peer else { return }
        candidate = nil
        peer.finish(.pairReject, PairReject(reason: "declined"))
    }

    private func endPairing(_ state: HostSnapshot.Pairing) {
        switch state {
        case .failed: log.add("pairing_failed")
        case .succeeded: log.add("paired")
        default: break
        }
        offerTimer?.cancel()
        offer = nil
        candidate = nil
        snapshot.pairing = state
    }

    private func handlePairRequest(_ message: IncomingMessage, from peer: PeerConnection, _ fp: Fingerprint) throws {
        let request = try message.payload(PairProof.self)
        guard let offer, offer.expires > Date() else {
            return fail(peer, ErrorCode.pairingUnavailable, "The pairing code expired. Show a new one on the Mac.",
                        re: message.id)
        }
        let secrets = PairingSecrets(secret: offer.payload.secret, mac: fingerprint, phone: fp)
        guard let nonce = Data(base64URL: request.nonce), nonce.count == 16,
              let proof = Data(base64URL: request.proof), secrets.verifyPhoneProof(proof, phoneNonce: nonce) else {
            return fail(peer, ErrorCode.badProof, "That pairing code is not valid any more.", re: message.id)
        }
        // First valid proof consumes the secret, so a photographed QR cannot be used by a second phone.
        self.offer = nil
        let macNonce = Data.random(16)
        let code = secrets.code(phoneNonce: nonce, macNonce: macNonce)
        candidate = Candidate(peer: peer, fingerprint: fp, code: code)
        peer.phase = .pairing
        peer.closeAfter(70)
        peer.send(.pairChallenge, PairProof(
            nonce: macNonce.base64URL, proof: secrets.macProof(phoneNonce: nonce, macNonce: macNonce).base64URL),
                  re: message.id)
        snapshot.pairing = .verifying(code: code, deviceName: peer.name, confirmedHere: false)
        schedulePairingTimeout(60, "Pairing timed out. Nobody confirmed the code.")
    }

    private func completePairingIfConfirmed() {
        guard let c = candidate, c.confirmedHere, c.confirmedThere else { return }
        let now = Date()
        // Save before telling the phone, so the phone never trusts a Mac that failed to store it.
        guard attempt({ try store.save(TrustedDevice(fingerprint: c.fingerprint, name: c.peer.name,
                                                     pairedAt: now, lastSeen: now)) }) else {
            dropCandidate()
            return endPairing(.failed("The phone could not be saved to the Keychain."))
        }
        c.peer.send(.pairConfirm, EmptyPayload())
        endPairing(.succeeded(deviceName: c.peer.name))
        beginSession(c.peer, c.fingerprint)
    }

    // MARK: Session actions

    /// Forgets the phone now. If it is offline it learns this from `not_paired` on its next connection.
    public func unpair(_ fp: Fingerprint) {
        queue.async { [self] in
            guard attempt({ try store.remove(fp) }) else { return }
            log.add("unpaired")
            outdated[fp] = nil
            peers.values.filter { $0.phase == .session && $0.fingerprint == fp }
                .forEach { $0.finish(.unpair, EmptyPayload(), awaitsAnswer: true) }
            files.disconnected(fp, comesBack: false)
            refreshDevices()
        }
    }

    /// Sends a request and waits for its reply. `done` runs on the server queue, with nil if the phone is not
    /// connected, drops, or takes longer than `timeout`.
    func request<P: MessagePayload>(_ fp: Fingerprint, _ type: MessageType, _ payload: P, timeout: TimeInterval,
                                            done: @escaping (IncomingMessage?) -> Void) {
        guard let peer = session(fp) else { return done(nil) }
        let id = peer.send(type, payload)
        pending[id] = PendingReply(peer: ObjectIdentifier(peer), answers: type.answers, done: done)
        queue.asyncAfter(deadline: .now() + timeout) { [weak self] in self?.pending.removeValue(forKey: id)?.done(nil) }
    }

    /// Only the phone that was asked can answer, and only with something that answers the question.
    private func resolve(_ message: IncomingMessage, from peer: PeerConnection) {
        guard let id = message.re, let type = message.type, let reply = pending[id], reply.peer == ObjectIdentifier(peer),
              type == .error || reply.answers.contains(type) else { return }
        pending[id] = nil
        reply.done(message)
    }

    func session(_ fp: Fingerprint) -> PeerConnection? {
        peers.values.first { $0.phase == .session && $0.fingerprint == fp }
    }

    /// Round-trips a message through the phone. Calls back with nil when there is no answer in 5 seconds.
    public func echo(_ fp: Fingerprint, completion: @escaping @Sendable (TimeInterval?) -> Void) {
        queue.async { [self] in
            let sent = Date()
            request(fp, .echo, Echo(text: "hello from \(name)", sentAt: Int64(sent.timeIntervalSince1970 * 1000)), timeout: 5) {
                completion($0?.type == .echoReply ? Date().timeIntervalSince(sent) : nil)
            }
        }
    }

    // MARK: Clipboard, sharing and ring

    public func setClipboardPaused(_ paused: Bool) { queue.async { self.clipboardPaused = paused } }

    /// Sends to every connected phone. Calls back with whether any of them has it now, once all have answered.
    public func pushClipboard(_ push: ClipboardPush, completion: (@Sendable (Bool) -> Void)? = nil) {
        queue.async { [self] in
            let phones = peers.values.filter { $0.phase == .session }.compactMap(\.fingerprint)
            var left = phones.count, arrived = false
            if phones.isEmpty { completion?(false) }
            for fp in phones {
                request(fp, .clipboardPush, push, timeout: 5) { reply in
                    if (try? reply?.payload(ClipboardResult.self).status) == "done" { arrived = true }
                    left -= 1
                    if left == 0 { completion?(arrived) }
                }
            }
        }
    }

    /// Sends one copy on request. Calls back with `done` or `paused` from the phone, or nil without an answer.
    public func sendClipboard(_ fp: Fingerprint, _ push: ClipboardPush, completion: @escaping @Sendable (String?) -> Void) {
        queue.async { [self] in
            request(fp, .clipboardPush, push, timeout: 5) { completion(try? $0?.payload(ClipboardResult.self).status) }
        }
    }

    /// Calls back with true once the phone confirms it has the text.
    public func share(_ fp: Fingerprint, text: String, completion: @escaping @Sendable (Bool) -> Void) {
        queue.async { [self] in
            request(fp, .shareText, ShareText(text: text), timeout: 5) { completion($0?.type == .shareAck) }
        }
    }

    /// Calls back with whether the phone is ringing now, or nil when it did not answer.
    public func ring(_ fp: Fingerprint, _ on: Bool, completion: @escaping @Sendable (Bool?) -> Void) {
        queue.async { [self] in
            request(fp, on ? .ringStart : .ringStop, EmptyPayload(), timeout: 5) {
                completion(try? $0?.payload(RingState.self).ringing)
            }
        }
    }

    /// Leave out what should stay as it is. Calls back with what is true afterwards, or nil when there was no answer.
    public func setSound(_ fp: Fingerprint, mode: SoundMode? = nil, doNotDisturb: Bool? = nil,
                         completion: @escaping @Sendable (SoundState?) -> Void) {
        queue.async { [self] in
            request(fp, .soundSet, SoundSet(mode: mode, doNotDisturb: doNotDisturb), timeout: 5) { completion(try? $0?.payload()) }
        }
    }

    // MARK: Wallpaper

    public static let maxWallpaperBytes = 600 * 1024

    /// The picture phones show for this Mac, or nil to stop sharing one.
    public func setWallpaper(_ jpeg: Data?) {
        queue.async { [self] in
            let usable = jpeg.flatMap { $0.count <= Self.maxWallpaperBytes ? $0 : nil }
            let state = WallpaperState(hash: usable.map { Data(SHA256.hash(data: $0)).base64URL }, colors: [])
            guard state != wallpaper?.state else { return }
            wallpaper = (state, usable ?? Data())
            peers.values.filter { $0.phase == .session }.forEach { $0.send(.wallpaperState, state) }
        }
    }

    /// Fetches a phone's wallpaper and checks it against its hash.
    public func fetchWallpaper(_ fp: Fingerprint, hash: String, completion: @escaping @Sendable (Data?) -> Void) {
        queue.async { [self] in
            request(fp, .wallpaperGet, WallpaperGet(hash: hash), timeout: 15) { reply in
                let jpeg = (try? reply?.payload(WallpaperData.self).jpeg).flatMap(Data.init(base64URL:))
                completion(jpeg.flatMap { Data(SHA256.hash(data: $0)).base64URL == hash ? $0 : nil })
            }
        }
    }

    // MARK: Files and photos

    /// Every transfer, newest first. Called on a private queue whenever something changes, at most ten times a second.
    public var onTransfers: (@Sendable ([FileTransfer]) -> Void)? {
        get { files.onChange }
        set { files.onChange = newValue }
    }

    /// Where files from phones go. Set it before `start()`.
    public func setSaveFolder(_ folder: URL) { queue.async { self.files.saveFolder = folder } }

    /// Queues a file. A folder or an unreadable file shows up as a failed transfer.
    public func sendFile(_ fp: Fingerprint, _ file: URL) { queue.async { self.files.send(file, to: fp) } }
    public func cancelTransfer(_ id: UUID) { queue.async { self.files.cancel(id) } }
    /// Starts a failed or cancelled transfer again, whichever side sends.
    public func retryTransfer(_ id: UUID) { queue.async { self.files.retry(id) } }
    /// Takes finished transfers off the list. The files stay.
    public func clearTransfers(_ ids: Set<UUID>) { queue.async { self.files.clear(ids) } }

    /// Newest first, or nil without an answer.
    public func listPhotos(_ fp: Fingerprint, offset: Int = 0, limit: Int = 60, completion: @escaping @Sendable (PhotosListResult?) -> Void) {
        queue.async { [self] in
            request(fp, .photosList, PhotosList(limit: limit, offset: offset), timeout: 10) { completion(try? $0?.payload()) }
        }
    }

    /// A JPEG copy for the grid or a preview.
    public func fetchPhotoImage(_ fp: Fingerprint, id: String, maxPixels: Int, completion: @escaping @Sendable (Data?) -> Void) {
        queue.async { [self] in
            request(fp, .photosImage, PhotosImage(id: id, maxPixels: maxPixels), timeout: 20) { reply in
                let jpeg = (try? reply?.payload(PhotosImageData.self).jpeg).flatMap(Data.init(base64URL:))
                completion(jpeg.flatMap { $0.isEmpty ? nil : $0 })
            }
        }
    }

    /// Fetches the original into `folder`, or the save folder. Calls back once, with nil if it did not arrive.
    public func downloadPhoto(_ fp: Fingerprint, _ photo: PhotoInfo, to folder: URL? = nil, completion: (@Sendable (URL?) -> Void)? = nil) {
        queue.async { self.files.download(photo, from: fp, to: folder, completion: completion) }
    }

    // MARK: Camera and screen

    public enum VideoAnswer: Equatable, Sendable {
        case state(VideoState)
        /// The phone has a version without this.
        case unsupported
        case noAnswer
    }

    /// Asks for the phone's camera or screen. The phone asks the person holding it, so the first answer is usually
    /// `waiting`, and the rest arrives through `onTool`. Replaces whatever the phone was showing.
    public func startVideo(_ fp: Fingerprint, _ source: VideoSource, facing: CameraFacing? = nil,
                           completion: @escaping @Sendable (VideoAnswer) -> Void) {
        queue.async { [self] in
            if session(fp)?.video == nil { session(fp)?.video = VideoAssembler() }
            request(fp, .videoStart, VideoStart(source: source, facing: facing), timeout: 5) { [weak self] reply in
                if let state = try? reply?.payload(VideoState.self) { return completion(.state(state)) }
                self?.session(fp)?.video = nil
                completion(reply?.type == .error ? .unsupported : .noAnswer)
            }
        }
    }

    public func stopVideo(_ fp: Fingerprint) {
        queue.async { [self] in
            guard let peer = session(fp), peer.video != nil else { return }
            peer.video = nil
            peer.send(.videoStop, EmptyPayload())
        }
    }

    /// Asks for a picture that can be decoded by itself.
    public func requestKeyframe(_ fp: Fingerprint) {
        queue.async { [self] in
            guard let peer = session(fp), peer.video != nil else { return }
            peer.send(.videoKeyframe, EmptyPayload())
        }
    }

    /// Operates the mirrored screen. The phone ignores it unless its owner allowed that.
    public func touch(_ fp: Fingerprint, _ touch: VideoTouch) { operate(fp, .videoTouch, touch) }
    public func type(_ fp: Fingerprint, _ text: String) { operate(fp, .videoType, VideoType(text: text)) }
    public func press(_ fp: Fingerprint, _ key: VideoKey.Key) { operate(fp, .videoKey, VideoKey(key: key)) }

    private func operate(_ fp: Fingerprint, _ type: MessageType, _ payload: some MessagePayload) {
        queue.async { [self] in
            guard let peer = session(fp), peer.video != nil else { return }
            peer.send(type, payload)
        }
    }

    private func receiveVideo(_ body: Data, from peer: PeerConnection) {
        // Some are still on their way after a stop.
        guard let fp = peer.fingerprint, peer.video != nil else { return }
        do {
            guard let frame = try peer.video?.add(body) else { return }
            if frame.number % VideoAssembler.ackEvery == 0 { peer.send(.videoAck, VideoAck(frame: frame.number)) }
            onVideoFrame?(fp, frame)
        } catch { peer.close("bad_message") }
    }

    // MARK: Notifications

    public func dismissNotification(_ fp: Fingerprint, key: String) {
        queue.async { [self] in _ = session(fp)?.send(.notificationDismiss, NotificationKey(key: key)) }
    }

    public func setMuted(_ fp: Fingerprint, packageName: String, muted: Bool) {
        queue.async { [self] in
            _ = session(fp)?.send(.notificationMute, NotificationMute(packageName: packageName, muted: muted))
        }
    }

    public func setMuted(_ fp: Fingerprint, packageNames: [String], muted: Bool) {
        queue.async { [self] in _ = session(fp)?.send(.appsMute, AppsMute(packageNames: packageNames, muted: muted)) }
    }

    /// The phone's apps, or nil when it did not answer or runs a version without this.
    public func listApps(_ fp: Fingerprint, completion: @escaping @Sendable ([AppInfo]?) -> Void) {
        queue.async { [self] in
            request(fp, .appsList, EmptyPayload(), timeout: 20) { completion(try? $0?.payload(AppsListResult.self).apps) }
        }
    }

    /// Runs a notification's action on the phone, with `text` for a reply.
    public func performAction(_ fp: Fingerprint, key: String, action: String, text: String?,
                              completion: @escaping @Sendable (ActionOutcome) -> Void) {
        queue.async { [self] in
            request(fp, .notificationAction, NotificationAction(key: key, action: action, text: text), timeout: 10) { reply in
                let status = try? reply?.payload(NotificationResult.self).status
                let refused = (try? reply?.payload(ErrorPayload.self))?.code == ErrorCode.notAllowed
                completion(status.flatMap(ActionOutcome.init(rawValue:)) ?? (reply == nil ? .noAnswer : refused ? .notAllowed : .failed))
            }
        }
    }

    /// Fetches an app icon and checks it against its hash.
    public func fetchIcon(_ fp: Fingerprint, hash: String, completion: @escaping @Sendable (Data?) -> Void) {
        queue.async { [self] in
            request(fp, .iconGet, IconGet(hash: hash), timeout: 10) { reply in
                let png = (try? reply?.payload(IconData.self).png).flatMap(Data.init(base64URL:))
                completion(png.flatMap { Data(SHA256.hash(data: $0)).base64URL == hash ? $0 : nil })
            }
        }
    }
}

extension MessageType {
    /// What the phone may answer to this, besides `error`.
    fileprivate var answers: Set<MessageType> {
        switch self {
        case .echo: [.echoReply]
        case .clipboardPush: [.clipboardResult]
        case .shareText: [.shareAck]
        case .ringStart, .ringStop: [.ringState]
        case .soundSet: [.soundState]
        case .wallpaperGet: [.wallpaperData]
        case .fileOffer: [.fileAccept, .fileReject]
        case .fileComplete: [.fileResult]
        case .photosList: [.photosListResult]
        case .photosImage: [.photosImageData]
        case .videoStart: [.videoState]
        case .appsList: [.appsListResult]
        case .notificationAction: [.notificationResult]
        case .iconGet: [.iconData]
        default: []
        }
    }
}

enum LocalAddresses {
    /// Private-network IPv4 addresses on hardware interfaces, Wi-Fi and Ethernet first.
    static func ipv4() -> [String] { Array(all().filter(isPrivate).prefix(3)) }

    /// Connected, but only where the Mac may be reachable from the whole internet.
    static var hasOnlyPublic: Bool { let found = all(); return !found.isEmpty && !found.contains(where: isPrivate) }

    private static func all() -> [String] {
        var head: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&head) == 0 else { return [] }
        defer { freeifaddrs(head) }
        var found: [(String, String)] = []
        for ptr in sequence(first: head, next: { $0?.pointee.ifa_next }) {
            guard let ifa = ptr?.pointee, let addr = ifa.ifa_addr, addr.pointee.sa_family == UInt8(AF_INET) else { continue }
            let flags = Int32(ifa.ifa_flags)
            let name = String(cString: ifa.ifa_name)
            guard flags & IFF_UP != 0, flags & IFF_LOOPBACK == 0, name.hasPrefix("en") else { continue }
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            guard getnameinfo(addr, socklen_t(addr.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0
            else { continue }
            let ip = String(cString: host)
            if !ip.hasPrefix("169.254.") { found.append((name, ip)) }
        }
        return found.sorted { $0.0.localizedStandardCompare($1.0) == .orderedAscending }.map(\.1)
    }

    static func isPrivate(_ host: String) -> Bool { IPv4Address(host).map { isPrivate([UInt8]($0.rawValue)) } ?? false }

    private static func isPrivate(_ ip: [UInt8]) -> Bool {
        ip[0] == 10 || ip[0] == 172 && (16...31).contains(ip[1]) || ip[0] == 192 && ip[1] == 168 || ip[0] == 169 && ip[1] == 254
    }

    /// Whether a connection comes from a private network, or from this Mac itself.
    static func isNearby(_ endpoint: NWEndpoint) -> Bool {
        guard case .hostPort(let host, _) = endpoint else { return false }
        func nearby(_ ip: IPv4Address) -> Bool { ip.rawValue.first == 127 || isPrivate([UInt8](ip.rawValue)) }
        switch host {
        case .ipv4(let ip): return nearby(ip)
        case .ipv6(let ip):
            if let old = ip.asIPv4 { return nearby(old) }
            let raw = [UInt8](ip.rawValue)
            return ip.isLoopback || raw[0] == 0xfe && raw[1] & 0xc0 == 0x80 || raw[0] & 0xfe == 0xfc
        default: return false
        }
    }
}
