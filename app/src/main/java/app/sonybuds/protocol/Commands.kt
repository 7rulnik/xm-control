package app.sonybuds.protocol

import java.util.UUID

/** RFCOMM service of the Sony control protocol. V2 is used by WF-1000XM4/XM5, WH-1000XM5, LinkBuds. */
object SonyService {
    val UUID_V2: UUID = UUID.fromString("956c7b26-d49a-4ba8-b03f-b17d393cb6e2")
    val UUID_V1: UUID = UUID.fromString("96cc203e-5068-46ad-9b5d-b6af3f9bb7c6")
}

class Request(val type: MessageType, val payload: ByteArray, val label: String) {
    override fun toString(): String = "$label ${payload.toHex()}"
}

enum class NoiseMode { NOISE_CANCELLING, AMBIENT, OFF }

data class NoiseControl(
    val mode: NoiseMode,
    val focusOnVoice: Boolean,
    /** Ambient sound level, 0..20. */
    val ambientLevel: Int,
)

/**
 * Models differ in which variant of the noise-control command they answer and in its layout:
 * 0x15/0x17 `kind 01 on ambient [wind] focus level` (WF-1000XM5: 0x17), or the longer 0x19
 * `19 01 on ambient focus level 00 00` (WH-1000XM6). Learned from the device's reply.
 */
data class NoiseFormat(val kind: Int, val windByte: Boolean, val long: Boolean = false) {
    companion object {
        /** In asking order. Over-ear WH-1000XM6 answers 0x17 with zeros, so it asks 0x19 first. */
        fun candidates(overEar: Boolean) =
            if (overEar) listOf(NoiseFormat(0x19, false, long = true), NoiseFormat(0x17, false))
            else listOf(NoiseFormat(0x17, false), NoiseFormat(0x15, false))
    }
}

/** Touch panel of over-ear models (WH-1000XM6: subtype d3, found by capturing Sony's app). */
object Panel {
    const val SUBTYPE = 0xd3
}

/** What a touch sensor does. Codes are as WF-1000XM5 reports them. */
enum class TouchFunction(val code: Int) {
    NOISE_CONTROL(0x35),
    PLAYBACK(0x20),
    VOLUME(0x10),
    NONE(0xff);

    companion object {
        fun from(code: Int): TouchFunction? = when (code) {
            0x35, 0x00 -> NOISE_CONTROL // older models use 0x00
            0x20 -> PLAYBACK
            0x10 -> VOLUME
            0xff -> NONE
            else -> null
        }
    }
}

/** Raw codes are kept so an unknown function can still be shown. */
data class TouchModes(val leftCode: Int, val rightCode: Int) {
    val left: TouchFunction? get() = TouchFunction.from(leftCode)
    val right: TouchFunction? get() = TouchFunction.from(rightCode)
}

object Requests {
    private const val BATTERY_GET = 0x22
    private const val BATTERY_BUDS = 0x09
    private const val BATTERY_CASE = 0x0a
    private const val NOISE_GET = 0x66
    private const val NOISE_SET = 0x68
    private const val SETTING_GET = 0xf6
    private const val SETTING_SET = 0xf8
    private const val SETTING_TOUCH = 0x03
    private const val SETTING_ASSISTANT = 0x04

    fun init() = Request(MessageType.COMMAND_1, bytes(0x00, 0x00), "init")

    fun budsBattery() = Request(MessageType.COMMAND_1, bytes(BATTERY_GET, BATTERY_BUDS), "battery buds")

    fun caseBattery() = Request(MessageType.COMMAND_1, bytes(BATTERY_GET, BATTERY_CASE), "battery case")

    /** Over-ear headphones: one battery. Earbuds don't answer it. */
    fun singleBattery() = Request(MessageType.COMMAND_1, bytes(BATTERY_GET, 0x00), "battery single")

    fun getNoiseControl(kind: Int) =
        Request(MessageType.COMMAND_1, bytes(NOISE_GET, kind), "get noise %02x".format(kind))

