import AppKit
import SwiftUI
import XMProtocol

struct MenuBarLabel: View {
    let session: DeviceSession

    var body: some View {
        let s = session.state
        let symbol = session.settings.locked ? "lock.fill" : (s.overEar ? "headphones" : "earbuds")
        if let level = s.menuBarBattery {
            HStack(spacing: 3) {
                Image(systemName: symbol)
                Text("\(level)%")
            }
        } else {
            Image(systemName: symbol)
        }
    }
}

/// The menu bar panel: the controls you reach for while listening.
struct MenuView: View {
    let session: DeviceSession
    @Environment(\.openWindow) private var openWindow

    var body: some View {
        let s = session.state
        VStack(alignment: .leading, spacing: 14) {
            HeaderView(session: session)
            if s.status == .connected {
                if let noise = s.noise {
                    NoiseSection(noise: noise, session: session)
                }
                if let caps = s.eqCaps, let eq = s.eq {
                    EqualizerSection(caps: caps, eq: eq, hz: s.eqHz, session: session)
                }
                if let touch = s.touch {
                    TouchSection(touch: touch, state: s, locked: session.settings.locked, session: session)
                }
            }
            SwitchRow(
                "Touch lock",
                subtitle: session.settings.locked ? "Every touch is ignored." : "For rain or a hood: ignore every touch.",
                isOn: Binding(get: { session.settings.locked }, set: { session.setLocked($0) })
            )
            if let last = s.lastGesture {
                Text("Last gesture: \(last)").font(.caption).foregroundStyle(.secondary)
            }
            if let message = s.message {
                Text(message).font(.caption).foregroundStyle(.red)
            }
            Divider()
            HStack {
                Button("Settings…") {
                    openWindow(id: "settings")
                    NSApp.activate()
                }
                Spacer()
                Button("Quit XM Control") { NSApp.terminate(nil) }
            }
            .buttonStyle(.borderless)
        }
        .padding(16)
        .frame(width: 340)
        .modifier(FitWindowToContent())
        .onAppear { session.menuOpened() }
    }
}

private struct HeaderView: View {
    let session: DeviceSession

    var body: some View {
        let s = session.state
        HStack(alignment: .center, spacing: 10) {
            Image(systemName: s.overEar ? "headphones" : "earbuds")
                .font(.system(size: 24))
                .frame(width: 32)
                .foregroundStyle(s.status == .connected ? .primary : .secondary)
            VStack(alignment: .leading, spacing: 2) {
                DevicePicker(session: session)
                StatusLine(session: session)
            }
            Spacer(minLength: 0)
        }
    }
}

private struct DevicePicker: View {
    let session: DeviceSession

    var body: some View {
        let s = session.state
        let title = s.deviceName ?? "Sony headphones"
        if s.devices.count > 1 {
            Menu {
                ForEach(s.devices) { device in
                    Button(device.name + (device.connected ? "  · connected" : "")) {
                        session.selectDevice(device.address)
                    }
                }
            } label: {
                Text("\(title) \(Image(systemName: "chevron.down"))").font(.headline).lineLimit(1).truncationMode(.middle)
            }
            .menuStyle(.borderlessButton)
            .menuIndicator(.hidden)
        } else {
            Text(title).font(.headline).lineLimit(1).truncationMode(.middle)
        }
    }
}

private struct StatusLine: View {
    let session: DeviceSession

    var body: some View {
        let s = session.state
        Group {
            switch s.status {
            case .connected:
                Text(batteryText(s)).monospacedDigit()
            case .idle, .connecting:
                HStack(spacing: 6) {
                    ProgressView().controlSize(.mini)
                    Text("Connecting…")
                }
            case .askingPermission:
                Text("Allow Bluetooth access in the dialog to connect.")
            case .needsPermission:
                VStack(alignment: .leading, spacing: 4) {
                    Text("XM Control needs Bluetooth access.")
                    Button("Open Privacy Settings") {
                        if let url = URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_Bluetooth") {
                            NSWorkspace.shared.open(url)
                        }
                    }
                    .controlSize(.small)
                }
            case .bluetoothOff:
                Text("Bluetooth is off.")
            case .noDevice:
                retry("No paired Sony headphones found.")
            case .notConnected:
                retry("Not connected to this Mac.")
            case .inUseElsewhere:
                retry("Another device is using the controls.", button: "Use here")
            case .failed(let reason):
                retry("Couldn't connect: \(reason)")
            }
        }
        .font(.callout)
        .foregroundStyle(.secondary)
    }

    private func retry(_ text: String, button: String = "Retry") -> some View {
        HStack(alignment: .firstTextBaseline) {
            Text(text).fixedSize(horizontal: false, vertical: true)
            Button(button) { session.connectHere() }.controlSize(.small)
        }
    }

    private func batteryText(_ s: DeviceState) -> String {
        func label(_ name: String, _ b: Battery?) -> String? {
            b.map { "\(name) \($0.level)%\($0.charging ? " ⚡" : "")" }
        }
        let parts = [label("Battery", s.battery), label("L", s.left), label("R", s.right), label("Case", s.caseBattery)]
            .compactMap { $0 }
        return parts.isEmpty ? "Battery: …" : parts.joined(separator: "   ")
    }
}

