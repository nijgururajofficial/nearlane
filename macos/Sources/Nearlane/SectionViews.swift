import NearlaneCore
import SwiftUI

struct FilesView: View {
    @EnvironmentObject private var files: PhoneFiles
    let phone: HostSnapshot.Device

    var body: some View {
        DropShelf(phone: phone)
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                CardHeading(title: "Recent transfers", detail: "Both directions, until you quit Nearlane.")
                Spacer()
                let finished = files.transfers.filter { !$0.isRunning }
                if !finished.isEmpty { Button("Clear List") { files.clear(finished) }.buttonStyle(.pill).help("Your files stay where they are") }
            }
            if files.transfers.isEmpty { Text("Nothing sent yet.").foregroundStyle(Theme.muted) }
            ForEach(files.transfers) { Divider(); TransferRow(transfer: $0) }
        }
        .card()
        SaveFolderRow().card(padding: 14)
    }
}

struct SaveFolderRow: View {
    @EnvironmentObject private var files: PhoneFiles

    var body: some View {
        LabeledContent {
            Button("Choose…") { files.chooseSaveFolder() }.accessibilityLabel("Choose where files are saved")
        } label: {
            Text("Save files from the phone in")
            Text(files.saveFolder.path(percentEncoded: false)).lineLimit(1).truncationMode(.middle)
        }
    }
}

struct TransferRow: View {
    @EnvironmentObject private var files: PhoneFiles
    let transfer: FileTransfer

    var body: some View {
        HStack(spacing: 12) {
            IconBadge(symbol: transfer.incoming ? "arrow.down.doc" : "arrow.up.doc")
            VStack(alignment: .leading, spacing: 2) {
                Text(transfer.name).fontWeight(.semibold).lineLimit(1).truncationMode(.middle)
                Text(PhoneFiles.describe(transfer)).font(.callout).foregroundStyle(Theme.muted).monospacedDigit()
                if transfer.isRunning { ProgressView(value: transfer.fraction).accessibilityLabel("Progress of \(transfer.name)") }
            }
            Spacer()
            if transfer.isRunning || transfer.interrupted {
                Button("Cancel") { files.cancel(transfer) }.accessibilityLabel("Cancel \(transfer.name)")
            } else if transfer.canRetry {
                Button("Try Again") { files.retry(transfer) }.accessibilityLabel("Try \(transfer.name) again")
            } else if transfer.incoming, files.location(transfer) != nil {
                Button("Show in Finder") { files.reveal(transfer) }.accessibilityLabel("Show \(transfer.name) in Finder")
            }
        }
        .buttonStyle(.pill)
        .contextMenu { if !transfer.isRunning { Button("Remove from List") { files.clear([transfer]) } } }
    }
}

struct PhotosView: View {
    @EnvironmentObject private var files: PhoneFiles
    @EnvironmentObject private var tools: PhoneTools
    let phone: HostSnapshot.Device
    @State private var picked: Set<String> = []
    @State private var preview: PhotoInfo?

    var body: some View {
        content
            .task(id: phone.connectedSince) { picked = []; if phone.connected { files.loadPhotos(phone.id) } }
            .sheet(item: $preview) { photo in
                PhotoPreview(phone: phone, photos: files.albums[phone.id]?.photos ?? [photo], photo: photo)
            }
    }

    @ViewBuilder private var content: some View {
        if !phone.connected {
            EmptyNote(symbol: "photo", title: "Your phone isn't connected", detail: "Its recent photos show here when it is back on your Wi-Fi.").card()
        } else if tools.status[phone.id]?.allows(.photos) == false {
            EmptyNote(symbol: "photo", title: "Photos are turned off on your phone",
                      detail: "To see them here, open Nearlane on the phone, tap Settings, then What your Mac may do.").card()
        } else if let album = files.albums[phone.id] {
            if album.access == "none" {
                EmptyNote(symbol: "photo", title: "Allow photos on your phone",
                          detail: "Open Nearlane on the phone, tap Files, then Allow Photos. They are copied straight to this Mac and nowhere else.").card()
            } else { grid(album) }
        } else if files.albumProblems.contains(phone.id) {
            VStack(spacing: 10) {
                Text("The phone didn't answer.")
                Button("Try Again") { files.loadPhotos(phone.id) }.buttonStyle(.pill)
            }
            .frame(maxWidth: .infinity).card()
        } else {
            ProgressView("Asking your phone…").frame(maxWidth: .infinity).padding(40).card()
        }
    }

