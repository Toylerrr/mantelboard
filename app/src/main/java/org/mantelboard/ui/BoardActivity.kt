package org.mantelboard.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.PixelCopy
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalFocusManager
import org.mantelboard.App
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow

class BoardActivity : ComponentActivity() {
    private val app get() = application as App
    private val address = MutableStateFlow<String?>(null)
    private val showSetup = MutableStateFlow(false)
    private var focus: FocusManager? = null

    private val networkWatcher = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = findAddress()
        override fun onLost(network: Network) = findAddress()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        app.startServer()
        showSetup.value = !app.access.connected.value
        val engine = app.engine
        setContent {
            val board by engine.board.collectAsState()
            val alert by engine.alert.collectAsState()
            val notice by engine.notice.collectAsState()
            val screenOn by engine.screenOn.collectAsState()
            val setupOpen by showSetup.collectAsState()
            val host by address.collectAsState()
            val port by app.port.collectAsState()
            val code by app.access.code.collectAsState()
            val layout by engine.layout.collectAsState()
            focus = LocalFocusManager.current
            // The switch that had the focus slides away with its layout.
            LaunchedEffect(layout) { focus?.clearFocus() }
            val signIns by app.access.signIns.collectAsState()
            LaunchedEffect(signIns) { if (signIns > 0) showSetup.value = false }

            BackHandler(setupOpen || alert != null || notice != null) {
                if (alert != null) engine.alert.value = null
                else if (setupOpen) showSetup.value = false
                else engine.notice.value = null
            }
            BoardScreen(
                board, engine, alert, notice, screenOn,
                setup = if (setupOpen) SetupInfo(if (host != null && port != null) "http://$host:$port" else null, code) else null,
                onTap = ::activate,
                onAlertDone = { engine.alert.compareAndSet(it, null) },
                onNoticeDone = { engine.notice.compareAndSet(it, null) },
                layout = layout, onTurn = ::turn,
            )
        }
    }

    /** A tap or the OK button: closes an alert, or shows how to open the settings. */
    private fun activate() {
        val engine = app.engine
        when {
            engine.alert.value != null -> engine.alert.value = null
            engine.screenOn.value == false -> engine.screenOn.value = null
            else -> showSetup.value = !showSetup.value
        }
    }

    private fun turn(step: Int) {
        if (app.engine.alert.value == null && !showSetup.value) app.engine.turnLayout(step)
    }

    /** With several layouts, left and right change the layout, and up and down go through the switches on it. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val several = app.engine.config.screen.more.isNotEmpty()
        val action: () -> Unit = when (event.keyCode.takeIf { several }) {
            KeyEvent.KEYCODE_DPAD_LEFT -> { { turn(-1) } }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { { turn(1) } }
            KeyEvent.KEYCODE_DPAD_UP -> { { focus?.moveFocus(FocusDirection.Previous) } }
            KeyEvent.KEYCODE_DPAD_DOWN -> { { focus?.moveFocus(FocusDirection.Next) } }
            else -> return super.dispatchKeyEvent(event)
        }
        // Holding a button down does not race through the layouts.
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) action()
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean = when (keyCode) {
        // Only reached when no switch on the board has the focus.
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MENU -> { activate(); true }
        else -> super.onKeyUp(keyCode, event)
    }

    override fun onStart() {
        super.onStart()
        app.startServer()
        app.screenshot = ::takeScreenshot
        findAddress()
        val request = android.net.NetworkRequest.Builder().build()
        getSystemService(ConnectivityManager::class.java).registerNetworkCallback(request, networkWatcher)
    }

    override fun onStop() {
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkWatcher)
        app.screenshot = { null }
        app.engine.alert.value = null
        super.onStop()
    }

    private fun findAddress() {
        val manager = getSystemService(ConnectivityManager::class.java)
        address.value = manager.getLinkProperties(manager.activeNetwork)?.linkAddresses
            ?.map { it.address }?.filterIsInstance<Inet4Address>()?.firstOrNull { !it.isLoopbackAddress }?.hostAddress
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideBars()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        hideBars()
    }

    @Suppress("DEPRECATION") // The replacement needs Android 11.
    private fun hideBars() {
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
    }

    /** Called by the settings page, on a server thread. */
    private fun takeScreenshot(): ByteArray? {
        val view = window.decorView
        if (Build.VERSION.SDK_INT < 26 || view.width == 0) return null
        val scale = minOf(1f, 1280f / maxOf(view.width, view.height))
        val bitmap = Bitmap.createBitmap((view.width * scale).toInt(), (view.height * scale).toInt(), Bitmap.Config.ARGB_8888)
        val done = CountDownLatch(1)
        var ok = false
        PixelCopy.request(window, null, bitmap, { ok = it == PixelCopy.SUCCESS; done.countDown() }, Handler(Looper.getMainLooper()))
        if (!done.await(3, TimeUnit.SECONDS) || !ok) return null
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
    }
}