private struct NoiseSection: View {
    let noise: NoiseControl
    let session: DeviceSession

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            SectionTitle("Noise control")
            Picker("Noise control", selection: Binding(get: { noise.mode }, set: { update { $0.mode = $1 }($0) })) {
                Text("Cancelling").tag(NoiseMode.noiseCancelling)
                Text("Ambient").tag(NoiseMode.ambient)
                Text("Off").tag(NoiseMode.off)
            }
            .pickerStyle(.segmented)
            .labelsHidden()
            if noise.mode == .ambient {
                StepSlider("Ambient level", value: noise.ambientLevel, range: 1...20) { level in
                    update { $0.ambientLevel = $1 }(level)
                }
                SwitchRow(
                    "Focus on voice",
                    isOn: Binding(get: { noise.focusOnVoice }, set: { update { $0.focusOnVoice = $1 }($0) })
                )
            }
        }
    }

    private func update<V>(_ change: @escaping (inout NoiseControl, V) -> Void) -> (V) -> Void {
        { value in
            var next = noise
            change(&next, value)
            session.setNoise(next)
        }
    }
}

private struct EqualizerSection: View {
    let caps: EqCapability
    let eq: EqState
    let hz: [Int]?
    let session: DeviceSession
    @AppStorage("showEqBands") private var showBands = false

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                SectionTitle("Equalizer")
                Spacer()
                Picker("Preset", selection: Binding(get: { eq.preset }, set: { session.setEqPreset($0) })) {
                    ForEach(presets, id: \.self) { code in
                        Text(EqPresets.name(code)).tag(code)
                    }
                }
                .labelsHidden()
                .fixedSize()
            }
            DisclosureGroup("Bands", isExpanded: $showBands) {
                VStack(alignment: .leading, spacing: 0) {
                    ForEach(Array(eq.bands.enumerated()), id: \.offset) { i, value in
                        EqBandRow(label: bandLabel(hz.flatMap { i < $0.count ? $0[i] : nil }), value: value, caps: caps) { v in
                            var bands = eq.bands
                            bands[i] = v
                            session.setEqBands(bands)
                        }
                    }
                    if eq.preset != caps.manualCode {
                        Text("Moving a band switches to Manual.")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .padding(.top, 4)
                    }
                }
                .padding(.top, 4)
            }
            .font(.callout)
        }
    }

    /// The device's presets, plus the current one if it isn't listed (Manual on the old protocol).
    private var presets: [UInt8] {
        caps.presets.contains(eq.preset) ? caps.presets : caps.presets + [eq.preset]
    }

    private func bandLabel(_ hz: Int?) -> String {
        guard let hz else { return "" }
        if hz == 0 { return "Bass" } // Clear Bass on the old protocol
        if hz > 1000 && hz % 1000 != 0 { return String(format: "%.1fk", Double(hz) / 1000) }
        if hz >= 1000 { return "\(hz / 1000)k" }
        return "\(hz)"
    }
}

private struct EqBandRow: View {
    let label: String
    let value: Int
    let caps: EqCapability
    let onCommit: (Int) -> Void
    @State private var draft: Double?

    var body: some View {
        let current = draft.map { Int($0.rounded()) } ?? value
        let offset = current - caps.flat
        HStack(spacing: 8) {
            Text(label)
                .font(.caption.monospacedDigit())
                .frame(width: 34, alignment: .trailing)
            Slider(
                value: Binding(get: { draft ?? Double(value) }, set: { draft = $0 }),
                in: 0...Double(caps.steps - 1),
                step: 1
            ) { editing in
                guard !editing, let d = draft else { return }
                draft = nil
                let v = Int(d.rounded())
                if v != value { onCommit(v) }
            }
            .controlSize(.mini)
            Text(offset > 0 ? "+\(offset)" : "\(offset)")
                .font(.caption.monospacedDigit())
                .frame(width: 24, alignment: .trailing)
        }
    }
}

private struct TouchSection: View {
    let touch: TouchModes
    let state: DeviceState
    let locked: Bool
    let session: DeviceSession

    var body: some View {
        let enabled = !state.touchBusy && !locked
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                SectionTitle("Touch controls")
                Spacer()
                if state.touchBusy { ProgressView().controlSize(.small) }
            }
            if locked {
                Caption("Locked: both earbuds are set to None until you unlock.")
            }
            TouchRow(side: "Left", current: touch.left, raw: touch.leftCode, enabled: enabled) {
                session.setTouch(left: $0, right: touch.right ?? .playback)
            }
            TouchRow(side: "Right", current: touch.right, raw: touch.rightCode, enabled: enabled) {
                session.setTouch(left: touch.left ?? .noiseControl, right: $0)
            }
            if touch.left == .playback || touch.right == .playback {
                SwitchRow(
                    "Hold Playback earbud for assistant",
                    isOn: Binding(
                        get: { state.assistant.map { $0 != DeviceSession.assistantOff } ?? false },
                        set: { session.setAssistant($0) }
                    ),
                    disabled: !enabled || state.assistant == nil
                )
            } else {
                Caption("No earbud has Playback, so touch-and-hold for the assistant is off.")
            }
            Caption("Custom: the earbud's taps run your own actions (Settings).")
        }
    }
}

private struct TouchRow: View {
    let side: String
    let current: TouchFunction?
    let raw: UInt8
    let enabled: Bool
    let onSelect: (TouchFunction) -> Void

    var body: some View {
        HStack {
            Text(side).frame(width: 40, alignment: .leading)
            Picker(side, selection: Binding(get: { current }, set: { if let f = $0, f != current { onSelect(f) } })) {
                Text("Noise").tag(TouchFunction?.some(.noiseControl))
                Text("Playback").tag(TouchFunction?.some(.playback))
                Text("Custom").tag(TouchFunction?.some(.unassigned))
            }
            .pickerStyle(.segmented)
            .labelsHidden()
            .disabled(!enabled)
        }
        if current == nil {
            Caption(String(format: "\(side): unknown function 0x%02x", raw))
        }
    }
}