    private func grid(_ album: PhoneFiles.Album) -> some View {
        let chosen = album.photos.filter { picked.contains($0.id) }
        return VStack(alignment: .leading, spacing: 14) {
            CardHeading(title: "Recent on phone", detail: album.access == "limited"
                ? "Only the photos you allowed on the phone. Click to preview, or drag one out."
                : "Click to preview, or drag one into Finder or another app.")
            HStack {
                Text(chosen.isEmpty ? "Nothing selected" : "\(chosen.count) selected").foregroundStyle(Theme.muted)
                Spacer()
                Button("Clear") { picked = [] }.buttonStyle(.pill).disabled(chosen.isEmpty)
                Button("Save to Mac") { files.download(chosen, from: phone.id); picked = [] }.buttonStyle(.pillPrimary).disabled(chosen.isEmpty)
            }
            if album.photos.isEmpty { Text("No recent photos.").foregroundStyle(Theme.muted) }
            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 10), count: 4), spacing: 10) {
                ForEach(album.photos) { photo in
                    PhotoCell(photo: photo, device: phone.id, on: picked.contains(photo.id),
                              dragged: { picked.contains(photo.id) ? chosen : [photo] },
                              toggle: { if picked.remove(photo.id) == nil { picked.insert(photo.id) } }, open: { preview = photo })
                        .onAppear { if photo.id == album.photos.last?.id { files.loadPhotos(phone.id, more: true) } }
                }
            }
        }
        .card()
    }
}

private struct PhotoCell: View {
    @EnvironmentObject private var files: PhoneFiles
    let photo: PhotoInfo
    let device: Fingerprint
    let on: Bool
    let dragged: () -> [PhotoInfo]
    let toggle: () -> Void
    let open: () -> Void
    @State private var image: NSImage?

    var body: some View {
        Color.clear.aspectRatio(1, contentMode: .fit)
            .background(Theme.raised)
            // The image is larger than its tile. Clipping hides that but would still let it take a neighbor's clicks.
            .overlay { if let image { Image(nsImage: image).resizable().scaledToFill().allowsHitTesting(false) } }
            .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
            .overlay { if on { RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(Theme.blue, lineWidth: 3) } }
            .overlay { PhotoDragSource(files: files, device: device, photos: dragged) { selecting in selecting ? toggle() : open() } }
            .overlay(alignment: .topTrailing) {
                Button(action: toggle) {
                    Image(systemName: on ? "checkmark.circle.fill" : "circle").font(.title2).symbolRenderingMode(.palette)
                        .foregroundStyle(on ? Theme.onBlue : .white, on ? Theme.blue : .white).shadow(color: .black.opacity(on ? 0 : 0.6), radius: 2)
                        .padding(7).contentShape(Rectangle())
                }
                .buttonStyle(.plain)
            }
            .help(photo.name)
            .contentShape(.accessibility, Rectangle())
            .accessibilityElement(children: .ignore)
            .accessibilityLabel("\(photo.name), \(photo.date.formatted(date: .abbreviated, time: .shortened))")
            .accessibilityAddTraits(on ? [.isButton, .isSelected] : .isButton)
            .accessibilityAction(.default, open)
            .accessibilityAction(named: on ? "Deselect" : "Select", toggle)
            .task(id: photo) { image = await files.thumbnail(photo, on: device) }
    }
}

private struct PhotoPreview: View {
    @EnvironmentObject private var files: PhoneFiles
    @Environment(\.dismiss) private var dismiss
    let phone: HostSnapshot.Device
    let photos: [PhotoInfo]
    @State var photo: PhotoInfo
    @State private var image: NSImage?
    @State private var failed = false
    @State private var saved: Set<String> = []