    fun setNoiseControl(nc: NoiseControl, format: NoiseFormat) = Request(
        MessageType.COMMAND_1,
        listOfNotNull(
            NOISE_SET,
            format.kind,
            0x01,
            if (nc.mode == NoiseMode.OFF) 0x00 else 0x01,
            if (nc.mode == NoiseMode.AMBIENT) 0x01 else 0x00,
            0x02.takeIf { format.windByte },
            if (nc.focusOnVoice) 0x01 else 0x00,
            nc.ambientLevel.coerceIn(0, 20),
            0x00.takeIf { format.long },
            0x00.takeIf { format.long },
        ).let { bytes(*it.toIntArray()) },
        "set noise",
    )

    fun getPanel() = Request(MessageType.COMMAND_1, bytes(0xd6, Panel.SUBTYPE), "get panel")

    fun setPanel(enabled: Boolean) =
        Request(MessageType.COMMAND_1, bytes(0xd8, Panel.SUBTYPE, 0x00, if (enabled) 0x00 else 0x01), "set panel")

    fun getTouchModes() = Request(MessageType.COMMAND_1, bytes(SETTING_GET, SETTING_TOUCH), "get touch")

    /** Touch-and-hold voice assistant: ff = off, 30 = phone's assistant, 31 = Google, 32 = Alexa. */
    fun getVoiceAssistant() = Request(MessageType.COMMAND_1, bytes(SETTING_GET, SETTING_ASSISTANT), "get assistant")

    fun setVoiceAssistant(code: Int) =
        Request(MessageType.COMMAND_1, bytes(SETTING_SET, SETTING_ASSISTANT, code), "set assistant")

    // Earbud prompts (COMMAND_2): voice guidance on/off and the volume of voice guidance and of
    // notification tones, including the sound every touch makes (-2..+2; -3 is refused).
    fun getVoiceGuidance() = Request(MessageType.COMMAND_2, bytes(0x46, 0x01), "get voice guidance")

    fun setVoiceGuidance(enabled: Boolean) =
        Request(MessageType.COMMAND_2, bytes(0x48, 0x01, if (enabled) 0x00 else 0x01), "set voice guidance")

    fun getPromptVolume() = Request(MessageType.COMMAND_2, bytes(0x46, 0x20), "get prompt volume")

    fun setPromptVolume(volume: Int) =
        Request(MessageType.COMMAND_2, bytes(0x48, 0x20, volume.coerceIn(-2, 2) and 0xff, 0x00), "set prompt volume")

    fun setTouchModes(left: TouchFunction, right: TouchFunction) = setTouchModes(left.code, right.code)

    fun setTouchModes(left: Int, right: Int) = Request(
        MessageType.COMMAND_1,
        bytes(SETTING_SET, SETTING_TOUCH, 0x02, left, right),
        "set touch",
    )
}

enum class Side { LEFT, RIGHT }

enum class Gesture(val wireName: String) {
    TAP("Tap"),
    DOUBLE_TAP("DoubleTap"),
    TRIPLE_TAP("TripleTap"),
    /** One report per touch-and-hold (no duration); only reported while the voice assistant is off. */
    HOLD("Hold"),
}

sealed interface Event {
    data object InitReply : Event
    data class BudsBattery(val left: Int, val leftCharging: Boolean, val right: Int, val rightCharging: Boolean) : Event
    data class CaseBattery(val level: Int, val charging: Boolean) : Event
    data class SingleBattery(val level: Int, val charging: Boolean) : Event
    data class Noise(val control: NoiseControl, val format: NoiseFormat) : Event
    data class Touch(val modes: TouchModes) : Event
    data class Assistant(val code: Int) : Event
    /** Over-ear touch panel on/off. */
    data class PanelState(val enabled: Boolean) : Event
    data class VoiceGuidance(val enabled: Boolean) : Event
    /** Volume of voice guidance and notification tones, -2..+2. */
    data class PromptVolume(val volume: Int) : Event

    /**
     * A touch on an earbud, e.g. "keyRDoubleTap". Reported for every touch, including on a sensor
     * set to [TouchFunction.NONE] (touch-and-hold is not reported there).
     */
    data class Key(val side: Side, val gesture: Gesture) : Event
    class Other(val message: Message) : Event {
        override fun toString(): String = "Other($message)"
    }
}

