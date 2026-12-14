import Foundation

/// RFCOMM service of the Sony control protocol. V2: WF-1000XM4/XM5, WH-1000XM5/XM6, LinkBuds.
/// V1 (older): WH-1000XM3 and earlier; same framing, different commands.
public enum SonyService {
    public static let uuidV2 = UUID(uuidString: "956C7B26-D49A-4BA8-B03F-B17D393CB6E2")!
    public static let uuidV1 = UUID(uuidString: "96CC203E-5068-46AD-B32D-E316F5E069BA")!
}

public struct Request: Sendable, CustomStringConvertible {
    public let type: MessageType
    public let payload: [UInt8]
    public let label: String

    public init(type: MessageType, payload: [UInt8], label: String) {
        self.type = type
        self.payload = payload
        self.label = label
    }

    public var description: String { "\(label) \(payload.hex)" }
}

public enum NoiseMode: Sendable, Hashable, CaseIterable {
    case noiseCancelling, ambient, off
}

public struct NoiseControl: Equatable, Sendable {
    public var mode: NoiseMode
    public var focusOnVoice: Bool
    /// Ambient sound level, 0..20.
    public var ambientLevel: Int

    public init(mode: NoiseMode, focusOnVoice: Bool, ambientLevel: Int) {
        self.mode = mode
        self.focusOnVoice = focusOnVoice
        self.ambientLevel = ambientLevel
    }
}

/// Models differ in which variant of the noise-control command they answer and in its layout:
/// 0x15/0x17 `kind 01 on ambient [wind] focus level` (WF-1000XM5: 0x17), or the longer 0x19
/// `19 01 on ambient focus level 00 00` (WH-1000XM6). Learned from the device's reply.
public struct NoiseFormat: Hashable, Sendable {
    public let kind: UInt8
    public let windByte: Bool
    public let long: Bool
    public let v1: Bool

    public init(kind: UInt8, windByte: Bool, long: Bool = false, v1: Bool = false) {
        self.kind = kind
        self.windByte = windByte
        self.long = long
        self.v1 = v1
    }

    /// Old protocol (WH-1000XM3): `66 02` → `67 02 on wind mode 01 focus level`.
    public static let v1Plain = NoiseFormat(kind: 0x02, windByte: false, v1: true)
    /// Old protocol with the wind layout (wind = 02, mode 0 ambient / 1 wind / 2 NC), as the XM3 reports.
    public static let v1Wind = NoiseFormat(kind: 0x02, windByte: true, v1: true)

    /// In asking order. Over-ear WH-1000XM6 answers 0x17 with zeros, so it asks 0x19 first.
    public static func candidates(overEar: Bool) -> [NoiseFormat] {
        overEar
            ? [NoiseFormat(kind: 0x19, windByte: false, long: true), NoiseFormat(kind: 0x17, windByte: false)]
            : [NoiseFormat(kind: 0x17, windByte: false), NoiseFormat(kind: 0x15, windByte: false)]
    }
}

/// Equalizer as the device describes it (`50 type 01` → `51 type bands steps n [code namelen name]…`).
/// WH-1000XM6: type 04, 10 bands, 13 steps (6 = flat), presets 00 30 31 32 33 20 a0 a1 a2.
public struct EqCapability: Equatable, Sendable {
    public let type: UInt8
    public let bands: Int
    public let steps: Int
    public let presets: [UInt8]
    /// Preset code for a hand-made curve: a0 on the new protocol, ff on the old one.
    public let manualCode: UInt8

    public init(type: UInt8, bands: Int, steps: Int, presets: [UInt8], manualCode: UInt8 = EqPresets.manual) {
        self.type = type
        self.bands = bands
        self.steps = steps
        self.presets = presets
        self.manualCode = manualCode
    }

    public var flat: Int { (steps - 1) / 2 }

    /// Old protocol (WH-1000XM3): Clear Bass + 5 bands, 0..20 (10 = flat), the classic presets.
    public static let v1 = EqCapability(
        type: 0x01,
        bands: 6,
        steps: 21,
        presets: [0x00, 0x10, 0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x17, 0xa1, 0xa2],
        manualCode: 0xff
    )

    /// Band labels for `v1`; 0 stands for Clear Bass.
    public static let v1Hz = [0, 400, 1000, 2500, 6300, 16000]
}

/// Current equalizer: preset code and raw band values (0..steps-1).
public struct EqState: Equatable, Sendable {
    public let type: UInt8
    public let preset: UInt8
    public let bands: [Int]

