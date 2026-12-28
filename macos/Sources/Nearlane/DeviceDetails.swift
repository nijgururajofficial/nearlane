import NearlaneCore
import SwiftUI

/// Connection test, key fingerprints and unpairing.
struct DeviceDetails: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var tools: PhoneTools
    @Environment(\.dismiss) private var dismiss
    let phone: HostSnapshot.Device
    @State private var confirming = false

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            CardHeading(title: phone.trusted.name, detail: "Paired \(phone.trusted.pairedAt.formatted(date: .abbreviated, time: .omitted))")
            VStack(alignment: .leading, spacing: 12) {
                row("Connection") {
                    HStack {
                        echoStatus.foregroundStyle(Theme.muted)
                        Button("Test") { model.testConnection(phone.id) }.buttonStyle(.pill)
                            .disabled(!phone.connected || echo == .running)
                    }
                }
                if let status = tools.status[phone.id] {
                    Divider(); row("Phone") { Text("\(status.model), Android \(status.osVersion)").foregroundStyle(Theme.muted) }
                }
                Divider(); row("Phone's key") { key(phone.id) }
                if let fp = model.fingerprint { Divider(); row("This Mac's key") { key(fp) } }
            }
            .card()
            HStack {
                Button("Unpair…") { confirming = true }.buttonStyle(.pillWarning)
                Button("Pair Another Phone…") { dismiss(); model.startPairing() }.buttonStyle(.pill)
                Spacer()
                Button("Done") { dismiss() }.buttonStyle(.pillPrimary).keyboardShortcut(.defaultAction)
            }
        }
        .padding(22).frame(width: 540).foregroundStyle(Theme.ink).background(Theme.window)
        .confirmationDialog("Unpair \(phone.trusted.name)?", isPresented: $confirming) {
            Button("Unpair", role: .destructive) {
                dismiss()
                model.unpair(phone.id)
            }
        } message: {
            Text(phone.connected
                 ? "Both devices forget each other. You'll need to scan a new code to connect again."
                 : "This Mac forgets the phone now. The phone forgets this Mac the next time it tries to connect.")
        }
    }

    private var echo: AppModel.EchoResult? { model.echo[phone.id] }

    @ViewBuilder private var echoStatus: some View {
        switch echo {
        case nil: Text(phone.connected ? "Connected" : "Not connected")
        case .running: ProgressView().controlSize(.small)
        case .ok(let ms): Text("Answered in \(ms) ms")
        case .noAnswer: Text("No answer")
        }
    }

    private func row(_ title: String, @ViewBuilder value: () -> some View) -> some View {
        HStack { Text(title).fontWeight(.semibold); Spacer(); value() }
    }
    private func key(_ fp: Fingerprint) -> some View {
        Text(fp.display).monospaced().textSelection(.enabled).foregroundStyle(Theme.muted)
    }
}
