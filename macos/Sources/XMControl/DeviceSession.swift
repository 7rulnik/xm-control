import Foundation
import IOBluetooth
import Observation
import XMProtocol

enum Status: Equatable {
    case idle
    /// The Bluetooth access prompt is open.
    case askingPermission
    case needsPermission
    case bluetoothOff
    case noDevice
    /// Paired, but not connected to this Mac right now (in the case, or only on another device).
    case notConnected
    /// Connected to this Mac, but another device took the control connection (the headphones keep
    /// only one). Never taken back by itself: only on Use here, or when the headphones reconnect.
    case inUseElsewhere
    case connecting
    case connected
    case failed(String)
}

struct Battery: Equatable {
    let level: Int
    let charging: Bool
}

struct DeviceInfo: Identifiable, Equatable {
    let address: String
    let name: String
    let connected: Bool
    var id: String { address }
}

struct DeviceState {
    var status: Status = .idle
    var deviceName: String?
    var deviceAddress: String?
    /// Over-ear headphones (WH-…): one battery, touch panel; else earbuds.
    var overEar = false
    /// Over-ear touch panel on/off; nil if unknown.
    var panelEnabled: Bool?
    /// Paired Sony devices to choose from.
    var devices: [DeviceInfo] = []
    /// Single battery (over-ear headphones).
    var battery: Battery?
    var left: Battery?
    var right: Battery?
    var caseBattery: Battery?
    var noise: NoiseControl?
    var touch: TouchModes?
    /// Touch-and-hold voice assistant code (ff = off); it needs a Playback sensor to live on.
    var assistant: UInt8?
    var voiceGuidance: Bool?
    var promptVolume: Int?
    var eqCaps: EqCapability?
    var eq: EqState?
    var eqHz: [Int]?
    var touchBusy = false
    var message: String?
    var lastGesture: String?

    /// The menu bar icon is there only while headphones are connected to this Mac, or while
    /// Bluetooth access is refused (nothing can connect until that is fixed, and the panel says how).
    var showsInMenuBar: Bool {
        switch status {
        case .connecting, .connected, .needsPermission, .inUseElsewhere: true
        // The device list isn't refreshed once Bluetooth is off or not yet allowed.
        case .bluetoothOff, .askingPermission, .noDevice: false
        // Also when the chosen device isn't connected but another one is, to switch to it.
        case .idle, .notConnected, .failed: devices.contains(where: \.connected)
        }
    }

    /// For the menu bar: the one battery, or the lower earbud.
    var menuBarBattery: Int? {
        guard status == .connected else { return nil }
        if let battery { return battery.level }
        return [left, right].compactMap { $0?.level }.min()
    }
}

extension Notification.Name {
    /// Debug: raw payload from `XMControl --raw` (object: hex string).
    static let xmRaw = Notification.Name("app.xmcontrol.raw")
    /// Debug: switch device by name or address (object: query).
    static let xmDevice = Notification.Name("app.xmcontrol.device")
}

/// The one control connection to the headphones. The app lives in the menu bar, so it is always
/// held: it reconnects by itself whenever the headphones come back.
@MainActor
@Observable
final class DeviceSession {
    static let assistantOff: UInt8 = 0xff
    private static let assistantPhone: UInt8 = 0x30

    private(set) var state = DeviceState()
    let settings: AppSettings

    @ObservationIgnored private let watcher = BluetoothWatcher()
    @ObservationIgnored private let announcer = Announcer()
    @ObservationIgnored private let wake = WakeSignal()
    @ObservationIgnored private var loopTask: Task<Void, Never>?
    @ObservationIgnored private var link: SonyLink?
    @ObservationIgnored private var noiseFormat: NoiseFormat?
    @ObservationIgnored private var oldProtocol = false
    /// A gesture changed noise control; announce the headphones' confirmation if it comes before this.
    @ObservationIgnored private var announceUntil: ContinuousClock.Instant?
    @ObservationIgnored private var debugObservers: [NSObjectProtocol] = []
    /// `--dump`: read only, no gestures, no lock.
    @ObservationIgnored private var dumpMode = false
    /// Headphones another device took the control connection from; left alone until asked or until
    /// they disconnect from this Mac.
    @ObservationIgnored private var yielded: String?
    /// Counts [connectHere] calls, so a request made while a lost link is being checked wins.
    @ObservationIgnored private var connectRequests = 0

    init(settings: AppSettings) {
        self.settings = settings
    }