    public init(type: UInt8, preset: UInt8, bands: [Int]) {
        self.type = type
        self.preset = preset
        self.bands = bands
    }
}

public enum EqPresets {
    public static let off: UInt8 = 0x00
    public static let manual: UInt8 = 0xa0

    public static func name(_ code: UInt8) -> String {
        switch code {
        case 0x00: "Off"
        case 0x10: "Bright"
        case 0x11: "Excited"
        case 0x12: "Mellow"
        case 0x13: "Relaxed"
        case 0x14: "Vocal"
        case 0x15: "Treble boost"
        case 0x16: "Bass boost"
        case 0x17: "Speech"
        // WH-1000XM6 codes, named by their curves (read back from the device)
        case 0x20: "Speech"
        case 0x30: "Bass boost"
        case 0x31: "Treble boost"
        case 0x32: "Bass + treble"
        case 0x33: "Vocal"
        case 0xa0, 0xff: "Manual"
        case 0xa1: "Custom 1"
        case 0xa2: "Custom 2"
        default: String(format: "Preset %02X", code)
        }
    }
}

/// Touch panel of over-ear models (WH-1000XM6: subtype d3, found by capturing Sony's app).
public enum Panel {
    public static let subtype: UInt8 = 0xd3
    public static let subtypeV1: UInt8 = 0xd2
}

/// What a touch sensor does. Codes are as WF-1000XM5 reports them.
public enum TouchFunction: UInt8, Sendable, Hashable, CaseIterable {
    case noiseControl = 0x35
    case playback = 0x20
    case volume = 0x10
    /// Sony's "None": the firmware does nothing, but still reports the touches.
    case unassigned = 0xff

    public static func from(_ code: UInt8) -> TouchFunction? {
        switch code {
        case 0x35, 0x00: .noiseControl // older models use 0x00
        case 0x20: .playback
        case 0x10: .volume
        case 0xff: .unassigned
        default: nil
        }
    }
}

/// Raw codes are kept so an unknown function can still be shown.
public struct TouchModes: Equatable, Sendable {
    public let leftCode: UInt8
    public let rightCode: UInt8

    public init(leftCode: UInt8, rightCode: UInt8) {
        self.leftCode = leftCode
        self.rightCode = rightCode
    }

    public var left: TouchFunction? { TouchFunction.from(leftCode) }
    public var right: TouchFunction? { TouchFunction.from(rightCode) }
}

public enum Requests {
    private static let batteryGet: UInt8 = 0x22
    private static let noiseGet: UInt8 = 0x66
    private static let noiseSet: UInt8 = 0x68
    private static let settingGet: UInt8 = 0xf6
    private static let settingSet: UInt8 = 0xf8
    private static let settingTouch: UInt8 = 0x03
    private static let settingAssistant: UInt8 = 0x04

    private static func c1(_ payload: [UInt8], _ label: String) -> Request {
        Request(type: .command1, payload: payload, label: label)
    }

    private static func c2(_ payload: [UInt8], _ label: String) -> Request {
        Request(type: .command2, payload: payload, label: label)
    }

    public static func initialize() -> Request { c1([0x00, 0x00], "init") }

    public static func budsBattery() -> Request { c1([batteryGet, 0x09], "battery buds") }

    public static func caseBattery() -> Request { c1([batteryGet, 0x0a], "battery case") }

    /// Over-ear headphones: one battery. Earbuds don't answer it.
    public static func singleBattery() -> Request { c1([batteryGet, 0x00], "battery single") }

    /// Old protocol battery: `10 type` → `11 type …` (00 single, 01 left/right, 02 case).
    public static func batteryV1(_ type: UInt8) -> Request {
        c1([0x10, type], String(format: "battery v1 %02x", type))
    }

    public static func getNoiseControl(kind: UInt8) -> Request {
        c1([noiseGet, kind], String(format: "get noise %02x", kind))
    }

    public static func setNoiseControl(_ nc: NoiseControl, format: NoiseFormat) -> Request {
        format.v1 ? setNoiseControlV1(nc, wind: format.windByte) : setNoiseControlV2(nc, format: format)
    }

    private static func level(_ value: Int) -> UInt8 { UInt8(min(max(value, 0), 20)) }

