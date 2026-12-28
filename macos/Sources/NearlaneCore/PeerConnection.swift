import Foundation
import Network
import Security

/// One phone's TLS connection: framing, sending and liveness. Confined to the server queue.
final class PeerConnection {
    enum Phase: Equatable { case awaitingHello, readyToPair, pairing, session, closing }

    let connection: NWConnection
    private let queue: DispatchQueue
    private var decoder = FrameDecoder()
    private var timeout: DispatchWorkItem?
    private var closed = false
    private var pinger: DispatchSourceTimer?
    /// Why it ended, for the debug log.
    private(set) var ending: StaticString = "closed"
    private var idleTimeout = NearlaneProtocol.idleTimeout

    var phase = Phase.awaitingHello
    private(set) var fingerprint: Fingerprint?
    var name = "Phone"
    var version = NearlaneProtocol.version
    var connectedAt = Date()
    var wasSession = false
    /// The phone's screen is off.
    var relaxed = false

    var onReady: (() -> Void)?
    var onMessage: ((IncomingMessage) -> Void)?
    var onChunk: ((Data) -> Void)?
    var onVideo: ((Data) -> Void)?
    /// Set while this phone has been asked for its camera or screen.
    var video: VideoAssembler?
    var onClose: (() -> Void)?

    init(connection: NWConnection, queue: DispatchQueue) {
        self.connection = connection
        self.queue = queue
    }

    func start() {
        closeAfter(10)
        connection.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            switch state {
            case .ready:
                guard let fp = self.readPeerFingerprint() else { return self.close() }
                self.fingerprint = fp
                self.onReady?()
                self.receive()
            case .failed, .cancelled: self.close()
            case .waiting: self.close()
            default: break
            }
        }
        connection.start(queue: queue)
    }

    private func readPeerFingerprint() -> Fingerprint? {
        guard let tls = connection.metadata(definition: NWProtocolTLS.definition) as? NWProtocolTLS.Metadata
        else { return nil }
        var leaf: SecCertificate?
        _ = sec_protocol_metadata_access_peer_certificate_chain(tls.securityProtocolMetadata) { cert in
            if leaf == nil { leaf = sec_certificate_copy_ref(cert).takeRetainedValue() }
        }
        return leaf.flatMap(DeviceIdentity.fingerprint(of:))
    }

    /// Replaces the current deadline.
    func closeAfter(_ seconds: TimeInterval) {
        timeout?.cancel()
        let work = DispatchWorkItem { [weak self] in self?.close("silent") }
        timeout = work
        queue.asyncAfter(deadline: .now() + seconds, execute: work)
    }

    /// Traffic from the Mac wakes a sleeping phone's radio, which its own timers cannot do.
    /// Each message also wakes the whole phone, so with its screen off they are further apart.
    func startPinging(relaxed: Bool = false) {
        guard !closed else { return }
        let changed = pinger != nil
        pinger?.cancel()
        let interval = relaxed ? NearlaneProtocol.relaxedPingInterval : NearlaneProtocol.pingInterval
        idleTimeout = relaxed ? NearlaneProtocol.relaxedIdleTimeout : NearlaneProtocol.idleTimeout
        closeAfter(idleTimeout)
        let timer = DispatchSource.makeTimerSource(queue: queue)
        // After a change the first goes out now, so the phone's next wait already uses the new limit.
        timer.schedule(deadline: .now() + (changed ? 0 : interval), repeating: interval, leeway: .seconds(relaxed ? 5 : 1))
        timer.setEventHandler { [weak self] in self?.send(.ping, EmptyPayload()) }
        pinger = timer
        timer.resume()
    }

    private func receive() {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 256 * 1024) { [weak self] data, _, done, error in
            guard let self, !self.closed else { return }
            do {
                if let data {
                    self.decoder.append(data)
                    if self.phase == .session { self.closeAfter(self.idleTimeout) }
                    while !self.closed, let frame = try self.decoder.next() {
                        switch frame.kind {
                        case .json: self.onMessage?(try IncomingMessage(json: frame.body))
                        case .binary:
                            guard self.phase == .session || self.phase == .closing else { return self.close() }
                            self.onChunk?(frame.body)
                        case .video:
                            guard self.phase == .session || self.phase == .closing else { return self.close() }
                            self.onVideo?(frame.body)
                        }
                    }
                }
            } catch { return self.close("bad_message") }
            if done || error != nil { return self.close(done ? "phone_closed" : "network_error") }
            if !self.closed { self.receive() }
        }
    }

    @discardableResult
    func send<P: MessagePayload>(_ type: MessageType, _ payload: P, re: String? = nil) -> String {
        let id = UUID().uuidString.lowercased()
        guard !closed, let body = try? JSONEncoder().encode(
            Envelope(v: version, id: id, type: type, re: re, payload: payload)) else { return id }
        connection.send(content: FrameCodec.encode(.json, body), completion: .contentProcessed { [weak self] error in
            if error != nil { self?.close() }
        })
        return id
    }

    /// `sent` runs once the network stack has taken the data, which is what paces a file.
    func sendChunk(_ body: Data, sent: @escaping () -> Void) {
        guard !closed else { return }
        connection.send(content: FrameCodec.encode(.binary, body), completion: .contentProcessed { [weak self] error in
            if error != nil { self?.close() } else { sent() }
        })
    }

    /// Sends a last message, then gives the phone a moment to read it and hang up first.
    func finish<P: MessagePayload>(_ type: MessageType, _ payload: P, re: String? = nil) {
        guard phase != .closing else { return }
        phase = .closing
        send(type, payload, re: re)
        closeAfter(2)
    }

    func close(_ why: StaticString = "closed") {
        guard !closed else { return }
        closed = true
        ending = why
        timeout?.cancel()
        pinger?.cancel()
        connection.cancel()
        onClose?()
        onReady = nil; onMessage = nil; onChunk = nil; onVideo = nil; onClose = nil
    }
}