    func start() {
        guard loopTask == nil else { return }
        watcher.onChange = { [weak self] in self?.poke() }
        watcher.start()
        if settings.debug { listenForDebugCommands() }
        loopTask = Task { [weak self] in await self?.loop() }
    }

    /// Bluetooth told us something changed: worth trying again, unless another device has the
    /// headphones.
    func poke() {
        refreshDevices()
        wake.poke()
    }

    /// Asked for on this Mac (Retry, Use here): connect, taking the control connection back from
    /// another device if it has it.
    func connectHere() {
        yielded = nil
        connectRequests += 1
        poke()
    }

    /// Devices for the picker: the ones connected to this Mac now, plus the one in use or chosen.
    /// Old pairings stay hidden until they connect.
    func refreshDevices() {
        guard watcher.availability.usable else { return }
        let keep = Set([state.deviceAddress, settings.preferredDevice].compactMap { $0 })
        let devices = DeviceFinder.candidates().compactMap { device -> DeviceInfo? in
            let address = DeviceFinder.address(device)
            let connected = device.isConnected()
            guard connected || keep.contains(address) else { return nil }
            return DeviceInfo(address: address, name: DeviceFinder.displayName(device), connected: connected)
        }
        if devices != state.devices { state.devices = devices }
    }

    /// The menu opened: retry if disconnected, else refresh the battery (it isn't always pushed).
    func menuOpened() {
        if dumpMode { return }
        refreshDevices()
        switch state.status {
        case .connected:
            if oldProtocol {
                send(Requests.batteryV1(0x00))
            } else if state.overEar {
                send(Requests.singleBattery())
            } else {
                send(Requests.budsBattery())
                send(Requests.caseBattery())
            }
        case .connecting:
            break
        default:
            wake.poke() // not a takeover: Use here is
        }
    }

    // MARK: Connection loop

    private func loop() async {
        var failures = 0
        while !Task.isCancelled {
            wake.reset() // drop stale pokes
            if await runOnce() { failures = 0 } else { failures += 1 }
            Log.info("status: \(state.status) (bluetooth \(watcher.availability), failures \(failures))")
            // Come back on a Bluetooth event, or poll slowly as a fallback.
            let wait: Duration = failures == 0 ? .seconds(2) : failures <= 3 ? .seconds(10) : .seconds(300)
            await wake.wait(timeout: wait)
        }
    }

    /// One connection attempt and session. Returns true if it got connected at all.
    private func runOnce() async -> Bool {
        switch watcher.availability {
        case .undetermined:
            state.status = .askingPermission // the watcher pokes once it is answered
            return false
        case .unauthorized:
            state.status = .needsPermission
            return false
        case .off:
            state.status = .bluetoothOff
            return false
        case .on, .unknown:
            break
        }
        refreshDevices()
        guard let device = DeviceFinder.find(preferred: settings.preferredDevice) else {
            state.status = .noDevice
            return false
        }
        prepare(for: device)
        let address = DeviceFinder.address(device)
        guard device.isConnected() else {
            if yielded == address { yielded = nil } // the next time they connect, they're ours again
            state.status = .notConnected
            return false
        }
        if yielded == address {
            state.status = .inUseElsewhere
            return false
        }
        state.status = .connecting
        state.message = nil

        let link = SonyLink(device: device)
        self.link = link
        let listener = link.addListener { [weak self] in self?.onEvent($0) }
        var connected = false
        do {
            try await link.open()
            connected = true
            state.status = .connected
            if settings.announce { announcer.warmUp() }
            try await readAll(link)
            try await applyLock(link, announce: false)
            if case .lost(let why)? = await link.closed.wait() {
                Log.info("link lost: \(why)")
                state.status = .notConnected
                if await takenByAnotherDevice(device) {
                    Log.info("another device has the control connection: not taking it back")
                    yielded = address
                    state.status = .inUseElsewhere
                }
            }
        } catch {
            if !Task.isCancelled {
                Log.info("session failed: \(error.localizedDescription)")
                state.status = .failed(error.localizedDescription)
            }
        }
        link.removeListener(listener)
        link.close()
        if self.link === link { self.link = nil }
        return connected
    }

    /// The headphones keep one control connection and close ours when another device opens one.
    /// If they are still connected to this Mac a moment later, that is what happened: powering off
    /// drops the Bluetooth link too, within a second or so.
    private func takenByAnotherDevice(_ device: IOBluetoothDevice) async -> Bool {
        let requests = connectRequests
        try? await Task.sleep(for: .seconds(3))
        return requests == connectRequests && device.isConnected()
    }