    /// Old protocol, as Gadgetbridge sends it, in the layout the device reported (with or without wind).
    private static func setNoiseControlV1(_ nc: NoiseControl, wind: Bool) -> Request {
        let modeByte: UInt8 =
            if nc.mode != .noiseCancelling { 0x00 } else if wind { 0x02 } else { 0x01 }
        return c1([
            noiseSet,
            0x02,
            nc.mode == .off ? 0x00 : 0x11,
            wind ? 0x02 : 0x00,
            modeByte,
            0x01,
            nc.focusOnVoice ? 0x01 : 0x00,
            nc.mode == .noiseCancelling ? 0x00 : level(nc.ambientLevel),
        ], "set noise v1")
    }

    private static func setNoiseControlV2(_ nc: NoiseControl, format: NoiseFormat) -> Request {
        var p: [UInt8] = [
            noiseSet,
            format.kind,
            0x01,
            nc.mode == .off ? 0x00 : 0x01,
            nc.mode == .ambient ? 0x01 : 0x00,
        ]
        if format.windByte { p.append(0x02) }
        p += [nc.focusOnVoice ? 0x01 : 0x00, level(nc.ambientLevel)]
        if format.long { p += [0x00, 0x00] }
        return c1(p, "set noise")
    }

    public static func getEqCapability(type: UInt8) -> Request {
        c1([0x50, type, 0x01], String(format: "get eq caps %02x", type))
    }

    public static func getEq(type: UInt8) -> Request { c1([0x56, type], "get eq") }

    public static func getEqFrequencies(type: UInt8) -> Request { c1([0x5a, type], "get eq bands") }

    public static func setEqPreset(type: UInt8, preset: UInt8) -> Request {
        c1([0x58, type, preset, 0x00], "set eq preset")
    }

    /// Manual curve: `58 type manual count values…` (the same layout the device reports with 59).
    public static func setEqBands(type: UInt8, values: [Int], manualCode: UInt8 = EqPresets.manual) -> Request {
        c1([0x58, type, manualCode, UInt8(values.count)] + values.map { UInt8(clamping: $0) }, "set eq bands")
    }

    /// New protocol (WH-1000XM6): `d6 d3` / `d8 d3 00 00|01` (00 = on).
    /// Old (WH-1000XM3): `d6 d2` / `d8 d2 01 01|00` (01 = on).
    public static func getPanel(old: Bool = false) -> Request {
        c1([0xd6, old ? Panel.subtypeV1 : Panel.subtype], "get panel")
    }

    public static func setPanel(enabled: Bool, old: Bool = false) -> Request {
        old
            ? c1([0xd8, Panel.subtypeV1, 0x01, enabled ? 0x01 : 0x00], "set panel")
            : c1([0xd8, Panel.subtype, 0x00, enabled ? 0x00 : 0x01], "set panel")
    }

    public static func getTouchModes() -> Request { c1([settingGet, settingTouch], "get touch") }

    /// Touch-and-hold voice assistant: ff = off, 30 = phone's assistant, 31 = Google, 32 = Alexa.
    public static func getVoiceAssistant() -> Request { c1([settingGet, settingAssistant], "get assistant") }

    public static func setVoiceAssistant(_ code: UInt8) -> Request {
        c1([settingSet, settingAssistant, code], "set assistant")
    }

    // Earbud prompts (COMMAND_2): voice guidance on/off and the volume of voice guidance and of
    // notification tones, including the sound every touch makes (-2..+2; -3 is refused).
    public static func getVoiceGuidance() -> Request { c2([0x46, 0x01], "get voice guidance") }

    public static func setVoiceGuidance(_ enabled: Bool) -> Request {
        c2([0x48, 0x01, enabled ? 0x00 : 0x01], "set voice guidance")
    }

    public static func getPromptVolume() -> Request { c2([0x46, 0x20], "get prompt volume") }

    public static func setPromptVolume(_ volume: Int) -> Request {
        c2([0x48, 0x20, UInt8(bitPattern: Int8(min(max(volume, -2), 2))), 0x00], "set prompt volume")
    }

    public static func setTouchModes(left: TouchFunction, right: TouchFunction) -> Request {
        setTouchModes(left: left.rawValue, right: right.rawValue)
    }

    public static func setTouchModes(left: UInt8, right: UInt8) -> Request {
        c1([settingSet, settingTouch, 0x02, left, right], "set touch")
    }
}

public enum Side: String, Sendable, Hashable, CaseIterable {
    case left = "LEFT"
    case right = "RIGHT"
}

public enum Gesture: String, Sendable, Hashable, CaseIterable {
    case tap = "TAP"
    case doubleTap = "DOUBLE_TAP"
    case tripleTap = "TRIPLE_TAP"
    /// One report per touch-and-hold (no duration); only reported while the voice assistant is off.
    case hold = "HOLD"

