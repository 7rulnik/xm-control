package app.sonybuds.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.sonybuds.MainActivity
import app.sonybuds.R
import app.sonybuds.core.BudsSession
import app.sonybuds.core.BudsState
import app.sonybuds.core.GestureSettings
import app.sonybuds.core.Status
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Keeps the control connection open in the background so taps on an earbud set to "None" can run
 * custom actions. Reconnects whenever the earbuds connect to the phone.
 */
class GestureService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val bluetoothEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            BudsSession.poke()
        }
    }

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Gestures in background", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            },
        )
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification("Starting…"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )

        ContextCompat.registerReceiver(
            this,
            bluetoothEvents,
            IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
                addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        BudsSession.acquire(BudsSession.OWNER_SERVICE)

        scope.launch {
            combine(BudsSession.state, GestureSettings.config) { state, config ->
                (if (config.locked) "Touch locked · " else "") + describe(state) to config.locked
            }.distinctUntilChanged().collect { (text, locked) ->
                manager.notify(NOTIFICATION_ID, notification(text, locked))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                GestureSettings.setBackground(false)
                stopSelf()
            }
            ACTION_TOGGLE_LOCK -> BudsSession.setLocked(!GestureSettings.config.value.locked)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        unregisterReceiver(bluetoothEvents)
        BudsSession.release(BudsSession.OWNER_SERVICE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun describe(state: BudsState): String = when (state.status) {
        Status.Connected -> listOfNotNull(
            "Gestures active",
            state.left?.let { "L ${it.level}%" },
            state.right?.let { "R ${it.level}%" },
        ).joinToString(" · ")
        Status.Connecting -> "Connecting…"
        Status.NotConnected, Status.Idle -> "Waiting for earbuds"
        Status.BluetoothOff -> "Bluetooth is off"
        Status.NoDevice -> "No paired earbuds"
        Status.NeedsPermission -> "Needs the Nearby devices permission"
        is Status.Failed -> "Couldn't connect, will retry"
    }

    private fun notification(text: String, locked: Boolean = false): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, GestureService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val lock = PendingIntent.getService(
            this, 2, Intent(this, GestureService::class.java).setAction(ACTION_TOGGLE_LOCK), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_buds)
            .setContentTitle("Buds")
            .setContentText(text)
            .setContentIntent(open)
            .addAction(0, if (locked) "Unlock touch" else "Lock touch", lock)
            .addAction(0, "Stop", stop)
            .setOngoing(true)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        private const val CHANNEL = "gestures"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "app.sonybuds.STOP"
        private const val ACTION_TOGGLE_LOCK = "app.sonybuds.TOGGLE_LOCK"

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, GestureService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, GestureService::class.java))
        }
    }
}
