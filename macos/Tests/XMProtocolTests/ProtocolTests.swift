import Testing
@testable import XMProtocol

// Port of the Android app's ProtocolTest.kt: the same captures, the same expectations.

private func hex(_ s: String) -> [UInt8] { bytes(hex: s)! }

private func c1(_ h: String) -> Event { Parser.parse(Message(type: .command1, seq: 0, payload: hex(h))) }

private func c2(_ h: String) -> Event { Parser.parse(Message(type: .command2, seq: 0, payload: hex(h))) }

@Test func encodesAck() {
    // type=01 seq=01 len=0, checksum = 01+01 = 02
    #expect(Frame.encode(Message(type: .ack, seq: 1, payload: [])).hex == "3e010100000000023c")
}

@Test func encodesInit() {
    // type=0c seq=00 len=2 payload=0000, checksum = 0c+02 = 0e
    #expect(Frame.encode(Message(type: .command1, seq: 0, payload: [0, 0])).hex == "3e0c0000000002" + "0000" + "0e3c")
}

@Test func escapesReservedBytesAndRoundTrips() {
    let payload: [UInt8] = [0x3c, 0x3d, 0x3e, 0x00, 0xff]
    let frame = Frame.encode(Message(type: .command2, seq: 1, payload: payload))
    // Only the outer header/trailer may appear raw.
    let inner = frame[1..<(frame.count - 1)]
    #expect(!inner.contains(Frame.header) && !inner.contains(Frame.trailer))
    let decoded = Frame.decode(frame)
    #expect(decoded == Message(type: .command2, seq: 1, payload: payload))
}

@Test func rejectsBadChecksum() {
    var frame = Frame.encode(Message(type: .command1, seq: 0, payload: [0x22, 0x09]))
    frame[frame.count - 2] &+= 1
    #expect(Frame.decode(frame) == nil)
}

@Test func readerSplitsStreamAcrossChunks() {
    let a = Frame.encode(Message(type: .command1, seq: 0, payload: [0xf9, 0x03, 0x02, 0x35, 0x20]))
    let b = Frame.encode(Message(type: .ack, seq: 1, payload: []))
    let stream: [UInt8] = [0x00] + a + b
    var reader = FrameReader()
    let first = reader.feed(stream[0..<5])
    let rest = reader.feed(stream[5...])
    #expect(first.isEmpty)
    #expect(rest == [a, b])
}

@Test func parsesTouchNotifyFromXm5() {
    // Seen from WF-1000XM5 fw 6.1.0: left = ambient/NC control, right = playback.
    let event = c1("f903023520")
    #expect(event == .touch(TouchModes(leftCode: 0x35, rightCode: 0x20)))
    guard case .touch(let modes) = event else { return }
    #expect(modes.left == .noiseControl)
    #expect(modes.right == .playback)
}

@Test func touchSetUsesXm5Codes() {
    #expect(Requests.setTouchModes(left: .playback, right: .noiseControl).payload.hex == "f803022035")
}

@Test func parsesBattery() {
    // 23 09 | L=80 not charging | R=75 charging
    #expect(c1("230950004b01") == .earbudsBattery(left: 80, leftCharging: false, right: 75, rightCharging: true))
    #expect(c1("230a3c01") == .caseBattery(level: 60, charging: true))
}

@Test func noiseControlRoundTrip() {
    let nc = NoiseControl(mode: .ambient, focusOnVoice: true, ambientLevel: 14)
    let f15 = NoiseFormat(kind: 0x15, windByte: false)
    var set = Requests.setNoiseControl(nc, format: f15).payload
    #expect(set.hex == "6815010101010e")
    // The earbuds report the same layout with 0x67/0x69.
    set[0] = 0x69
    #expect(Parser.parse(Message(type: .command1, seq: 0, payload: set)) == .noise(nc, f15))
    #expect(c1("67150100000000") == .noise(NoiseControl(mode: .off, focusOnVoice: false, ambientLevel: 0), f15))
    // Variant with the extra wind byte keeps it in the set command.
    let f17w = NoiseFormat(kind: 0x17, windByte: true)
    #expect(Requests.setNoiseControl(nc, format: f17w).payload.hex == "681701010102010e")
    #expect(c1("671701010102010e") == .noise(nc, f17w))
}

