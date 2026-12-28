import AppKit
import NearlaneCore

/// Turns the mouse and keyboard into touches and typing on the mirrored phone. Main thread only.
@MainActor
final class PhoneOperator {
    var touch: (VideoTouch) -> Void = { _ in }
    var type: (String) -> Void = { _ in }
    var press: (VideoKey.Key) -> Void = { _ in }
    /// Someone clicked although the phone doesn't allow it.
    var onRefused: () -> Void = {}
    var isAllowed = false { didSet { if !isAllowed { scroll = nil; isDown = false } } }

    private var isDown = false
    /// A scroll is a finger that starts at the pointer. Nil between scrolls.
    private var scroll: (start: CGPoint, moved: CGSize, down: Bool)?
    private var wheelStopped: Timer?

    // Places are in the picture's own points, from its top left.

    func mouse(_ phase: VideoTouch.Phase, at place: CGPoint, in size: CGSize) {
        guard size.width > 0, size.height > 0 else { return }
        switch phase {
        case .down:
            guard CGRect(origin: .zero, size: size).contains(place) else { return }
            guard isAllowed else { return onRefused() }
            endScroll(in: size)
            isDown = true
        case .move: guard isDown else { return }
        case .up:
            guard isDown else { return }
            isDown = false
        }
        send(phase, place, size)
    }

    func scrolled(by moved: CGSize, at place: CGPoint, in size: CGSize, ended: Bool, isWheel: Bool) {
        guard isAllowed, !isDown, size.width > 0, size.height > 0 else { return }
        if ended { return endScroll(in: size) }
        if scroll == nil {
            guard CGRect(origin: .zero, size: size).contains(place) else { return }
            scroll = (place, .zero, false)
        }
        guard var now = scroll else { return }
        now.moved.width += moved.width
        now.moved.height += moved.height
        let finger = CGPoint(x: now.start.x + now.moved.width, y: now.start.y + now.moved.height)
        // The phone takes a finger that hardly moves for a tap, so it only goes down once this is clearly a scroll.
        if !now.down, hypot(now.moved.width, now.moved.height) > min(size.width, size.height) * 0.04 {
            now.down = true
            send(.down, now.start, size)
        }
        scroll = now
        guard now.down else { return }
        send(.move, finger, size)
        // Out of room: lift the finger and start again at the pointer. The very edges are Android's own gestures.
        if !CGRect(origin: .zero, size: size).insetBy(dx: size.width * 0.05, dy: size.height * 0.05).contains(finger) { endScroll(in: size) }
        if isWheel {
            // A wheel doesn't say when it stops.
            wheelStopped?.invalidate()
            wheelStopped = Timer.scheduledTimer(withTimeInterval: 0.15, repeats: false) { [weak self] _ in MainActor.assumeIsolated { self?.endScroll(in: size) } }
        }
    }

    private func endScroll(in size: CGSize) {
        wheelStopped?.invalidate()
        guard let last = scroll else { return }
        scroll = nil
        if last.down { send(.up, CGPoint(x: last.start.x + last.moved.width, y: last.start.y + last.moved.height), size) }
    }

    private func send(_ phase: VideoTouch.Phase, _ place: CGPoint, _ size: CGSize) {
        touch(VideoTouch(phase, x: min(max(place.x / size.width, 0), 1), y: min(max(place.y / size.height, 0), 1)))
    }
}

/// The mouse and keyboard while the pointer or the focus is on the mirrored screen.
class OperableView: NSView, @preconcurrency NSTextInputClient, NSUserInterfaceValidations {
    var phone: PhoneOperator?
    /// Where the picture is in this view.
    var pictureFrame: CGRect { bounds }
    private var composing = ""
    private var isOn: Bool { phone?.isAllowed == true }

    override var acceptsFirstResponder: Bool { isOn }

    // MARK: Mouse

    private func mouse(_ phase: VideoTouch.Phase, _ event: NSEvent) { phone?.mouse(phase, at: place(event), in: pictureFrame.size) }
    /// Views here have their origin at the bottom left, and the picture at the top left.
    private func place(_ event: NSEvent) -> CGPoint {
        let point = convert(event.locationInWindow, from: nil)
        return CGPoint(x: point.x - pictureFrame.minX, y: pictureFrame.maxY - point.y)
    }

    override func mouseDown(with event: NSEvent) {
        guard phone != nil else { return super.mouseDown(with: event) }
        if isOn { window?.makeFirstResponder(self) }
        mouse(.down, event)
    }
    override func mouseDragged(with event: NSEvent) { mouse(.move, event) }
    override func mouseUp(with event: NSEvent) { mouse(.up, event) }

    override func scrollWheel(with event: NSEvent) {
        // The phone keeps rolling by itself once the finger is lifted.
        guard isOn, event.momentumPhase.isEmpty, event.phase != .mayBegin else { return }
        let step: CGFloat = event.hasPreciseScrollingDeltas ? 1 : 30
        phone?.scrolled(by: CGSize(width: event.scrollingDeltaX * step, height: event.scrollingDeltaY * step), at: place(event), in: pictureFrame.size,
                        ended: event.phase == .ended || event.phase == .cancelled, isWheel: event.phase.isEmpty)
    }

    // MARK: Keyboard

    override func keyDown(with event: NSEvent) {
        guard isOn, !event.modifierFlags.contains(.command) else { return super.keyDown(with: event) }
        // Lets macOS handle accents, emoji and languages that are typed in steps.
        interpretKeyEvents([event])
    }

    private static let keys: [Selector: VideoKey.Key] = [
        #selector(insertNewline(_:)): .enter, #selector(insertTab(_:)): .tab, #selector(cancelOperation(_:)): .back,
        #selector(deleteBackward(_:)): .delete, #selector(deleteForward(_:)): .forwardDelete,
        #selector(moveLeft(_:)): .left, #selector(moveRight(_:)): .right, #selector(moveUp(_:)): .up, #selector(moveDown(_:)): .down,
    ]
    override func doCommand(by selector: Selector) {
        if let key = Self.keys[selector] { phone?.press(key) }
        else if selector == #selector(insertNewlineIgnoringFieldEditor(_:)) { phone?.type("\n") }
    }

    func insertText(_ string: Any, replacementRange _: NSRange) {
        composing = ""
        let text = (string as? NSAttributedString)?.string ?? string as? String ?? ""
        if !text.isEmpty { phone?.type(text) }
    }

    override func selectAll(_: Any?) { phone?.press(.selectAll) }
    @objc func paste(_: Any?) {
        guard let text = NSPasteboard.general.string(forType: .string), !text.isEmpty, text.utf8.count <= 100_000 else { return NSSound.beep() }
        phone?.type(text)
    }
    func validateUserInterfaceItem(_ item: any NSValidatedUserInterfaceItem) -> Bool {
        guard item.action == #selector(paste(_:)) || item.action == #selector(selectAll(_:)) else { return true }
        return isOn
    }

    // Text that is still being composed stays on the Mac until it is finished.
    func setMarkedText(_ string: Any, selectedRange _: NSRange, replacementRange _: NSRange) {
        composing = (string as? NSAttributedString)?.string ?? string as? String ?? ""
    }
    func unmarkText() { composing = "" }
    func hasMarkedText() -> Bool { !composing.isEmpty }
    func markedRange() -> NSRange { composing.isEmpty ? NSRange(location: NSNotFound, length: 0) : NSRange(location: 0, length: composing.utf16.count) }
    func selectedRange() -> NSRange { NSRange(location: NSNotFound, length: 0) }
    func validAttributesForMarkedText() -> [NSAttributedString.Key] { [] }
    func attributedSubstring(forProposedRange _: NSRange, actualRange _: NSRangePointer?) -> NSAttributedString? { nil }
    func characterIndex(for _: NSPoint) -> Int { NSNotFound }
    /// Where macOS puts its list of choices.
    func firstRect(forCharacterRange _: NSRange, actualRange _: NSRangePointer?) -> NSRect {
        window?.convertToScreen(convert(NSRect(x: pictureFrame.midX, y: pictureFrame.minY + 40, width: 1, height: 20), to: nil)) ?? .zero
    }
}
