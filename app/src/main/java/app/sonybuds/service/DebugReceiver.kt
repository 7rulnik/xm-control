package app.sonybuds.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.sonybuds.core.BudsSession

/**
 * adb-only protocol probe (guarded by the DUMP permission, which the shell has):
 *   adb shell am broadcast -a app.sonybuds.RAW -n app.sonybuds/.service.DebugReceiver --es hex f603
 * Optional `--es device AA:BB:CC:DD:EE:FF` (or a name part, e.g. `XM3`) switches device first.
 * Replies show up in `adb logcat -s SonyBuds`.
 */
class DebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        intent.getStringExtra("device")?.let { BudsSession.selectDeviceByAddressOrName(it) }
        val hex = intent.getStringExtra("hex") ?: return
        BudsSession.debugSend(hex)
    }
}
