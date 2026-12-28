import AppKit
import SwiftUI

/// The colours in docs/design/nearlane-ui.html. Blue acts, green is live, orange needs you.
enum Theme {
    static let window = color(0xFFFFFF, 0x1C1C1C)
    static let card = color(0xF7F7F7, 0x262626)
    static let raised = color(0xFFFFFF, 0x333333)
    static let line = Color(nsColor: dynamic(.black.withAlphaComponent(0.09), .white.withAlphaComponent(0.11)))
    static let ink = color(0x171717, 0xF5F5F5)
    static let muted = color(0x5F5F5F, 0xABABAB)
    static let blue = color(0x2458D3, 0x8AB0FF)
    static let onBlue = color(0xFFFFFF, 0x0D1F4A)
    static let blueTint = color(0xE6EDFD, 0x26345A)
    static let green = color(0x197A43, 0x6FD79A)
    static let greenTint = color(0xE0F3E7, 0x213D2C)
    static let orange = color(0xB0470F, 0xFFB27D)
    static let onOrange = color(0xFFFFFF, 0x431B04)
    static let orangeTint = color(0xFDEADE, 0x4A3020)

    private static func color(_ light: Int, _ dark: Int) -> Color { Color(nsColor: dynamic(rgb(light), rgb(dark))) }
    private static func rgb(_ hex: Int) -> NSColor {
        NSColor(srgbRed: CGFloat(hex >> 16 & 255) / 255, green: CGFloat(hex >> 8 & 255) / 255,
                blue: CGFloat(hex & 255) / 255, alpha: 1)
    }
    private static func dynamic(_ light: NSColor, _ dark: NSColor) -> NSColor {
        NSColor(name: nil) { $0.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua ? dark : light }
    }
}

enum Appearance: String, CaseIterable {
    case system, light, dark
    static let key = "appearance"
    static var saved: Appearance { UserDefaults.standard.string(forKey: key).flatMap(Self.init) ?? .system }

    @MainActor func apply() {
        switch self {
        case .system: NSApp.appearance = nil
        case .light: NSApp.appearance = NSAppearance(named: .aqua)
        case .dark: NSApp.appearance = NSAppearance(named: .darkAqua)
        }
    }
}

enum Tone {
    case blue, green, orange, neutral
    var ink: Color { switch self { case .blue: Theme.blue; case .green: Theme.green; case .orange: Theme.orange; case .neutral: Theme.muted } }
    var tint: Color { switch self { case .blue: Theme.blueTint; case .green: Theme.greenTint; case .orange: Theme.orangeTint; case .neutral: Theme.raised } }
}

/// A symbol on a tinted rounded square. Decorative: the text beside it carries the meaning.
struct IconBadge: View {
    let symbol: String
    var tone = Tone.blue
    var size: CGFloat = 38
    var round = false

    var body: some View {
        Image(systemName: symbol).font(.system(size: size * 0.42, weight: .medium)).foregroundStyle(tone.ink)
            .frame(width: size, height: size)
            .background(tone.tint, in: RoundedRectangle(cornerRadius: round ? size / 2 : size * 0.3, style: .continuous))
            .accessibilityHidden(true)
    }
}

struct StatusChip: View {
    let text: String
    var symbol: String?
    var tone = Tone.green

    var body: some View {
        HStack(spacing: 5) {
            if let symbol { Image(systemName: symbol).accessibilityHidden(true) }
            Text(text)
        }
        .font(.callout.weight(.semibold)).foregroundStyle(tone.ink).lineLimit(1).fixedSize()
        .padding(.horizontal, 11).padding(.vertical, 5).background(tone.tint, in: Capsule())
    }
}

struct PillButtonStyle: ButtonStyle {
    enum Kind { case primary, plain, warning }
    var kind = Kind.plain
    @Environment(\.isEnabled) private var enabled

    func makeBody(configuration: Configuration) -> some View {
        let (fill, ink): (Color, Color) = switch kind {
        case .primary: (Theme.blue, Theme.onBlue)
        case .plain: (Theme.raised, Theme.ink)
        case .warning: (Theme.orange, Theme.onOrange)
        }
        configuration.label.font(.body.weight(.semibold)).foregroundStyle(ink).lineLimit(1)
            .padding(.horizontal, 16).frame(minHeight: 32)
            .background(fill, in: Capsule())
            .overlay { if kind == .plain { Capsule().strokeBorder(Theme.line) } }
            .contentShape(Capsule())
            .opacity(enabled ? (configuration.isPressed ? 0.75 : 1) : 0.45)
    }
}