    private func prepare(for device: IOBluetoothDevice) {
        let address = DeviceFinder.address(device)
        if state.deviceAddress != address {
            noiseFormat = nil
            state = DeviceState(devices: state.devices, lastGesture: state.lastGesture)
        }
        state.deviceName = DeviceFinder.displayName(device)
        state.deviceAddress = address
        state.overEar = isOverEar(device.name)
    }

    private func readAll(_ link: SonyLink) async throws {
        if link.oldProtocol { try await startOldProtocol(link) } else { try await startNewProtocol(link) }
    }

    /// Old protocol (WH-1000XM3): only what is known to be safe.
    private func startOldProtocol(_ link: SonyLink) async throws {
        oldProtocol = true
        try await link.send(Requests.batteryV1(0x00))
        noiseFormat = .v1Plain
        try await link.send(Requests.getNoiseControl(kind: 0x02))
        // No capability query on the old protocol: Clear Bass + 5 bands is fixed.
        state.eqCaps = .v1
        state.eqHz = EqCapability.v1Hz
        try await link.send(Requests.getEq(type: 0x01))
        try await link.send(Requests.getPanel(old: true))
    }

    private func startNewProtocol(_ link: SonyLink) async throws {
        oldProtocol = false
        if state.overEar {
            try await link.send(Requests.singleBattery())
            try await link.send(Requests.getPanel())
        } else {
            try await link.send(Requests.budsBattery())
            try await link.send(Requests.caseBattery())
            try await link.send(Requests.getTouchModes())
        }
        try await link.send(Requests.getVoiceAssistant())
        try await link.send(Requests.getVoiceGuidance())
        try await link.send(Requests.getPromptVolume())
        try await probeNoiseControl(link)
        try await probeEqualizer(link)
    }

    /// Asks with each known variant until the headphones answer one; the answer fixes the format.
    private func probeNoiseControl(_ link: SonyLink) async throws {
        var candidates: [NoiseFormat] = []
        for format in [noiseFormat].compactMap({ $0 }) + NoiseFormat.candidates(overEar: state.overEar)
        where !candidates.contains(format) {
            candidates.append(format)
        }
        for format in candidates {
            let reply = link.expect { if case .noise = $0 { true } else { nil } }
            defer { reply.cancel() }
            try await link.send(Requests.getNoiseControl(kind: format.kind))
            if await reply.wait(timeout: .seconds(1)) != nil { return }
        }
        Log.info("headphones answered no noise-control variant")
    }

    /// Asks which equalizer the device has (type 04 on the XM6, 00 on older models), then its state.
    private func probeEqualizer(_ link: SonyLink) async throws {
        for type: UInt8 in [0x04, 0x00] {
            let reply = link.expect { if case .eqCaps = $0 { true } else { nil } }
            defer { reply.cancel() }
            try await link.send(Requests.getEqCapability(type: type))
            if await reply.wait(timeout: .seconds(1)) != nil {
                try await link.send(Requests.getEqFrequencies(type: type))
                try await link.send(Requests.getEq(type: type))
                return
            }
        }
    }

    // MARK: Events

    private func onEvent(_ event: Event) {
        switch event {
        case let .earbudsBattery(left, leftCharging, right, rightCharging):
            state.left = left > 0 ? Battery(level: left, charging: leftCharging) : nil
            state.right = right > 0 ? Battery(level: right, charging: rightCharging) : nil
        case let .singleBattery(level, charging):
            state.battery = Battery(level: level, charging: charging)
        case let .caseBattery(level, charging):
            state.caseBattery = level > 0 ? Battery(level: level, charging: charging) : nil
        case let .noise(control, format):
            noiseFormat = format
            state.noise = control
            if let until = announceUntil, ContinuousClock.now < until {
                announceUntil = nil
                if settings.announce { announcer.say(spoken(control.mode)) }
            }
        case .touch(let modes):
            state.touch = modes
        case .assistant(let code):
            state.assistant = code
        case .panelState(let enabled):
            state.panelEnabled = enabled
        case .eqCaps(let caps):
            state.eqCaps = caps
        case .eq(let eq):
            state.eq = eq
        case .eqFrequencies(_, let hz):
            state.eqHz = hz
        case .voiceGuidance(let enabled):
            state.voiceGuidance = enabled
        case .promptVolume(let volume):
            state.promptVolume = volume
        case let .key(side, gesture):
            onGesture(side, gesture)
        case .initReply, .other:
            break
        }
    }

