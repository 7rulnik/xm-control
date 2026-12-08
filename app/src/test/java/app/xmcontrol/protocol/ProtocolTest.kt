package app.xmcontrol.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test
    fun encodesAck() {
        // type=01 seq=01 len=0, checksum = 01+01 = 02
        assertEquals("3e010100000000023c", Frame.encode(Message(MessageType.ACK, 1, ByteArray(0))).toHex())
    }

    @Test
    fun encodesInit() {
        // type=0c seq=00 len=2 payload=0000, checksum = 0c+02 = 0e
        assertEquals("3e0c0000000002" + "0000" + "0e3c", Frame.encode(Message(MessageType.COMMAND_1, 0, bytes(0, 0))).toHex())
    }

    @Test
    fun escapesReservedBytesAndRoundTrips() {
        val payload = bytes(0x3c, 0x3d, 0x3e, 0x00, 0xff)
        val frame = Frame.encode(Message(MessageType.COMMAND_2, 1, payload))
        // Only the outer header/trailer may appear raw.
        val inner = frame.copyOfRange(1, frame.size - 1)
        assertTrue(inner.none { it.u() == Frame.HEADER || it.u() == Frame.TRAILER })
        val decoded = Frame.decode(frame)
        assertNotNull(decoded)
        assertEquals(MessageType.COMMAND_2, decoded!!.type)
        assertEquals(1, decoded.seq)
        assertArrayEquals(payload, decoded.payload)
    }

    @Test
    fun rejectsBadChecksum() {
        val frame = Frame.encode(Message(MessageType.COMMAND_1, 0, bytes(0x22, 0x09)))
        frame[frame.size - 2] = (frame[frame.size - 2] + 1).toByte()
        assertNull(Frame.decode(frame))
    }

    @Test
    fun readerSplitsStreamAcrossChunks() {
        val a = Frame.encode(Message(MessageType.COMMAND_1, 0, bytes(0xf9, 0x03, 0x02, 0x35, 0x20)))
        val b = Frame.encode(Message(MessageType.ACK, 1, ByteArray(0)))
        val stream = byteArrayOf(0x00) + a + b
        val reader = FrameReader()
        val first = reader.feed(stream.copyOfRange(0, 5))
        val rest = reader.feed(stream.copyOfRange(5, stream.size))
        assertEquals(0, first.size)
        assertEquals(2, rest.size)
        assertArrayEquals(a, rest[0])
        assertArrayEquals(b, rest[1])
    }

    @Test
    fun parsesTouchNotifyFromXm5() {
        // Seen from WF-1000XM5 fw 6.1.0: left = ambient/NC control, right = playback.
        val event = Parser.parse(Message(MessageType.COMMAND_1, 0, hex("f903023520")))
        assertEquals(Event.Touch(TouchModes(0x35, 0x20)), event)
        val modes = (event as Event.Touch).modes
        assertEquals(TouchFunction.NOISE_CONTROL, modes.left)
        assertEquals(TouchFunction.PLAYBACK, modes.right)
    }

    @Test
    fun touchSetUsesXm5Codes() {
        val req = Requests.setTouchModes(TouchFunction.PLAYBACK, TouchFunction.NOISE_CONTROL)
        assertEquals("f803022035", req.payload.toHex())
    }

    @Test
    fun parsesBattery() {
        // 23 09 | L=80 not charging | R=75 charging
        assertEquals(
            Event.EarbudsBattery(80, false, 75, true),
            Parser.parse(Message(MessageType.COMMAND_1, 0, hex("230950004b01"))),
        )
        assertEquals(Event.CaseBattery(60, true), Parser.parse(Message(MessageType.COMMAND_1, 0, hex("230a3c01"))))
    }

    @Test
    fun noiseControlRoundTrip() {
        val nc = NoiseControl(NoiseMode.AMBIENT, focusOnVoice = true, ambientLevel = 14)
        val f15 = NoiseFormat(0x15, false)
        val set = Requests.setNoiseControl(nc, f15).payload
        assertEquals("6815010101010e", set.toHex())
        // The earbuds report the same layout with 0x67/0x69.
        val reported = set.copyOf().also { it[0] = 0x69 }
        assertEquals(Event.Noise(nc, f15), Parser.parse(Message(MessageType.COMMAND_1, 0, reported)))
        assertEquals(
            Event.Noise(NoiseControl(NoiseMode.OFF, false, 0), f15),
            Parser.parse(Message(MessageType.COMMAND_1, 0, hex("67150100000000"))),
        )
        // Variant with the extra wind byte keeps it in the set command.
        val f17w = NoiseFormat(0x17, true)
        assertEquals("681701010102010e", Requests.setNoiseControl(nc, f17w).payload.toHex())
        assertEquals(Event.Noise(nc, f17w), Parser.parse(Message(MessageType.COMMAND_1, 0, hex("671701010102010e"))))
    }

    @Test
    fun unsolicitedConnectedDevicesListIsOther() {
        // The COMMAND_2 0x39 message that stalled Gadgetbridge.
        val event = Parser.parse(Message(MessageType.COMMAND_2, 1, hex("390202")))
        assertTrue(event is Event.Other)
    }

    @Test
    fun parsesGestureEventsFromXm5() {
        // Taps on the right earbud while it was set to None (fw 6.1.0).
        fun parse(h: String) = Parser.parse(Message(MessageType.COMMAND_1, 0, hex(h)))
        assertEquals(Event.Key(Side.RIGHT, Gesture.TAP), parse("c901076b6579525461700000"))
        assertEquals(Event.Key(Side.RIGHT, Gesture.DOUBLE_TAP), parse("c9010d6b657952446f75626c655461700000"))
        assertEquals(Event.Key(Side.RIGHT, Gesture.TRIPLE_TAP), parse("c9010d6b657952547269706c655461700000"))
        assertEquals(Event.Key(Side.LEFT, Gesture.TAP), parse("c901076b65794c5461700000"))
        // Touch-and-hold, reported once both sensors are None and the assistant is off.
        assertEquals(Event.Key(Side.LEFT, Gesture.HOLD), parse("c901086b65794c486f6c640000"))
        assertEquals(Event.Key(Side.RIGHT, Gesture.HOLD), parse("c901086b657952486f6c640000"))
        // Operation reports ("opPlay") are separate messages and not gestures.
        assertTrue(parse("c90100066f70506c617900") is Event.Other)
    }

    @Test
    fun promptSettings() {
        fun parse(h: String) = Parser.parse(Message(MessageType.COMMAND_2, 0, hex(h)))
        // Seen on fw 6.1.0.
        assertEquals(Event.VoiceGuidance(true), parse("47010001"))
        assertEquals(Event.VoiceGuidance(false), parse("490101"))
        assertEquals(Event.PromptVolume(0), parse("472000"))
        assertEquals(Event.PromptVolume(-2), parse("4920fe"))
        assertEquals("4820fe00", Requests.setPromptVolume(-2).payload.toHex())
        assertEquals("4820fe00", Requests.setPromptVolume(-5).payload.toHex()) // clamped
        assertEquals(MessageType.COMMAND_2, Requests.setPromptVolume(0).type)
        assertEquals("480101", Requests.setVoiceGuidance(false).payload.toHex())
        // The unsolicited connected-devices list is still Other.
        assertTrue(parse("390202") is Event.Other)
    }

    @Test
    fun voiceAssistantSetting() {
        fun parse(h: String) = Parser.parse(Message(MessageType.COMMAND_1, 0, hex(h)))
        // Seen on fw 6.1.0: phone assistant (30), then off (ff) after f8 04 ff.
        assertEquals(Event.Assistant(0x30), parse("f70430"))
        assertEquals(Event.Assistant(0xff), parse("f904ff"))
        assertEquals("f804ff", Requests.setVoiceAssistant(0xff).payload.toHex())
        assertEquals("f604", Requests.getVoiceAssistant().payload.toHex())
    }

    @Test
    fun overEarAnswerToTouchQueryIsNotATouchLayout() {
        // WH-1000XM6 answers f6 03 with unrelated values; must not be mistaken for earbud functions.
        assertTrue(Parser.parse(Message(MessageType.COMMAND_1, 0, hex("f703020498"))) is Event.Other)
        assertTrue(Parser.parse(Message(MessageType.COMMAND_1, 0, hex("f7030204d0"))) is Event.Other)
    }

    @Test
    fun overEarNoiseAndPanel() {
        fun parse(h: String) = Parser.parse(Message(MessageType.COMMAND_1, 0, hex(h)))
        val f19 = NoiseFormat(0x19, false, long = true)
        // WH-1000XM6 fw 3.1.5, from Sony's app and the NC/AMB button.
        assertEquals(Event.Noise(NoiseControl(NoiseMode.NOISE_CANCELLING, false, 20), f19), parse("671901010000140000"))
        assertEquals(Event.Noise(NoiseControl(NoiseMode.AMBIENT, false, 20), f19), parse("691901010100140000"))
        assertEquals(
            "681901010100140000",
            Requests.setNoiseControl(NoiseControl(NoiseMode.AMBIENT, false, 20), f19).payload.toHex(),
        )
        assertEquals(Event.PanelState(true), parse("d7d30000"))
        assertEquals(Event.PanelState(false), parse("d9d30001"))
        assertEquals("d8d30001", Requests.setPanel(false).payload.toHex())
        // d2 on the XM6 is not the panel.
        assertTrue(parse("d7d20000") is Event.Other)
        // XM6 asks 0x19 first; earbuds ask 0x17 first.
        assertEquals(0x19, NoiseFormat.candidates(overEar = true).first().kind)
        assertEquals(0x17, NoiseFormat.candidates(overEar = false).first().kind)
    }

    @Test
    fun equalizerFromXm6() {
        fun parse(h: String) = Parser.parse(Message(MessageType.COMMAND_1, 0, hex(h)))
        // Captured from Sony's app talking to a WH-1000XM6.
        assertEquals(
            Event.EqCaps(EqCapability(0x04, 10, 13, listOf(0x00, 0x30, 0x31, 0x32, 0x33, 0x20, 0xa0, 0xa1, 0xa2))),
            parse("51040a0d09000030003100320033002000a000a100a200"),
        )
        assertEquals(Event.Eq(EqState(0x04, 0x00, List(10) { 6 })), parse("5704000a06060606060606060606"))
        assertEquals(
            Event.Eq(EqState(0x04, 0x32, listOf(10, 10, 5, 5, 6, 6, 6, 8, 8, 9))),
            parse("5904320a0a0a0505060606080809"),
        )
        assertEquals(
            Event.EqFrequencies(0x04, listOf(31, 63, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)),
            parse("5b040a01001f01003f01007d0100fa0101f40103e80107d0010fa0011f40013e80"),
        )
        assertEquals("58043200", Requests.setEqPreset(0x04, 0x32).payload.toHex())
        assertEquals("5804a00a07060606060606060606", Requests.setEqBands(0x04, listOf(7) + List(9) { 6 }).payload.toHex())
        assertEquals(6, EqCapability(0x04, 10, 13, emptyList()).flat)
    }

    @Test
    fun oldProtocolBatteryAndNoise() {
        fun parse(h: String) = Parser.parse(Message(MessageType.COMMAND_1, 0, hex(h)))
        assertEquals(Event.SingleBattery(70, false), parse("11004600"))
        // 67 02 on wind mode 01 focus level (Gadgetbridge layout for WH-1000XM3)
        assertEquals(Event.Noise(NoiseControl(NoiseMode.NOISE_CANCELLING, false, 0), NoiseFormat.V1), parse("6702010001010000"))
        assertEquals(Event.Noise(NoiseControl(NoiseMode.AMBIENT, true, 15), NoiseFormat.V1), parse("670201000001010f"))
        assertEquals(Event.Noise(NoiseControl(NoiseMode.OFF, false, 15), NoiseFormat.V1), parse("670200000001000f"))
        assertEquals(
            "680211000001010f",
            Requests.setNoiseControl(NoiseControl(NoiseMode.AMBIENT, true, 15), NoiseFormat.V1).payload.toHex(),
        )
        assertEquals("96cc203e-5068-46ad-b32d-e316f5e069ba", SonyService.UUID_V1.toString())
    }

    @Test
    fun oldProtocolXm3Readings() {
        fun parse(h: String) = Parser.parse(Message(MessageType.COMMAND_1, 0, hex(h)))
        // WH-1000XM3, read on the device.
        assertEquals(Event.SingleBattery(20, false), parse("11001400"))
        assertEquals(
            Event.Noise(NoiseControl(NoiseMode.NOISE_CANCELLING, false, 0), NoiseFormat.V1_WIND),
            parse("6702010202010000"),
        )
        assertEquals("6802110202010000", Requests.setNoiseControl(NoiseControl(NoiseMode.NOISE_CANCELLING, false, 0), NoiseFormat.V1_WIND).payload.toHex())
        assertEquals("680211020001010f", Requests.setNoiseControl(NoiseControl(NoiseMode.AMBIENT, true, 15), NoiseFormat.V1_WIND).payload.toHex())
        assertEquals(Event.Eq(EqState(0x01, 0x00, List(6) { 10 })), parse("570100060a0a0a0a0a0a"))
        assertEquals(Event.PanelState(true), parse("d7d20101"))
        assertEquals("d8d20100", Requests.setPanel(false, old = true).payload.toHex())
        assertEquals("5801ff060b0a0a0a0a0a", Requests.setEqBands(0x01, listOf(11) + List(5) { 10 }, 0xff).payload.toHex())
        // XM6's d2 reply (00 00) is not a panel state; its panel is d3.
        assertTrue(parse("d7d20000") is Event.Other)
    }
}
