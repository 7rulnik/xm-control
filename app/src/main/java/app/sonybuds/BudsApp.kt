package app.sonybuds

import android.app.Application
import app.sonybuds.core.BudsSession
import app.sonybuds.core.GestureSettings

class BudsApp : Application() {
    override fun onCreate() {
        super.onCreate()
        BudsSession.init(this)
        GestureSettings.init(this)
    }
}