    /// Only gestures on a sensor set to None are ours; the others already did their firmware action.
    private func onGesture(_ side: Side, _ gesture: Gesture) {
        if dumpMode { return }
        let sideName = side == .left ? "Left" : "Right"
        let gestureName = switch gesture {
        case .tap: "tap"
        case .doubleTap: "double tap"
        case .tripleTap: "triple tap"
        case .hold: "hold"
        }
        if settings.locked {
            Log.info("gesture \(side) \(gesture) ignored: locked")
            state.lastGesture = "\(sideName) \(gestureName) ignored (locked)"
            return
        }
        guard isFreeGesture(side, gesture) else { return }
        let action = settings.action(side, gesture)
        Log.info("gesture \(side) \(gesture) -> \(action)")
        GestureActions.perform(action, session: self)
        state.lastGesture = "\(sideName) \(gestureName) → \(action.label)"
    }

    /// Gestures the firmware does nothing with, so the app may act on them. Earbuds: any gesture on a
    /// sensor set to None. Over-ear: only touch-and-hold, and only while the assistant is off.
    private func isFreeGesture(_ side: Side, _ gesture: Gesture) -> Bool {
        if state.overEar { return gesture == .hold && state.assistant == Self.assistantOff }
        guard let touch = state.touch else { return false }
        return (side == .left ? touch.left : touch.right) == .unassigned
    }

    // MARK: Commands

    func setNoise(_ control: NoiseControl) {
        guard let format = noiseFormat else { return }
        state.noise = control // optimistic; the headphones echo the real value
        send(Requests.setNoiseControl(control, format: format))
    }

    /// Used by gestures: switches mode and announces the result once the headphones confirm it.
    func changeNoise(_ next: (NoiseMode) -> NoiseMode) {
        guard var current = state.noise else { return }
        announceUntil = .now + .seconds(2)
        current.mode = next(current.mode)
        setNoise(current)
    }

    private func spoken(_ mode: NoiseMode) -> String {
        switch mode {
        case .noiseCancelling: "Noise cancelling"
        case .ambient: "Ambient sound"
        case .off: "Noise control off"
        }
    }

    func setTouch(left: TouchFunction, right: TouchFunction) {
        guard let link else { return }
        state.touchBusy = true
        state.message = nil
        Task {
            do {
                let accepted = try await applyTouch(link, left: left.rawValue, right: right.rawValue)
                state.touchBusy = false
                state.message = accepted ? nil : "The earbuds didn't accept this combination"
            } catch {
                state.touchBusy = false
                state.message = error.localizedDescription
            }
        }
    }

    /// Sets the touch layout and waits for the earbuds' answer. Returns whether they took it.
    private func applyTouch(_ link: SonyLink, left: UInt8, right: UInt8) async throws -> Bool {
        // The firmware refuses layouts without Playback while touch-and-hold assistant is on
        // (the assistant lives on the Playback sensor), so switch the assistant off first.
        let playback = TouchFunction.playback.rawValue
        if left != playback && right != playback && state.assistant != Self.assistantOff {
            try await setAssistantAndWait(link, Self.assistantOff)
        }
        let echo = link.expect { if case .touch(let modes) = $0 { modes } else { nil } }
        defer { echo.cancel() }
        try await link.send(Requests.setTouchModes(left: left, right: right))
        let reported = await echo.wait(timeout: .milliseconds(2500))
        if reported == nil { try await link.send(Requests.getTouchModes()) }
        return reported?.leftCode == left && reported?.rightCode == right
    }

    /// Touch lock for rain: the app ignores all gestures, and any sensor the firmware would act on
    /// is switched to None for the duration (over-ear: the touch panel is switched off).
    /// The previous layout comes back on unlock.
    func setLocked(_ locked: Bool) {
        guard settings.locked != locked else { return }
        settings.setLocked(locked)
        // Not connected: the layout part is applied on the next connection.
        guard let link, state.status == .connected else { return }
        Task {
            do {
                try await applyLock(link, announce: true)
            } catch {
                state.message = error.localizedDescription
            }
        }
    }