extension ButtonStyle where Self == PillButtonStyle {
    static var pill: Self { Self() }
    static var pillPrimary: Self { Self(kind: .primary) }
    static var pillWarning: Self { Self(kind: .warning) }
}

extension View {
    /// `fill` also takes whatever height is left over.
    func card(padding: CGFloat = 18, fill: Bool = false) -> some View {
        self.padding(padding).frame(maxWidth: .infinity, maxHeight: fill ? .infinity : nil, alignment: .topLeading)
            .background(Theme.card, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
            .overlay { RoundedRectangle(cornerRadius: 20, style: .continuous).strokeBorder(Theme.line) }
    }
}

struct CardHeading: View {
    let title: String
    var detail: String?

    var body: some View {
        VStack(alignment: .leading, spacing: 3) {
            Text(title).font(.title3.weight(.bold)).accessibilityAddTraits(.isHeader)
            if let detail { Text(detail).foregroundStyle(Theme.muted).fixedSize(horizontal: false, vertical: true) }
        }
    }
}

/// Text that shows a few lines, with a button for the rest when there is more.
struct FoldingText: View {
    let text: String
    var limit = 3
    @State private var open = false

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(text).lineLimit(open ? nil : limit).fixedSize(horizontal: false, vertical: true)
                .background {
                    // Both versions laid out at the same width. Only a real difference in height earns the button.
                    GeometryReader { area in
                        ZStack {
                            Text(text).lineLimit(limit).fixedSize(horizontal: false, vertical: true).background { height { short = $0 } }
                            Text(text).fixedSize(horizontal: false, vertical: true).background { height { full = $0 } }
                        }
                        .frame(width: area.size.width).hidden()
                    }
                    .accessibilityHidden(true)
                }
            if full > short + 1 {
                Button(open ? "Show less" : "Show more") { open.toggle() }.buttonStyle(.plain)
                    .font(.callout.weight(.semibold)).foregroundStyle(Theme.blue)
            }
        }
    }

    @State private var short: CGFloat = 0
    @State private var full: CGFloat = 0

    private func height(_ report: @escaping (CGFloat) -> Void) -> some View {
        GeometryReader { area in Color.clear.onChange(of: area.size.height, initial: true) { report($1) } }
    }
}

/// Icon, title and text, for a section with nothing in it.
struct EmptyNote: View {
    let symbol: String, title: String, detail: String

    var body: some View {
        VStack(spacing: 8) {
            IconBadge(symbol: symbol, tone: .neutral, size: 52, round: true)
            Text(title).font(.title3.weight(.bold)).accessibilityAddTraits(.isHeader)
            Text(detail).foregroundStyle(Theme.muted).multilineTextAlignment(.center).frame(maxWidth: 360)
        }
        .frame(maxWidth: .infinity).padding(.vertical, 36)
    }
}

/// Mac, dashed line, phone. The dot travels only while the lane is connected.
struct LaneLine: View {
    let live: Bool
    @State private var atEnd = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        HStack(spacing: 12) {
            IconBadge(symbol: "laptopcomputer", tone: live ? .blue : .neutral)
            GeometryReader { area in
                Path { $0.move(to: CGPoint(x: 0, y: area.size.height / 2)); $0.addLine(to: CGPoint(x: area.size.width, y: area.size.height / 2)) }
                    .stroke(live ? Theme.blue : Theme.muted.opacity(0.5), style: StrokeStyle(lineWidth: 2.5, dash: [9, 7]))
                if live {
                    Circle().fill(Theme.green).frame(width: 11, height: 11)
                        .position(x: atEnd ? area.size.width - 6 : 6, y: area.size.height / 2)
                }
            }
            .frame(height: 12)
            IconBadge(symbol: "iphone.gen3", tone: live ? .blue : .neutral)
        }
        .accessibilityHidden(true)
        .onAppear {
            guard !reduceMotion else { return }
            withAnimation(.easeInOut(duration: 2.4).repeatForever(autoreverses: true)) { atEnd = true }
        }
    }
}
