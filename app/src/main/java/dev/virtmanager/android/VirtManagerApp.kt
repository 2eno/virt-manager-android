package dev.virtmanager.android

import android.app.Application
import android.content.pm.ApplicationInfo
import dev.virtmanager.android.data.ConnectionManager
import dev.virtmanager.android.data.ConnectionRepository
import dev.virtmanager.android.util.AppLog

class VirtManagerApp : Application() {
    lateinit var repository: ConnectionRepository
        private set
    lateinit var connections: ConnectionManager
        private set

    override fun onCreate() {
        super.onCreate()
        // Release builds log warnings and errors only.
        val debuggable = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        AppLog.minLevel = if (debuggable) AppLog.Level.DEBUG else AppLog.Level.WARN
        repository = ConnectionRepository(this)
        connections = ConnectionManager(repository)
    }
}
