import AppKit
import NearlaneCore
import SwiftUI
import UniformTypeIdentifiers

/// Lets photos be dragged into Finder or another app. The original is fetched only once it has been dropped.
/// Sits on top of a photo, so it also passes on clicks.
struct PhotoDragSource: NSViewRepresentable {
    let files: PhoneFiles
    let device: Fingerprint
    /// What to drag, asked when the drag starts.
    let photos: () -> [PhotoInfo]
    /// True when Command or Shift was held.
    let onClick: (Bool) -> Void

    func makeNSView(context: Context) -> DragView { DragView() }
    func updateNSView(_ view: DragView, context: Context) { view.source = self }

    final class DragView: NSView, NSDraggingSource {
        var source: PhotoDragSource?
        private var pressed: NSEvent?

        override func acceptsFirstMouse(for event: NSEvent?) -> Bool { true }
        override var mouseDownCanMoveWindow: Bool { false }
        override func isAccessibilityElement() -> Bool { false }

        override func mouseDown(with event: NSEvent) { pressed = event }

        override func mouseUp(with event: NSEvent) {
            if pressed != nil { source?.onClick(!event.modifierFlags.isDisjoint(with: [.command, .shift])) }
            pressed = nil
        }

        override func mouseDragged(with event: NSEvent) {
            guard let start = pressed, let source,
                  hypot(event.locationInWindow.x - start.locationInWindow.x, event.locationInWindow.y - start.locationInWindow.y) > 4 else { return }
            pressed = nil
            let promises = source.photos().map { PhotoPromise($0, source.files, source.device) }
            let items = promises.enumerated().map { index, promise in
                let item = NSDraggingItem(pasteboardWriter: promise.provider())
                let picture = source.files.cachedThumbnail(promise.photo, on: source.device) ?? NSWorkspace.shared.icon(for: promise.type)
                let scale = min(1, 120 / max(picture.size.width, picture.size.height, 1))
                let size = CGSize(width: picture.size.width * scale, height: picture.size.height * scale)
                let at = convert(start.locationInWindow, from: nil)
                let shift = CGFloat(min(index, 4)) * 5
                item.setDraggingFrame(CGRect(x: at.x - size.width / 2 + shift, y: at.y - size.height / 2 - shift, width: size.width, height: size.height), contents: picture)
                return item
            }
            if !items.isEmpty { beginDraggingSession(with: items, event: start, source: self) }
        }

        func draggingSession(_: NSDraggingSession, sourceOperationMaskFor context: NSDraggingContext) -> NSDragOperation {
            // Dropping a phone photo back on Nearlane would only send it to where it came from.
            context == .outsideApplication ? .copy : []
        }
    }
}

private final class PhotoPromise: NSObject, NSFilePromiseProviderDelegate, @unchecked Sendable {
    let photo: PhotoInfo
    let type: UTType
    private let files: PhoneFiles
    private let device: Fingerprint
    private static let queue = OperationQueue()

    init(_ photo: PhotoInfo, _ files: PhoneFiles, _ device: Fingerprint) {
        self.photo = photo
        self.files = files
        self.device = device
        type = UTType(mimeType: photo.mimeType) ?? .jpeg
    }

    func provider() -> NSFilePromiseProvider {
        let provider = NSFilePromiseProvider(fileType: type.identifier, delegate: self)
        // It holds its delegate weakly, and this must live until the file has been written.
        provider.userInfo = self
        return provider
    }

    func operationQueue(for _: NSFilePromiseProvider) -> OperationQueue { Self.queue }

    func filePromiseProvider(_: NSFilePromiseProvider, fileNameForType _: String) -> String { FileNames.safe(photo.name) }

    func filePromiseProvider(_ provider: NSFilePromiseProvider, writePromiseTo url: URL, completionHandler: @escaping (Error?) -> Void) {
        nonisolated(unsafe) let done = completionHandler
        Task {
            do { try await files.deliver(photo, from: device, to: url); done(nil) } catch { done(error) }
        }
    }
}
