package app.xmcontrol.bt

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.util.Log
import androidx.annotation.RequiresPermission
import app.xmcontrol.protocol.Event
import app.xmcontrol.protocol.Frame
import app.xmcontrol.protocol.FrameReader
import app.xmcontrol.protocol.Message
import app.xmcontrol.protocol.MessageType
import app.xmcontrol.protocol.Parser
import app.xmcontrol.protocol.Request
import app.xmcontrol.protocol.Requests
import app.xmcontrol.protocol.SonyService
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "XmControl"
private const val ACK_TIMEOUT_MS = 1500L
private const val SEND_ATTEMPTS = 3

/**
 * One RFCOMM session with the earbuds' control service.
 *
 * Every incoming command is ACKed straight away, including unsolicited ones (the earbuds send a
 * "connected devices" list right after connecting and will not send anything else until it is
 * ACKed). Outgoing requests are sent one at a time, each waiting for its ACK.
 */
class SonyConnection(private val device: BluetoothDevice, private val scope: CoroutineScope) {
    private var socket: BluetoothSocket? = null
    private var readerJob: Job? = null
    private val writeLock = Any()
    private val sendMutex = Mutex()

    @Volatile private var pendingAck: CompletableDeferred<Int>? = null
    private var seq = 0

    private val _events = MutableSharedFlow<Event>(extraBufferCapacity = 64)
    val events: SharedFlow<Event> = _events

    private val _closed = CompletableDeferred<Throwable?>()
    /** Completes when the link drops; the value is the error, or null if [close] was called. */
    val closed: CompletableDeferred<Throwable?> get() = _closed

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    /** True when the device only offers the old protocol (WH-1000XM3 and earlier). */
    var oldProtocol = false
        private set

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun open() = withContext(Dispatchers.IO) {
        val uuids = device.uuids?.map { it.uuid }.orEmpty()
        oldProtocol = SonyService.UUID_V2 !in uuids && SonyService.UUID_V1 in uuids
        val s = device.createRfcommSocketToServiceRecord(if (oldProtocol) SonyService.UUID_V1 else SonyService.UUID_V2)
        s.connect()
        socket = s
        readerJob = scope.launch(Dispatchers.IO) { readLoop(s) }
        handshake()
    }

    private suspend fun handshake() = coroutineScope {
        val reply = async(start = CoroutineStart.UNDISPATCHED) {
            events.first { it is Event.InitReply }
        }
        send(Requests.init())
        withTimeout(3000) { reply.await() }
    }

    suspend fun send(request: Request) = withContext(Dispatchers.IO) {
        sendMutex.withLock {
            repeat(SEND_ATTEMPTS) { attempt ->
                val ack = CompletableDeferred<Int>()
                pendingAck = ack
                Log.d(TAG, "-> $request seq=$seq${if (attempt > 0) " (retry $attempt)" else ""}")
                write(Frame.encode(Message(request.type, seq, request.payload)))
                val nextSeq = withTimeoutOrNull(ACK_TIMEOUT_MS) { ack.await() }
                if (nextSeq != null) {
                    seq = nextSeq
                    return@withLock
                }
            }
            throw IOException("Earbuds did not acknowledge ${request.label}")
        }
    }

    fun close() {
        readerJob?.cancel()
        runCatching { socket?.close() }
        socket = null
        _closed.complete(null)
    }

    private fun readLoop(s: BluetoothSocket) {
        val reader = FrameReader()
        val buf = ByteArray(1024)
        try {
            val input = s.inputStream
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                for (frame in reader.feed(buf, n)) handleFrame(frame)
            }
            _closed.complete(IOException("Connection closed by earbuds"))
        } catch (e: IOException) {
            _closed.complete(e)
        }
    }

    private fun handleFrame(frame: ByteArray) {
        val message = Frame.decode(frame)
        if (message == null) {
            Log.w(TAG, "<- malformed frame ${frame.joinToString("") { "%02x".format(it) }}")
            return
        }
        when (message.type) {
            MessageType.ACK -> pendingAck?.complete(message.seq)
            MessageType.COMMAND_1, MessageType.COMMAND_2 -> {
                write(Frame.encode(Message(MessageType.ACK, 1 - message.seq, ByteArray(0))))
                val event = Parser.parse(message)
                Log.d(TAG, "<- $message => $event")
                _events.tryEmit(event)
            }
        }
    }

    private fun write(bytes: ByteArray) {
        val out = socket?.outputStream ?: throw IOException("Not connected")
        synchronized(writeLock) {
            out.write(bytes)
            out.flush()
        }
    }
}
