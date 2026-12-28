import AppKit
import Carbon.HIToolbox
import ServiceManagement
import SwiftUI

enum QuickAction: UInt32, CaseIterable, Identifiable {
    case clipboard = 1, file, ring
    var id: Self { self }
    var title: String {
        switch self { case .clipboard: "Send Clipboard"; case .file: "Send File…"; case .ring: "Ring Phone" }
    }
    var key: KeyEquivalent { switch self { case .clipboard: "c"; case .file: "f"; case .ring: "r" } }
    static let modifiers: SwiftUI.EventModifiers = [.control, .option, .command]
    var keys: String { "⌃⌥⌘" + String(key.character).uppercased() }
    fileprivate var keyCode: Int { switch self { case .clipboard: kVK_ANSI_C; case .file: kVK_ANSI_F; case .ring: kVK_ANSI_R } }
}

/// Makes the menu shortcuts work while another app is in front. Needs no permission: macOS reports only these keys.
@MainActor
final class Shortcuts: ObservableObject {
    private static let key = "shortcutsEverywhere"
    @Published var everywhere = UserDefaults.standard.object(forKey: key) as? Bool ?? true {
        didSet { UserDefaults.standard.set(everywhere, forKey: Self.key); register() }
    }
    /// Shortcuts another app already uses.
    @Published private(set) var taken: Set<QuickAction> = []
    var run: ((QuickAction) -> Void)? { didSet { register() } }

    private var keys: [EventHotKeyRef] = []
    private var handler: EventHandlerRef?

    private func register() {
        keys.forEach { UnregisterEventHotKey($0) }
        keys = []
        taken = []
        guard everywhere, run != nil else { return }
        if handler == nil {
            var kind = EventTypeSpec(eventClass: OSType(kEventClassKeyboard), eventKind: UInt32(kEventHotKeyPressed))
            InstallEventHandler(GetApplicationEventTarget(), { _, event, context in
                var id = EventHotKeyID()
                GetEventParameter(event, EventParamName(kEventParamDirectObject), EventParamType(typeEventHotKeyID), nil,
                                  MemoryLayout<EventHotKeyID>.size, nil, &id)
                guard let context, let action = QuickAction(rawValue: id.id) else { return OSStatus(eventNotHandledErr) }
                let shortcuts = Unmanaged<Shortcuts>.fromOpaque(context).takeUnretainedValue()
                MainActor.assumeIsolated { shortcuts.run?(action) }
                return noErr
            }, 1, &kind, Unmanaged.passUnretained(self).toOpaque(), &handler)
        }
        for action in QuickAction.allCases {
            var ref: EventHotKeyRef?
            let id = EventHotKeyID(signature: OSType(0x4E_4C_41_4E), id: action.rawValue)
            let status = RegisterEventHotKey(UInt32(action.keyCode), UInt32(controlKey | optionKey | cmdKey), id, GetApplicationEventTarget(), 0, &ref)
            if status == noErr, let ref { keys.append(ref) } else { taken.insert(action) }
        }
    }
}

/// Opening Nearlane at login, as macOS sees it. People can also change it in System Settings.
@MainActor
final class LoginItem: ObservableObject {
    @Published private(set) var status = SMAppService.mainApp.status
    @Published private(set) var problem: String?

    var isOn: Bool { status == .enabled || status == .requiresApproval }

    func refresh() { status = SMAppService.mainApp.status }

    func set(_ on: Bool) {
        problem = nil
        do { if on { try SMAppService.mainApp.register() } else { try SMAppService.mainApp.unregister() } } catch {
            problem = on ? "macOS didn't allow it. Move Nearlane to the Applications folder and try again."
                : "macOS didn't turn it off. Remove Nearlane in System Settings, General, Login Items."
        }
        refresh()
    }

    static func openSystemSettings() { SMAppService.openSystemSettingsLoginItems() }

    /// Whether macOS opened the app at login, so it should stay in the menu bar.
    static var openedThisLaunch: Bool {
        #if DEBUG
        if ProcessInfo.processInfo.environment["NEARLANE_AT_LOGIN"] != nil { return true }
        #endif
        guard let event = NSAppleEventManager.shared().currentAppleEvent else { return false }
        return event.eventID == kAEOpenApplication
            && event.paramDescriptor(forKeyword: keyAEPropData)?.enumCodeValue == keyAELaunchedAsLogInItem
    }
}
