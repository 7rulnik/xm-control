package app.xmcontrol.bt

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.Context
import androidx.annotation.RequiresPermission
import app.xmcontrol.protocol.SonyService
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

private val SONY_NAME = Regex("""^(WF-|WH-|LinkBuds|ULT WEAR|INZONE)""")
private val OVER_EAR_NAME = Regex("""^(WH-|ULT WEAR)""")

/** Over-ear headphones: one battery, a touch panel instead of per-earbud sensors. */
fun isOverEar(name: String?): Boolean = OVER_EAR_NAME.containsMatchIn(name.orEmpty())

/**
 * Picks the Sony earbuds to talk to: a paired device that exposes the Sony control service (or
 * has a Sony name), preferring one that is connected for audio right now.
 */
object DeviceFinder {
    /** Paired Sony devices with the control service, by name. */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun candidates(adapter: BluetoothAdapter): List<BluetoothDevice> =
        adapter.bondedDevices.filter { it.isSony() }.sortedBy { it.alias ?: it.name }

    /** The preferred device if it is still paired, else one connected right now, else any. */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun find(context: Context, adapter: BluetoothAdapter, preferred: String?): BluetoothDevice? {
        val candidates = candidates(adapter)
        candidates.firstOrNull { it.address == preferred }?.let { return it }
        if (candidates.size <= 1) return candidates.firstOrNull()
        val connected = connectedAudioDevices(context, adapter)
        return candidates.firstOrNull { it in connected } ?: candidates.first()
    }

    /** Devices connected to this phone for media or calls. */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun connectedAudioDevices(context: Context, adapter: BluetoothAdapter): Set<BluetoothDevice> =
        connectedDevices(context, adapter, BluetoothProfile.A2DP) +
            connectedDevices(context, adapter, BluetoothProfile.HEADSET)

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun BluetoothDevice.isSony(): Boolean {
        if (type == BluetoothDevice.DEVICE_TYPE_LE) return false // LE Audio twins of the same buds
        val hasService = uuids?.any { it.uuid == SonyService.UUID_V2 || it.uuid == SonyService.UUID_V1 } == true
        return hasService || SONY_NAME.containsMatchIn(name.orEmpty())
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun connectedDevices(context: Context, adapter: BluetoothAdapter, profile: Int): Set<BluetoothDevice> =
        withTimeoutOrNull(2000) {
            suspendCancellableCoroutine { cont ->
                val listener = object : BluetoothProfile.ServiceListener {
                    @Suppress("MissingPermission")
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                        val devices = proxy.connectedDevices.toSet()
                        adapter.closeProfileProxy(profile, proxy)
                        if (cont.isActive) cont.resume(devices)
                    }

                    override fun onServiceDisconnected(profile: Int) = Unit
                }
                if (!adapter.getProfileProxy(context, listener, profile)) {
                    cont.resume(emptySet())
                }
            }
        } ?: emptySet()
}
