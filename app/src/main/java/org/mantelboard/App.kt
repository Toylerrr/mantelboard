package org.mantelboard

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import org.mantelboard.engine.Engine
import org.mantelboard.engine.Store
import org.mantelboard.server.Access
import org.mantelboard.server.WebServer
import org.mantelboard.ui.BoardActivity
import java.io.IOException

class App : Application() {
    lateinit var engine: Engine
        private set
    lateinit var access: Access
        private set

    /** The port that the settings page is on, or null if none was free. */
    val port = MutableStateFlow<Int?>(null)

    /** Set by the board while it is on screen. */
    @Volatile var screenshot: () -> ByteArray? = { null }

    private var server: WebServer? = null

    override fun onCreate() {
        super.onCreate()
        val presets = assets.open("web/presets.json").bufferedReader().use { it.readText() }
        val store = Store(filesDir, presets)
        engine = Engine(store, canStartAtBoot = canStartAtBoot(this))
        access = Access(store)
    }

    /** Called each time the board opens, in case the port was taken before. */
    @Synchronized
    fun startServer() {
        if (server?.isAlive == true) return
        for (candidate in WebServer.PORT..WebServer.PORT + 4) {
            val next = WebServer(engine, access, candidate, ::asset, screenshot = { screenshot() })
            try {
                next.start(20_000, true)
                server = next
                port.value = candidate
                return
            } catch (e: IOException) {
                Log.w("App", "Port $candidate is not free", e)
            }
        }
        port.value = null
    }

    private fun asset(name: String) = try {
        assets.open("web/$name")
    } catch (_: IOException) {
        null
    }

    companion object {
        /** From Android 10 an app may open itself only with the "display over other apps" permission. */
        fun canStartAtBoot(context: Context) = Build.VERSION.SDK_INT < 29 || Settings.canDrawOverlays(context)
    }
}

/** Brings the board back after a power cut. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED || !App.canStartAtBoot(context)) return
        context.startActivity(Intent(context, BoardActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