@Test func unsolicitedConnectedDevicesListIsOther() {
    // The COMMAND_2 0x39 message that stalled Gadgetbridge.
    #expect(Parser.parse(Message(type: .command2, seq: 1, payload: hex("390202"))).isOther)
}

@Test func parsesGestureEventsFromXm5() {
    // Taps on the right earbud while it was set to None (fw 6.1.0).
    #expect(c1("c901076b6579525461700000") == .key(.right, .tap))
    #expect(c1("c9010d6b657952446f75626c655461700000") == .key(.right, .doubleTap))
    #expect(c1("c9010d6b657952547269706c655461700000") == .key(.right, .tripleTap))
    #expect(c1("c901076b65794c5461700000") == .key(.left, .tap))
    // Touch-and-hold, reported once both sensors are None and the assistant is off.
    #expect(c1("c901086b65794c486f6c640000") == .key(.left, .hold))
    #expect(c1("c901086b657952486f6c640000") == .key(.right, .hold))
    // Operation reports ("opPlay") are separate messages and not gestures.
    #expect(c1("c90100066f70506c617900").isOther)
}

@Test func promptSettings() {
    // Seen on fw 6.1.0.
    #expect(c2("47010001") == .voiceGuidance(enabled: true))
    #expect(c2("490101") == .voiceGuidance(enabled: false))
    #expect(c2("472000") == .promptVolume(0))
    #expect(c2("4920fe") == .promptVolume(-2))
    #expect(Requests.setPromptVolume(-2).payload.hex == "4820fe00")
    #expect(Requests.setPromptVolume(-5).payload.hex == "4820fe00") // clamped
    #expect(Requests.setPromptVolume(0).type == .command2)
    #expect(Requests.setVoiceGuidance(false).payload.hex == "480101")
    // The unsolicited connected-devices list is still Other.
    #expect(c2("390202").isOther)
}

@Test func voiceAssistantSetting() {
    // Seen on fw 6.1.0: phone assistant (30), then off (ff) after f8 04 ff.
    #expect(c1("f70430") == .assistant(0x30))
    #expect(c1("f904ff") == .assistant(0xff))
    #expect(Requests.setVoiceAssistant(0xff).payload.hex == "f804ff")
    #expect(Requests.getVoiceAssistant().payload.hex == "f604")
}

@Test func overEarAnswerToTouchQueryIsNotATouchLayout() {
    // WH-1000XM6 answers f6 03 with unrelated values; must not be mistaken for earbud functions.
    #expect(c1("f703020498").isOther)
    #expect(c1("f7030204d0").isOther)
}

@Test func overEarNoiseAndPanel() {
    let f19 = NoiseFormat(kind: 0x19, windByte: false, long: true)
    // WH-1000XM6 fw 3.1.5, from Sony's app and the NC/AMB button.
    #expect(c1("671901010000140000") == .noise(NoiseControl(mode: .noiseCancelling, focusOnVoice: false, ambientLevel: 20), f19))
    #expect(c1("691901010100140000") == .noise(NoiseControl(mode: .ambient, focusOnVoice: false, ambientLevel: 20), f19))
    #expect(
        Requests.setNoiseControl(NoiseControl(mode: .ambient, focusOnVoice: false, ambientLevel: 20), format: f19).payload.hex
            == "681901010100140000"
    )
    #expect(c1("d7d30000") == .panelState(enabled: true))
    #expect(c1("d9d30001") == .panelState(enabled: false))
    #expect(Requests.setPanel(enabled: false).payload.hex == "d8d30001")
    // d2 on the XM6 is not the panel.
    #expect(c1("d7d20000").isOther)
    // XM6 asks 0x19 first; earbuds ask 0x17 first.
    #expect(NoiseFormat.candidates(overEar: true).first?.kind == 0x19)
    #expect(NoiseFormat.candidates(overEar: false).first?.kind == 0x17)
}