    var body: some View {
        VStack(spacing: 12) {
            ZStack {
                if let image = image ?? files.cachedThumbnail(photo, on: phone.id) {
                    Image(nsImage: image).resizable().scaledToFit()
                        .overlay { PhotoDragSource(files: files, device: phone.id, photos: { [photo] }) { _ in } }
                        .accessibilityLabel(photo.name)
                }
                if failed { Text("This photo couldn't be loaded.") } else if image == nil { ProgressView() }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            HStack {
                Button("Previous", systemImage: "chevron.left") { step(-1) }.keyboardShortcut(.leftArrow, modifiers: []).disabled(neighbor(-1) == nil)
                Button("Next", systemImage: "chevron.right") { step(1) }.keyboardShortcut(.rightArrow, modifiers: []).disabled(neighbor(1) == nil)
                VStack(alignment: .leading) {
                    Text(photo.name).lineLimit(1).truncationMode(.middle)
                    Text("\(photo.date.formatted(date: .abbreviated, time: .shortened)), \(photo.size.formatted(.byteCount(style: .file)))")
                        .font(.callout).foregroundStyle(Theme.muted)
                }
                Spacer()
                Button(saved.contains(photo.id) ? "Saving to Files" : "Save to Mac") { files.download([photo], from: phone.id); saved.insert(photo.id) }
                    .disabled(saved.contains(photo.id))
                Button("Done") { dismiss() }.keyboardShortcut(.cancelAction)
            }
            .labelStyle(.iconOnly)
        }
        .padding(16).frame(width: 700, height: 540).foregroundStyle(Theme.ink).background(Theme.window)
        .task(id: photo) {
            image = nil
            failed = false
            let loaded = await files.preview(photo, on: phone.id)
            guard !Task.isCancelled else { return }
            image = loaded
            failed = loaded == nil
        }
    }

    private func neighbor(_ step: Int) -> PhotoInfo? {
        guard let at = photos.firstIndex(where: { $0.id == photo.id }), photos.indices.contains(at + step) else { return nil }
        return photos[at + step]
    }
    private func step(_ step: Int) { if let next = neighbor(step) { photo = next } }
}

extension PhotoInfo: Identifiable {
    var date: Date { Date(timeIntervalSince1970: Double(takenAt) / 1000) }
}

struct ClipboardView: View {
    @EnvironmentObject private var tools: PhoneTools

    var body: some View {
        ClipboardCard()
        if tools.received.isEmpty {
            EmptyNote(symbol: "link", title: "Nothing from your phone",
                      detail: "Links and text you share to Nearlane on the phone wait here until you open or copy them.").card()
        } else {
            ReceivedList()
        }
    }
}

struct SearchResults: View {
    @EnvironmentObject private var files: PhoneFiles
    @EnvironmentObject private var tools: PhoneTools
    @EnvironmentObject private var notifications: PhoneNotifications
    @AppStorage(PrivacySettings.hideInHistoryKey) private var hideText = false
    let query: String

    var body: some View {
        // Hidden text must not be discoverable by searching for it.
        let notices = notifications.log.entries.filter { entry in
            ([entry.posted.app] + (hideText ? [] : [entry.posted.title, entry.posted.text].compactMap { $0 }))
                .contains { $0.localizedCaseInsensitiveContains(query) }
        }
        let found = files.transfers.filter { $0.name.localizedCaseInsensitiveContains(query) }
        let received = tools.received.filter { $0.text.localizedCaseInsensitiveContains(query) }
        VStack(alignment: .leading, spacing: 12) {
            CardHeading(title: "Results for “\(query)”")
            ForEach(notices) { NotificationItem(entry: $0) }
            ForEach(found) { TransferRow(transfer: $0) }
            ForEach(received) { ReceivedItem(item: $0) }
            if notices.isEmpty, found.isEmpty, received.isEmpty {
                Text("Nothing matches. Try fewer letters.").foregroundStyle(Theme.muted)
            }
        }
        .card()
    }
}
