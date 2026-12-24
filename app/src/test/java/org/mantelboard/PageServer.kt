package org.mantelboard

import androidx.test.core.app.ApplicationProvider
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mantelboard.data.OpenMeteo
import org.mantelboard.engine.Engine
import org.mantelboard.engine.Store
import org.mantelboard.server.Access
import org.mantelboard.server.WebServer
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Serves the settings page on your computer with a pretend house behind it, for
 * working on the page without a TV:
 *
 *     ./gradlew :app:testDebugUnitTest --tests '*PageServer' -Dmantelboard.serve=/tmp/page
 *
 * The code, port and pretend house's address are written to that file. Delete it to stop.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class PageServer {
    @get:Rule val folder = TemporaryFolder()

    @Test fun serve() {
        val note = System.getProperty("mantelboard.serve")
        assumeNotNull(note)
        val assets = ApplicationProvider.getApplicationContext<android.app.Application>().assets
        val home = FakeHome()
        val store = Store(folder.root, assets.open("web/presets.json").bufferedReader().readText())
        val engine = Engine(store, OpenMeteo(home.base, home.base))
        val access = Access(store)
        val web = WebServer(engine, access, WebServer.PORT, { runCatching { assets.open("web/$it") }.getOrNull() }, OpenMeteo(home.base, home.base)) { FakeHome.scene(1) }
        web.start(5000, true)
        val file = File(note!!)
        file.writeText("${access.code.value} ${WebServer.PORT} ${home.base}\n")
        while (file.exists()) {
            Thread.sleep(500)
            // Lets a script see alerts raised from the page.
            engine.alert.value?.let { File("$note.alert").writeText(it.camera.name) }
        }
        web.stop()
        engine.close()
        home.close()
    }
}