    public var wireName: String {
        switch self {
        case .tap: "Tap"
        case .doubleTap: "DoubleTap"
        case .tripleTap: "TripleTap"
        case .hold: "Hold"
        }
    }
}

public enum Event: Equatable, Sendable {
    case initReply
    case earbudsBattery(left: Int, leftCharging: Bool, right: Int, rightCharging: Bool)
    case caseBattery(level: Int, charging: Bool)
    case singleBattery(level: Int, charging: Bool)
    case noise(NoiseControl, NoiseFormat)
    case touch(TouchModes)
    case assistant(UInt8)
    case eqCaps(EqCapability)
    case eq(EqState)
    /// Band centre frequencies in Hz.
    case eqFrequencies(type: UInt8, hz: [Int])
    /// Over-ear touch panel on/off.
    case panelState(enabled: Bool)
    case voiceGuidance(enabled: Bool)
    /// Volume of voice guidance and notification tones, -2..+2.
    case promptVolume(Int)
    /// A touch on an earbud, e.g. "keyRDoubleTap". Reported for every touch, including on a sensor
    /// set to None (touch-and-hold is not reported there).
    case key(Side, Gesture)
    case other(Message)

    public var isOther: Bool {
        if case .other = self { true } else { false }
    }
}

public enum Parser {
    public static func parse(_ message: Message) -> Event {
        let p = message.payload
        if message.type == .command2, p.count >= 3, p[0] == 0x47 || p[0] == 0x49 {
            switch p[1] {
            case 0x01: return .voiceGuidance(enabled: p[2] == 0x00)
            case 0x20: return .promptVolume(Int(Int8(bitPattern: p[2])))
            default: return .other(message)
            }
        }
        guard message.type == .command1, !p.isEmpty else { return .other(message) }
        let event: Event? =
            switch p[0] {
            case 0x01: .initReply
            case 0x23, 0x25: parseBattery(p)
            case 0x11, 0x13: parseBatteryV1(p)
            case 0x67, 0x69: parseNoise(p)
            case 0xf7, 0xf9: parseTouch(p)
            case 0xc9: parseLogEvent(p)
            case 0x51: parseEqCapability(p)
            case 0x57, 0x59: parseEq(p)
            case 0x5b: parseEqFrequencies(p)
            case 0xd7, 0xd9: parsePanel(p)
            default: nil
            }
        return event ?? .other(message)
    }

    private static func parsePanel(_ p: [UInt8]) -> Event? {
        guard p.count == 4 else { return nil }
        if p[1] == Panel.subtype && p[2] == 0x00 { return .panelState(enabled: p[3] == 0x00) }
        if p[1] == Panel.subtypeV1 && p[2] == 0x01 { return .panelState(enabled: p[3] == 0x01) } // old protocol
        return nil
    }

    private static func parseBattery(_ p: [UInt8]) -> Event? {
        if p.count >= 6 && (p[1] == 0x09 || p[1] == 0x01) {
            return .earbudsBattery(left: Int(p[2]), leftCharging: p[3] == 1, right: Int(p[4]), rightCharging: p[5] == 1)
        }
        if p.count >= 4 && p[1] == 0x0a { return .caseBattery(level: Int(p[2]), charging: p[3] == 1) }
        if p.count >= 4 && p[1] == 0x00 { return .singleBattery(level: Int(p[2]), charging: p[3] == 1) }
        return nil
    }

    private static func parseBatteryV1(_ p: [UInt8]) -> Event? {
        if p.count >= 4 && p[1] == 0x00 { return .singleBattery(level: Int(p[2]), charging: p[3] == 1) }
        if p.count >= 6 && p[1] == 0x01 {
            return .earbudsBattery(left: Int(p[2]), leftCharging: p[3] == 1, right: Int(p[4]), rightCharging: p[5] == 1)
        }
        if p.count >= 4 && p[1] == 0x02 { return .caseBattery(level: Int(p[2]), charging: p[3] == 1) }
        return nil
    }