    private func applyLock(_ link: SonyLink, announce: Bool) async throws {
        let locked = settings.locked
        guard let address = state.deviceAddress else { return }
        if state.overEar {
            // The panel off is a firmware lock: no touch does anything, and none is reported.
            if locked && state.panelEnabled == true {
                if try await setPanelAndWait(link, enabled: false) { settings.setPanelOffByLock(address, true) }
            } else if !locked && settings.panelOffByLock(address) {
                if try await setPanelAndWait(link, enabled: true) { settings.setPanelOffByLock(address, false) }
            }
        } else {
            let none = TouchFunction.unassigned.rawValue
            if locked {
                // nil unless the device reported an earbud touch layout
                if let touch = state.touch, touch.leftCode != none || touch.rightCode != none {
                    settings.saveLayout(address, (touch.leftCode, touch.rightCode, state.assistant ?? Self.assistantOff))
                    _ = try await applyTouch(link, left: none, right: none)
                }
            } else if state.touch != nil, let saved = settings.savedLayout(address) {
                if try await applyTouch(link, left: saved.left, right: saved.right), saved.assistant != Self.assistantOff {
                    try await setAssistantAndWait(link, saved.assistant)
                }
                settings.saveLayout(address, nil)
            }
        }
        if announce && settings.announce {
            announcer.say(locked ? "Touch locked" : "Touch unlocked")
        }
    }

    func setEqPreset(_ preset: UInt8) {
        guard let caps = state.eqCaps else { return }
        send(Requests.setEqPreset(type: caps.type, preset: preset))
    }

    /// Any band change makes the curve Manual, as in Sony's app.
    func setEqBands(_ values: [Int]) {
        guard let caps = state.eqCaps else { return }
        let clamped = values.map { min(max($0, 0), caps.steps - 1) }
        state.eq = EqState(type: caps.type, preset: caps.manualCode, bands: clamped)
        send(Requests.setEqBands(type: caps.type, values: clamped, manualCode: caps.manualCode))
    }

    func setVoiceGuidance(_ enabled: Bool) {
        state.voiceGuidance = enabled
        send(Requests.setVoiceGuidance(enabled))
    }

    func setPromptVolume(_ volume: Int) {
        state.promptVolume = volume
        send(Requests.setPromptVolume(volume))
    }

    /// Turns touch-and-hold voice assistant on (the source's assistant) or off.
    func setAssistant(_ enabled: Bool) {
        guard let link else { return }
        Task {
            do {
                try await setAssistantAndWait(link, enabled ? Self.assistantPhone : Self.assistantOff)
            } catch {
                state.message = error.localizedDescription
            }
        }
    }

    /// Switch to another paired Sony device; the session reconnects to it.
    func selectDevice(_ address: String) {
        guard address != state.deviceAddress else { return }
        settings.preferredDevice = address
        link?.close()
        connectHere()
    }

    private func setPanelAndWait(_ link: SonyLink, enabled: Bool) async throws -> Bool {
        let echo = link.expect { if case .panelState(let on) = $0 { on } else { nil } }
        defer { echo.cancel() }
        try await link.send(Requests.setPanel(enabled: enabled, old: oldProtocol))
        return await echo.wait(timeout: .seconds(2)) == enabled
    }

    private func setAssistantAndWait(_ link: SonyLink, _ code: UInt8) async throws {
        let echo = link.expect { if case .assistant = $0 { true } else { nil } }
        defer { echo.cancel() }
        try await link.send(Requests.setVoiceAssistant(code))
        _ = await echo.wait(timeout: .seconds(2))
    }

    private func send(_ request: Request) {
        guard let link else { return }
        Task {
            do {
                try await link.send(request)
            } catch {
                state.message = error.localizedDescription
            }
        }
    }

    // MARK: Debug

    private func listenForDebugCommands() {
        let center = DistributedNotificationCenter.default()
        debugObservers.append(center.addObserver(forName: .xmRaw, object: nil, queue: .main) { [weak self] note in
            let hex = note.object as? String
            MainActor.assumeIsolated { if let hex { self?.debugSend(hex) } }
        })
        debugObservers.append(center.addObserver(forName: .xmDevice, object: nil, queue: .main) { [weak self] note in
            let query = note.object as? String
            MainActor.assumeIsolated { if let query { self?.selectDevice(matching: query) } }
        })
        Log.info("debug commands enabled")
    }

    /// Debug: pick a paired Sony device by address or by part of its name.
    private func selectDevice(matching query: String) {
        guard let match = Self.device(matching: query) else {
            Log.info("debug: no paired Sony device matches '\(query)'")
            return
        }
        selectDevice(DeviceFinder.address(match))
    }

    private static func device(matching query: String) -> IOBluetoothDevice? {
        let address = DeviceFinder.normalize(query)
        return DeviceFinder.candidates().first {
            DeviceFinder.address($0) == address || DeviceFinder.displayName($0).localizedCaseInsensitiveContains(query)
        }
    }

