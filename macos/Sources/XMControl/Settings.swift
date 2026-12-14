import Foundation
import Observation
import ServiceManagement
import XMProtocol

enum GestureAction: String, CaseIterable, Identifiable, Sendable {
    case nothing = "NOTHING"
    case volumeUp = "VOLUME_UP"
    case volumeDown = "VOLUME_DOWN"
    case playPause = "PLAY_PAUSE"
    case nextTrack = "NEXT_TRACK"
    case previousTrack = "PREVIOUS_TRACK"
    case noiseAmbientToggle = "NOISE_AMBIENT_TOGGLE"
    case noiseCycle = "NOISE_CYCLE"
    case voiceAssistant = "VOICE_ASSISTANT"

    var id: String { rawValue }

    var label: String {
        switch self {
        case .nothing: "Nothing"
        case .volumeUp: "Volume up"
        case .volumeDown: "Volume down"
        case .playPause: "Play / pause"
        case .nextTrack: "Next track"
        case .previousTrack: "Previous track"
        case .noiseAmbientToggle: "Noise cancelling ↔ ambient"
        case .noiseCycle: "Cancelling → ambient → off"
        case .voiceAssistant: "Siri"
        }
    }

    /// Actions that press a media key, which macOS allows only with Accessibility permission.
    var usesMediaKeys: Bool {
        switch self {
        case .volumeUp, .volumeDown, .playPause, .nextTrack, .previousTrack: true
        default: false
        }
    }
}

/// Left: volume and noise control. Right: what Sony's Playback function does.
private let defaultActions: [String: GestureAction] = [
    key(.left, .tap): .volumeUp,
    key(.left, .doubleTap): .volumeDown,
    key(.left, .tripleTap): .noiseAmbientToggle,
    key(.left, .hold): .nothing,
    key(.right, .tap): .playPause,
    key(.right, .doubleTap): .nextTrack,
    key(.right, .tripleTap): .previousTrack,
    key(.right, .hold): .voiceAssistant,
]

private func key(_ side: Side, _ gesture: Gesture) -> String { "\(side.rawValue).\(gesture.rawValue)" }

/// Persisted gesture mapping, touch lock and device choice (UserDefaults, like the Android prefs).
@MainActor
@Observable
final class AppSettings {
    @ObservationIgnored private let defaults: UserDefaults

    /// Speak the new mode when a gesture changes noise control.
    private(set) var announce: Bool
    /// Touch lock (rain): every touch is ignored.
    private(set) var locked: Bool
    private(set) var actions: [String: GestureAction]
    private(set) var launchAtLogin: Bool

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        defaults.register(defaults: ["announce": true])
        announce = defaults.bool(forKey: "announce")
        locked = defaults.bool(forKey: "locked")
        var loaded: [String: GestureAction] = [:]
        for side in Side.allCases {
            for gesture in Gesture.allCases {
                let k = key(side, gesture)
                if let raw = defaults.string(forKey: "action." + k), let action = GestureAction(rawValue: raw) {
                    loaded[k] = action
                }
            }
        }
        actions = loaded
        launchAtLogin = SMAppService.mainApp.status == .enabled
    }

    func action(_ side: Side, _ gesture: Gesture) -> GestureAction {
        let k = key(side, gesture)
        return actions[k] ?? defaultActions[k] ?? .nothing
    }

    func setAction(_ side: Side, _ gesture: Gesture, _ action: GestureAction) {
        let k = key(side, gesture)
        defaults.set(action.rawValue, forKey: "action." + k)
        actions[k] = action
    }

    var anyMediaKeyAction: Bool {
        Side.allCases.contains { side in Gesture.allCases.contains { action(side, $0).usesMediaKeys } }
    }

    func setAnnounce(_ enabled: Bool) {
        defaults.set(enabled, forKey: "announce")
        announce = enabled
    }

    func setLocked(_ value: Bool) {
        defaults.set(value, forKey: "locked")
        locked = value
    }

    func setLaunchAtLogin(_ enabled: Bool) throws {
        if enabled { try SMAppService.mainApp.register() } else { try SMAppService.mainApp.unregister() }
        launchAtLogin = SMAppService.mainApp.status == .enabled
    }

    /// Bluetooth address of the device the user picked; nil = choose automatically.
    var preferredDevice: String? {
        get { defaults.string(forKey: "device") }
        set { defaults.set(newValue, forKey: "device") }
    }

    /// Earbuds: touch layout (left, right, assistant) to restore on unlock; nil = nothing to restore.
    func savedLayout(_ device: String) -> (left: UInt8, right: UInt8, assistant: UInt8)? {
        guard let parts = defaults.string(forKey: "savedLayout:" + device)?.split(separator: ",").compactMap({ UInt8($0) }),
              parts.count == 3 else { return nil }
        return (parts[0], parts[1], parts[2])
    }

    func saveLayout(_ device: String, _ value: (left: UInt8, right: UInt8, assistant: UInt8)?) {
        if let value {
            defaults.set("\(value.left),\(value.right),\(value.assistant)", forKey: "savedLayout:" + device)
        } else {
            defaults.removeObject(forKey: "savedLayout:" + device)
        }
    }

    /// Over-ear: the lock turned this device's touch panel off and must turn it back on.
    func panelOffByLock(_ device: String) -> Bool { defaults.bool(forKey: "panelOff:" + device) }

    func setPanelOffByLock(_ device: String, _ off: Bool) { defaults.set(off, forKey: "panelOff:" + device) }

    /// Debug: accept raw commands from `XMControl --raw` (`defaults write app.xmcontrol debug -bool true`).
    var debug: Bool { defaults.bool(forKey: "debug") }
}