    private static func parseNoise(_ p: [UInt8]) -> Event? {
        if p.count == 8 && p[1] == 0x02 {
            // Old protocol: 02 on wind mode 01 focus level
            let mode: NoiseMode =
                if p[2] == 0x00 { .off }
                else if p[3] == 0x00 && p[4] == 0x01 { .noiseCancelling }
                else if p[3] == 0x02 && p[4] != 0x00 { .noiseCancelling } // 01 = wind, shown as NC
                else { .ambient }
            let format = p[3] == 0x02 ? NoiseFormat.v1Wind : NoiseFormat.v1Plain
            return .noise(NoiseControl(mode: mode, focusOnVoice: p[6] == 0x01, ambientLevel: Int(p[7])), format)
        }
        if p.count == 9 && p[1] == 0x19 {
            // 19 xx on ambient focus level 00 00 (xx is 00 while Quick Attention is held)
            let mode: NoiseMode = if p[3] == 0x00 { .off } else if p[4] == 0x01 { .ambient } else { .noiseCancelling }
            return .noise(
                NoiseControl(mode: mode, focusOnVoice: p[5] == 0x01, ambientLevel: Int(p[6])),
                NoiseFormat(kind: 0x19, windByte: false, long: true)
            )
        }
        guard (6...8).contains(p.count), p[1] == 0x15 || p[1] == 0x17 else { return nil }
        let withWind = p[1] == 0x17 && p.count > 7
        let mode: NoiseMode
        if p[3] == 0x00 {
            mode = .off
        } else if withWind && p[5] != 0x02 {
            return nil // wind noise reduction: not modelled
        } else if p[4] == 0x00 {
            mode = .noiseCancelling
        } else if p[4] == 0x01 {
            mode = .ambient
        } else {
            return nil
        }
        let focus = p[p.count - 2] == 0x01
        let level = Int(p[p.count - 1])
        return .noise(NoiseControl(mode: mode, focusOnVoice: focus, ambientLevel: level), NoiseFormat(kind: p[1], windByte: withWind))
    }

    private static func parseEqCapability(_ p: [UInt8]) -> Event? {
        guard p.count >= 5 else { return nil }
        var presets: [UInt8] = []
        var i = 5
        for _ in 0..<Int(p[4]) {
            if i + 1 >= p.count { return nil }
            presets.append(p[i])
            i += 2 + Int(p[i + 1]) // code, name length, name (empty on the XM6)
        }
        return .eqCaps(EqCapability(type: p[1], bands: Int(p[2]), steps: Int(p[3]), presets: presets))
    }

    private static func parseEq(_ p: [UInt8]) -> Event? {
        guard p.count >= 4 else { return nil }
        let count = Int(p[3])
        guard p.count >= 4 + count else { return nil }
        return .eq(EqState(type: p[1], preset: p[2], bands: (0..<count).map { Int(p[4 + $0]) }))
    }

    private static func parseEqFrequencies(_ p: [UInt8]) -> Event? {
        guard p.count >= 3 else { return nil }
        let count = Int(p[2])
        guard p.count >= 3 + count * 3 else { return nil }
        // each band: 01, frequency (16-bit big-endian Hz)
        return .eqFrequencies(type: p[1], hz: (0..<count).map { Int(p[4 + $0 * 3]) << 8 | Int(p[5 + $0 * 3]) })
    }

    /// c9 01 followed by length-prefixed strings: [key name, operation, …].
    private static func parseLogEvent(_ p: [UInt8]) -> Event? {
        guard p.count >= 3, p[1] == 0x01 else { return nil }
        var fields: [String] = []
        var i = 2
        while i < p.count {
            let n = Int(p[i])
            if i + 1 + n > p.count { break }
            fields.append(String(decoding: p[(i + 1)..<(i + 1 + n)], as: UTF8.self))
            i += 1 + n
        }
        // key[LR]<Gesture>, e.g. keyRDoubleTap
        guard let name = fields.first, name.hasPrefix("key"), name.count > 4 else { return nil }
        let rest = name.dropFirst(3)
        let side: Side
        switch rest.first {
        case "L": side = .left
        case "R": side = .right
        default: return nil
        }
        let wire = String(rest.dropFirst())
        guard let gesture = Gesture.allCases.first(where: { $0.wireName == wire }) else { return nil }
        return .key(side, gesture)
    }

    private static func parseTouch(_ p: [UInt8]) -> Event? {
        if p.count == 3 && p[1] == 0x04 { return .assistant(p[2]) }
        guard p.count == 5, p[1] == 0x03 else { return nil }
        // Over-ear models answer f6 03 with something else (WH-1000XM6: 02 04 98); only the earbud
        // touch-function codes make this a touch layout.
        guard TouchFunction.from(p[3]) != nil, TouchFunction.from(p[4]) != nil else { return nil }
        return .touch(TouchModes(leftCode: p[3], rightCode: p[4]))
    }
}