    /// Debug: send a raw payload (hex; "2:" prefix for COMMAND_2). Replies show up in the log.
    /// Factory reset (f8 09) and power (24) are refused.
    func debugSend(_ input: String) {
        let command2 = input.hasPrefix("2:")
        guard let payload = bytes(hex: command2 ? String(input.dropFirst(2)) : input) else {
            Log.info("raw: bad hex '\(input)'")
            return
        }
        if payload.starts(with: [0xf8, 0x09]) || payload.first == 0x24 {
            Log.info("raw: refusing \(payload.hex) (factory reset / power)")
            return
        }
        guard let link, state.status == .connected else {
            Log.info("raw: not connected (\(state.status))")
            return
        }
        let type: MessageType = command2 ? .command2 : .command1
        Task {
            do {
                try await link.send(Request(type: type, payload: payload, label: "raw \(type)"))
            } catch {
                Log.info("raw: \(error.localizedDescription)")
            }
        }
    }

    /// `--dump`: connect once, read everything, print it, disconnect. Changes nothing on the device.
    func dump(query: String?) async -> Int32 {
        dumpMode = true
        Log.echo = true
        let candidates = DeviceFinder.candidates()
        print("Paired Sony devices:")
        for d in candidates {
            let service = SonyLink.serviceRecord(d).map { $0.old ? "v1" : "v2" } ?? "no cached service record"
            print("  \(DeviceFinder.displayName(d))  \(DeviceFinder.address(d))  \(d.isConnected() ? "connected" : "not connected")  \(service)")
        }
        let device = query.map { Self.device(matching: $0) } ?? DeviceFinder.find(preferred: settings.preferredDevice)
        guard let device else {
            print("No matching paired Sony headphones.")
            return 1
        }
        prepare(for: device)
        guard device.isConnected() else {
            print("\(DeviceFinder.displayName(device)) is not connected to this Mac.")
            return 1
        }
        print("Talking to \(DeviceFinder.displayName(device))…")
        let link = SonyLink(device: device)
        self.link = link
        link.addListener { [weak self] in self?.onEvent($0) }
        do {
            try await link.open()
            state.status = .connected
            try await readAll(link)
            try? await Task.sleep(for: .seconds(1)) // late replies
        } catch {
            print("Failed: \(error.localizedDescription)")
            link.close()
            return 1
        }
        link.close()
        print("")
        print(summary(protocolName: link.oldProtocol ? "v1" : "v2"))
        return 0
    }

    /// `--snapshot`: render layouts for states the connected device can't show.
    func overrideStateForSnapshot(_ change: (inout DeviceState) -> Void) {
        change(&state)
    }

    private func summary(protocolName: String) -> String {
        let s = state
        func battery(_ b: Battery?) -> String { b.map { "\($0.level)%\($0.charging ? " (charging)" : "")" } ?? "–" }
        var lines = ["\(s.deviceName ?? "?")  \(s.overEar ? "over-ear" : "earbuds"), protocol \(protocolName)"]
        if s.overEar {
            lines.append("Battery: \(battery(s.battery))")
        } else {
            lines.append("Battery: L \(battery(s.left))  R \(battery(s.right))  case \(battery(s.caseBattery))")
        }
        if let n = s.noise {
            lines.append("Noise control: \(n.mode), ambient level \(n.ambientLevel), focus on voice \(n.focusOnVoice ? "on" : "off")")
        }
        if let eq = s.eq {
            lines.append("Equalizer: \(EqPresets.name(eq.preset)), bands \(eq.bands.map(String.init).joined(separator: " "))")
        }
        if let hz = s.eqHz { lines.append("Band frequencies: \(hz.map(String.init).joined(separator: " "))") }
        if let t = s.touch { lines.append("Touch: left \(t.left.map { "\($0)" } ?? "?"), right \(t.right.map { "\($0)" } ?? "?")") }
        if let p = s.panelEnabled { lines.append("Touch panel: \(p ? "on" : "off")") }
        if let a = s.assistant { lines.append(String(format: "Touch-and-hold assistant: %02x%@", a, a == Self.assistantOff ? " (off)" : "")) }
        if let g = s.voiceGuidance { lines.append("Voice guidance: \(g ? "on" : "off")") }
        if let v = s.promptVolume { lines.append("Prompt volume: \(v)") }
        return lines.joined(separator: "\n")
    }
}
