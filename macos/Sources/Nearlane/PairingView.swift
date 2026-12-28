import AppKit
import CoreImage.CIFilterBuiltins
import NearlaneCore
import SwiftUI

/// Pairing, inside the main window: start, QR code, matching codes, result.
struct PairingView: View {
    @EnvironmentObject private var model: AppModel
    @State private var copied = false

    var body: some View {
        VStack(spacing: 14) {
            Spacer()
            switch model.snapshot.pairing {
            case .idle:
                message("link", .blue, "Your Android, at home on your Mac",
                        "Five steps, a few minutes. No account, and nothing leaves your own network.")
                SetupSteps(phone: nil).card().padding(.top, 6)
            case .showingQR(let payload, let expires):
                qr(payload, expires)
            case .verifying(let code, let name, let confirmed):
                verify(code, name, confirmed)
            case .succeeded(let name):
                message("checkmark", .green, "Paired with \(name)", "The two reconnect on their own whenever they share your Wi-Fi. Next, allow notifications and send your first file.")
                Button("Continue") { model.cancelPairing() }.buttonStyle(.pillPrimary).keyboardShortcut(.defaultAction)
            case .failed(let why):
                message("iphone.gen3.slash", .orange, "Not paired", why)
                HStack {
                    Button("Close") { model.cancelPairing() }.buttonStyle(.pill).keyboardShortcut(.cancelAction)
                    Button("Show New Code") { model.startPairing() }.buttonStyle(.pillPrimary).keyboardShortcut(.defaultAction)
                }
            }
            Spacer()
        }
        .frame(maxWidth: 460, maxHeight: .infinity)
        .onChange(of: model.snapshot.pairing) { copied = false }
    }

    @ViewBuilder private func qr(_ payload: PairingPayload, _ expires: Date) -> some View {
        heading("Scan with Nearlane on your phone")
        if let image = Self.qrImage(payload.url) {
            Image(nsImage: image).interpolation(.none).resizable().frame(width: 250, height: 250)
                .padding(14).background(.white, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
                .overlay { RoundedRectangle(cornerRadius: 20, style: .continuous).strokeBorder(Theme.line) }
                .accessibilityLabel("Pairing QR code")
        }
        TimelineView(.periodic(from: .now, by: 1)) { context in
            let left = max(0, Int(expires.timeIntervalSince(context.date).rounded(.up)))
            Text("Works once. Expires in \(left / 60):\(String(format: "%02d", left % 60)).")
                .monospacedDigit().foregroundStyle(Theme.muted)
        }
        HStack {
            Button("Cancel") { model.cancelPairing() }.buttonStyle(.pill).keyboardShortcut(.cancelAction)
            Button(copied ? "Copied" : "Copy Link") {
                // Marked concealed so clipboard managers do not keep the one-time secret.
                let item = NSPasteboardItem()
                item.setString(payload.url, forType: .string)
                item.setString("", forType: .init("org.nspasteboard.ConcealedType"))
                NSPasteboard.general.clearContents()
                NSPasteboard.general.writeObjects([item])
                copied = true
            }
            .buttonStyle(.pill)
            .help("For phones without a working camera. Paste the link into Nearlane on the phone.")
        }
    }

    @ViewBuilder private func verify(_ code: String, _ name: String, _ confirmed: Bool) -> some View {
        heading("Does \(name) show this code?")
        Text("\(code.prefix(3)) \(code.suffix(3))")
            .font(.system(size: 46, weight: .bold)).monospacedDigit().tracking(2)
            .padding(.horizontal, 28).padding(.vertical, 12)
            .background(Theme.card, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
            .overlay { RoundedRectangle(cornerRadius: 20, style: .continuous).strokeBorder(Theme.line) }
            .accessibilityLabel(code.map(String.init).joined(separator: " "))
        if confirmed {
            HStack { ProgressView().controlSize(.small); Text("Now confirm on the phone.").fontWeight(.semibold) }
        }
        Text("If the codes differ, cancel. Someone else may be trying to connect.")
            .foregroundStyle(Theme.muted).multilineTextAlignment(.center)
        HStack {
            Button("Cancel") { model.cancelPairing() }.buttonStyle(.pill).keyboardShortcut(.cancelAction)
            if !confirmed {
                // No Return shortcut: comparing the codes should be a deliberate click.
                Button("Codes Match") { model.confirmPairing() }.buttonStyle(.pillPrimary)
            }
        }
    }

    private func heading(_ text: String) -> some View {
        Text(text).font(.title2.weight(.bold)).multilineTextAlignment(.center).accessibilityAddTraits(.isHeader)
    }

    @ViewBuilder private func message(_ symbol: String, _ tone: Tone, _ title: String, _ detail: String) -> some View {
        IconBadge(symbol: symbol, tone: tone, size: 60, round: true)
        heading(title)
        Text(detail).foregroundStyle(Theme.muted).multilineTextAlignment(.center).fixedSize(horizontal: false, vertical: true)
    }

    private static func qrImage(_ text: String) -> NSImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        filter.correctionLevel = "M"
        guard let output = filter.outputImage,
              let image = CIContext().createCGImage(output, from: output.extent) else { return nil }
        return NSImage(cgImage: image, size: output.extent.size)
    }
}