@Test func equalizerFromXm6() {
    // Captured from Sony's app talking to a WH-1000XM6.
    #expect(
        c1("51040a0d09000030003100320033002000a000a100a200")
            == .eqCaps(EqCapability(type: 0x04, bands: 10, steps: 13, presets: [0x00, 0x30, 0x31, 0x32, 0x33, 0x20, 0xa0, 0xa1, 0xa2]))
    )
    #expect(c1("5704000a06060606060606060606") == .eq(EqState(type: 0x04, preset: 0x00, bands: Array(repeating: 6, count: 10))))
    #expect(c1("5904320a0a0a0505060606080809") == .eq(EqState(type: 0x04, preset: 0x32, bands: [10, 10, 5, 5, 6, 6, 6, 8, 8, 9])))
    #expect(
        c1("5b040a01001f01003f01007d0100fa0101f40103e80107d0010fa0011f40013e80")
            == .eqFrequencies(type: 0x04, hz: [31, 63, 125, 250, 500, 1000, 2000, 4000, 8000, 16000])
    )
    #expect(Requests.setEqPreset(type: 0x04, preset: 0x32).payload.hex == "58043200")
    #expect(Requests.setEqBands(type: 0x04, values: [7] + Array(repeating: 6, count: 9)).payload.hex == "5804a00a07060606060606060606")
    #expect(EqCapability(type: 0x04, bands: 10, steps: 13, presets: []).flat == 6)
}

@Test func oldProtocolBatteryAndNoise() {
    #expect(c1("11004600") == .singleBattery(level: 70, charging: false))
    // 67 02 on wind mode 01 focus level (Gadgetbridge layout for WH-1000XM3)
    #expect(c1("6702010001010000") == .noise(NoiseControl(mode: .noiseCancelling, focusOnVoice: false, ambientLevel: 0), .v1Plain))
    #expect(c1("670201000001010f") == .noise(NoiseControl(mode: .ambient, focusOnVoice: true, ambientLevel: 15), .v1Plain))
    #expect(c1("670200000001000f") == .noise(NoiseControl(mode: .off, focusOnVoice: false, ambientLevel: 15), .v1Plain))
    #expect(
        Requests.setNoiseControl(NoiseControl(mode: .ambient, focusOnVoice: true, ambientLevel: 15), format: .v1Plain).payload.hex
            == "680211000001010f"
    )
    #expect(SonyService.uuidV1.uuidString.lowercased() == "96cc203e-5068-46ad-b32d-e316f5e069ba")
}

@Test func oldProtocolXm3Readings() {
    // WH-1000XM3, read on the device.
    #expect(c1("11001400") == .singleBattery(level: 20, charging: false))
    #expect(c1("6702010202010000") == .noise(NoiseControl(mode: .noiseCancelling, focusOnVoice: false, ambientLevel: 0), .v1Wind))
    #expect(
        Requests.setNoiseControl(NoiseControl(mode: .noiseCancelling, focusOnVoice: false, ambientLevel: 0), format: .v1Wind).payload.hex
            == "6802110202010000"
    )
    #expect(
        Requests.setNoiseControl(NoiseControl(mode: .ambient, focusOnVoice: true, ambientLevel: 15), format: .v1Wind).payload.hex
            == "680211020001010f"
    )
    #expect(c1("570100060a0a0a0a0a0a") == .eq(EqState(type: 0x01, preset: 0x00, bands: Array(repeating: 10, count: 6))))
    #expect(c1("d7d20101") == .panelState(enabled: true))
    #expect(Requests.setPanel(enabled: false, old: true).payload.hex == "d8d20100")
    #expect(
        Requests.setEqBands(type: 0x01, values: [11] + Array(repeating: 10, count: 5), manualCode: 0xff).payload.hex
            == "5801ff060b0a0a0a0a0a"
    )
    // XM6's d2 reply (00 00) is not a panel state; its panel is d3.
    #expect(c1("d7d20000").isOther)
}

@Test func parsesHexInput() {
    #expect(bytes(hex: "f6 04") == [0xf6, 0x04])
    #expect(bytes(hex: "F6:04") == [0xf6, 0x04])
    #expect(bytes(hex: "f60") == nil)
    #expect(bytes(hex: "zz") == nil)
    #expect(bytes(hex: "") == nil)
}
