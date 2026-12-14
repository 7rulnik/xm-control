package app.xmcontrol.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.xmcontrol.core.GestureSettings

/** Restarts the background service after a reboot or an app update, if it was on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        GestureSettings.init(context)
        if (GestureSettings.config.value.background) GestureService.start(context)
    }
}
