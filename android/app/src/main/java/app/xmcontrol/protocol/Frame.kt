package app.xmcontrol.protocol

import java.io.ByteArrayOutputStream

/**
 * Sony headphones serial protocol framing (RFCOMM).
 *
 * Frame: 0x3E | escaped(type, seq, len[4, big-endian], payload, checksum) | 0x3C
 * checksum = sum of type..payload bytes, mod 256.
 * Bytes 0x3C/0x3D/0x3E inside a frame are sent as 0x3D followed by (byte & 0xEF).
 *
 * Both sides are stop-and-wait: every COMMAND_1/COMMAND_2 frame must be answered with an
 * ACK carrying seq = 1 - receivedSeq, and the sender does not send its next frame until then.
 */
enum class MessageType(val code: Int) {
    ACK(0x01),
    COMMAND_1(0x0c),
    COMMAND_2(0x0e);

    companion object {
        fun from(code: Int): MessageType? = entries.firstOrNull { it.code == code }
    }
}

class Message(val type: MessageType, val seq: Int, val payload: ByteArray) {
    override fun toString(): String = "$type seq=$seq ${payload.toHex()}"
}

object Frame {
    const val HEADER = 0x3e
    const val TRAILER = 0x3c
    const val ESCAPE = 0x3d
    private const val ESCAPE_MASK = 0xef

    fun encode(message: Message): ByteArray {
        val len = message.payload.size
        val body = ByteArray(6 + len)
        body[0] = message.type.code.toByte()
        body[1] = message.seq.toByte()
        body[2] = (len ushr 24).toByte()
        body[3] = (len ushr 16).toByte()
        body[4] = (len ushr 8).toByte()
        body[5] = len.toByte()
        message.payload.copyInto(body, 6)

        val out = ByteArrayOutputStream(body.size + 4)
        out.write(HEADER)
        escapeInto(out, body)
        escapeInto(out, byteArrayOf(checksum(body, 0, body.size)))
        out.write(TRAILER)
        return out.toByteArray()
    }

    /** Decodes one complete frame (header and trailer included). Returns null if it is malformed. */
    fun decode(frame: ByteArray): Message? {
        if (frame.size < 2 || frame.first().u() != HEADER || frame.last().u() != TRAILER) return null
        val inner = unescape(frame, 1, frame.size - 1) ?: return null
        // type, seq, len[4], payload, checksum
        if (inner.size < 7) return null
        if (checksum(inner, 0, inner.size - 1) != inner.last()) return null
        val len = (inner[2].u() shl 24) or (inner[3].u() shl 16) or (inner[4].u() shl 8) or inner[5].u()
        if (len != inner.size - 7) return null
        val type = MessageType.from(inner[0].u()) ?: return null
        return Message(type, inner[1].u(), inner.copyOfRange(6, 6 + len))
    }

    private fun checksum(bytes: ByteArray, from: Int, to: Int): Byte {
        var sum = 0
        for (i in from until to) sum += bytes[i].u()
        return sum.toByte()
    }

    private fun escapeInto(out: ByteArrayOutputStream, bytes: ByteArray) {
        for (b in bytes) {
            val v = b.u()
            if (v == HEADER || v == TRAILER || v == ESCAPE) {
                out.write(ESCAPE)
                out.write(v and ESCAPE_MASK)
            } else {
                out.write(v)
            }
        }
    }

    private fun unescape(bytes: ByteArray, from: Int, to: Int): ByteArray? {
        val out = ByteArrayOutputStream(to - from)
        var i = from
        while (i < to) {
            val v = bytes[i].u()
            if (v == ESCAPE) {
                i++
                if (i >= to) return null
                out.write(bytes[i].u() or (ESCAPE_MASK.inv() and 0xff))
            } else {
                out.write(v)
            }
            i++
        }
        return out.toByteArray()
    }
}

/** Splits a byte stream into frames. Header/trailer never appear escaped inside a frame. */
class FrameReader {
    private val buffer = ByteArrayOutputStream()
    private var inFrame = false

    fun feed(bytes: ByteArray, count: Int = bytes.size): List<ByteArray> {
        val frames = mutableListOf<ByteArray>()
        for (i in 0 until count) {
            val v = bytes[i].u()
            when {
                v == Frame.HEADER -> {
                    buffer.reset()
                    buffer.write(v)
                    inFrame = true
                }
                inFrame -> {
                    buffer.write(v)
                    if (v == Frame.TRAILER) {
                        frames += buffer.toByteArray()
                        buffer.reset()
                        inFrame = false
                    }
                }
            }
        }
        return frames
    }
}

internal fun Byte.u(): Int = toInt() and 0xff

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.u()) }

internal fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }
