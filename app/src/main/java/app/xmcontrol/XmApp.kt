package app.xmcontrol

import android.app.Application
import app.xmcontrol.core.Announcer
import app.xmcontrol.core.DeviceSession
import app.xmcontrol.core.GestureSettings

class XmApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DeviceSession.init(this)
        GestureSettings.init(this)
        Announcer.init(this)
    }
}