object Parser {
    fun parse(message: Message): Event {
        val p = message.payload
        if (message.type == MessageType.COMMAND_2 && p.size >= 3 && p[0].u() in setOf(0x47, 0x49)) {
            return when (p[1].u()) {
                0x01 -> Event.VoiceGuidance(enabled = p[2].u() == 0x00)
                0x20 -> Event.PromptVolume(p[2].toInt()) // signed
                else -> Event.Other(message)
            }
        }
        if (message.type != MessageType.COMMAND_1 || p.isEmpty()) return Event.Other(message)
        return when (p[0].u()) {
            0x01 -> Event.InitReply
            0x23, 0x25 -> parseBattery(p)
            0x67, 0x69 -> parseNoise(p)
            0xf7, 0xf9 -> parseTouch(p)
            0xc9 -> parseLogEvent(p)
            0xd7, 0xd9 -> if (p.size == 4 && p[1].u() == Panel.SUBTYPE) Event.PanelState(p[3].u() == 0x00) else null
            else -> null
        } ?: Event.Other(message)
    }

    private fun parseBattery(p: ByteArray): Event? = when {
        p.size >= 6 && (p[1].u() == 0x09 || p[1].u() == 0x01) ->
            Event.BudsBattery(p[2].u(), p[3].u() == 1, p[4].u(), p[5].u() == 1)
        p.size >= 4 && p[1].u() == 0x0a -> Event.CaseBattery(p[2].u(), p[3].u() == 1)
        p.size >= 4 && p[1].u() == 0x00 -> Event.SingleBattery(p[2].u(), p[3].u() == 1)
        else -> null
    }

    private fun parseNoise(p: ByteArray): Event? {
        if (p.size == 9 && p[1].u() == 0x19) {
            // 19 xx on ambient focus level 00 00 (xx is 00 while Quick Attention is held)
            val mode = when {
                p[3].u() == 0x00 -> NoiseMode.OFF
                p[4].u() == 0x01 -> NoiseMode.AMBIENT
                else -> NoiseMode.NOISE_CANCELLING
            }
            return Event.Noise(NoiseControl(mode, p[5].u() == 0x01, p[6].u()), NoiseFormat(0x19, false, long = true))
        }
        if (p.size !in 6..8 || p[1].u() !in setOf(0x15, 0x17)) return null
        val withWind = p[1].u() == 0x17 && p.size > 7
        val mode = when {
            p[3].u() == 0x00 -> NoiseMode.OFF
            withWind && p[5].u() != 0x02 -> return null // wind noise reduction: not modelled
            p[4].u() == 0x00 -> NoiseMode.NOISE_CANCELLING
            p[4].u() == 0x01 -> NoiseMode.AMBIENT
            else -> return null
        }
        val focus = p[p.size - 2].u() == 0x01
        val level = p[p.size - 1].u()
        return Event.Noise(NoiseControl(mode, focus, level), NoiseFormat(p[1].u(), withWind))
    }

    private val KEY_NAME = Regex("""^key([LR])(\w+)$""")

    /** c9 01 followed by length-prefixed strings: [key name, operation, …]. */
    private fun parseLogEvent(p: ByteArray): Event? {
        if (p.size < 3 || p[1].u() != 0x01) return null
        val fields = mutableListOf<String>()
        var i = 2
        while (i < p.size) {
            val n = p[i].u()
            if (i + 1 + n > p.size) break
            fields += String(p, i + 1, n, Charsets.US_ASCII)
            i += 1 + n
        }
        val match = KEY_NAME.find(fields.firstOrNull().orEmpty()) ?: return null
        val side = if (match.groupValues[1] == "L") Side.LEFT else Side.RIGHT
        val gesture = Gesture.entries.firstOrNull { it.wireName == match.groupValues[2] } ?: return null
        return Event.Key(side, gesture)
    }

    private fun parseTouch(p: ByteArray): Event? {
        if (p.size == 3 && p[1].u() == 0x04) return Event.Assistant(p[2].u())
        if (p.size != 5 || p[1].u() != 0x03) return null
        // Over-ear models answer f6 03 with something else (WH-1000XM6: 02 04 98); only the earbud
        // touch-function codes make this a touch layout.
        if (TouchFunction.from(p[3].u()) == null || TouchFunction.from(p[4].u()) == null) return null
        return Event.Touch(TouchModes(p[3].u(), p[4].u()))
    }
}
