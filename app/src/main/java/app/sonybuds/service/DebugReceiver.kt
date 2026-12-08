package app.sonybuds.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.sonybuds.core.BudsSession

/**
 * adb-only protocol probe (guarded by the DUMP permission, which the shell has):
 *   adb shell am broadcast -a app.sonybuds.RAW -n app.sonybuds/.service.DebugReceiver --es hex f603
 * Replies show up in `adb logcat -s SonyBuds`.
 */
class DebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val hex = intent.getStringExtra("hex") ?: return
        BudsSession.debugSend(hex)
    }
}
