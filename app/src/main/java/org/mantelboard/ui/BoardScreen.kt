package org.mantelboard.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.delay
import org.mantelboard.engine.Alert
import org.mantelboard.engine.Board
import org.mantelboard.engine.Engine
import org.mantelboard.engine.Notice
import org.mantelboard.model.GRID
import org.mantelboard.model.Night
import org.mantelboard.model.NightMode
import org.mantelboard.model.Orientation
import org.mantelboard.model.Tile
import org.mantelboard.model.TileStyle
import org.mantelboard.model.TileType
import org.mantelboard.model.flag
import org.mantelboard.model.number
import java.time.LocalTime
import java.time.ZonedDateTime

/** What the "how to set me up" card shows. */
data class SetupInfo(val address: String?, val code: String)

fun isNight(n: Night, at: LocalTime): Boolean {
    if (!n.enabled) return false
    val from = runCatching { LocalTime.parse(n.from) }.getOrNull() ?: return false
    val to = runCatching { LocalTime.parse(n.to) }.getOrNull() ?: return false
    return if (from <= to) at >= from && at < to else at >= from || at < to
}

@Composable
fun BoardScreen(
    board: Board, engine: Engine?, alert: Alert?, notice: Notice?, screenOn: Boolean?, setup: SetupInfo?,
    onTap: () -> Unit, onAlertDone: (Alert) -> Unit, onNoticeDone: (Notice) -> Unit, fixedTime: ZonedDateTime? = null,
) {
    val zone = board.config.zone
    val now by produceState(fixedTime ?: ZonedDateTime.now(zone), zone, fixedTime) {
        while (fixedTime == null) {
            value = ZonedDateTime.now(zone)
            delay(1000 - System.currentTimeMillis() % 1000)
        }
    }
    val screen = board.config.screen
    val look = lookOf(screen)

    if (alert != null) LaunchedEffect(alert.number) { delay(alert.seconds * 1000L); onAlertDone(alert) }
    if (notice != null) LaunchedEffect(notice.number) { delay(notice.seconds * 1000L); onNoticeDone(notice) }

    Stage(screen.orientation, screen.turnLeft, look, onTap) { width, height ->
        CompositionLocalProvider(LocalLook provides look, LocalUnit provides minOf(width, height) / 54) {
            val scene = Scene(board, now, engine)
            val dark = screenOn?.not() ?: isNight(screen.night, now.toLocalTime())
            val black = screenOn == false || screen.night.mode == NightMode.OFF
            Crossfade(dark, animationSpec = tween(800), label = "night") { asleep ->
                if (asleep) Asleep(scene, black) else Tiles(board, scene, width, height)
            }
            // Alerts and messages wake the board even at night.
            if (alert != null) AlertView(alert, engine, screen.alertArea.let { it.x to it.y } to (screen.alertArea.w to screen.alertArea.h), width, height, screen.sound)
            AnimatedVisibility(notice != null, Modifier.align(Alignment.BottomCenter), enter = fadeIn(), exit = fadeOut()) {
                val text = remember { notice?.text.orEmpty() }
                Text(
                    notice?.text ?: text, 2.2, Modifier.padding(units(2)).shadow(units(1), RoundedCornerShape(units(0.8))).background(look.text, RoundedCornerShape(units(0.8)))
                        .padding(horizontal = units(1.6), vertical = units(0.9)), color = look.tile, weight = FontWeight.Medium, lines = 4,
                )
            }
            // An alert matters more than the setup card.
            if (setup != null && alert == null) SetupCard(setup)
        }
    }
}

/** The drawing surface. For a TV hung on its side it is drawn turned by a quarter. */
@Composable
private fun Stage(
    orientation: Orientation, turnLeft: Boolean, look: Look, onTap: () -> Unit,
    content: @Composable androidx.compose.foundation.layout.BoxScope.(Dp, Dp) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize().background(look.ground).pointerInput(Unit) { detectTapGestures { onTap() } }, contentAlignment = Alignment.Center) {
        val sideways = orientation == Orientation.PORTRAIT && maxWidth > maxHeight
        val width = if (sideways) maxHeight else maxWidth
        val height = if (sideways) maxWidth else maxHeight
        Box(Modifier.rotate(if (!sideways) 0f else if (turnLeft) -90f else 90f).requiredSize(width, height)) { content(width, height) }
    }
}

@Composable
private fun Asleep(s: Scene, black: Boolean) = Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
    // The clock wanders a little each minute, which protects OLED screens.
    if (!black) Text(
        s.clock(s.now, suffix = false), 9, Modifier.offset(units((s.now.minute % 7 - 3) * 1.5), units((s.now.minute % 5 - 2) * 1.5)),
        color = Color(0xFF5C5148), weight = FontWeight.Light,
    )
}

@Composable
private fun Tiles(board: Board, scene: Scene, width: Dp, height: Dp) {
    val screen = board.config.screen
    val look = LocalLook.current
    val inset = minOf(width, height) * (screen.margin.toFloat() / 100)
    val cellW = (width - inset * 2) / GRID
    val cellH = (height - inset * 2) / GRID
    val all = screen.tiles.orEmpty()
    val covers = all.filter { it.w == GRID && it.h == GRID && it.type == TileType.PHOTOS }
    Box(Modifier.fillMaxSize().background(look.ground)) {
        // A full-screen photo ignores the margin, so that it has no border.
        covers.forEach { TileFrame(it, scene, Modifier.fillMaxSize(), bare = true) }
        all.filterNot { it in covers }.forEach { t ->
            TileFrame(t, scene, Modifier.offset(inset + cellW * t.x, inset + cellH * t.y).size(cellW * t.w, cellH * t.h), bare = false)
        }
    }
}

@Composable
private fun TileFrame(tile: Tile, scene: Scene, modifier: Modifier, bare: Boolean) {
    val screen = scene.config.screen
    val look = LocalLook.current
    val pages = tile.pages
    val page = pages[((scene.seconds / tile.every) % pages.size).toInt()]
    val clear = page.opts.flag("clear")
    val shape = RoundedCornerShape(units(0.6))
    val frame = when {
        bare -> modifier
        clear -> modifier.padding(units(0.35))
        screen.style == TileStyle.FLOAT -> modifier.padding(units(0.35)).clip(shape).background(look.tile)
        else -> modifier.border(units(0.06), look.line).padding(units(0.06))
    }
    Box(frame) {
        Crossfade(page, animationSpec = tween(500), label = "page") { shown ->
            val picture = shown.type == TileType.PHOTOS || shown.type == TileType.CAMERA
            val zoom = shown.opts.number("size", 1.0).coerceIn(0.5, 3.0).toFloat()
            CompositionLocalProvider(LocalUnit provides LocalUnit.current * zoom, LocalLook provides if (shown.opts.flag("clear")) look.overPhoto() else look) {
                Box(if (picture || bare) Modifier.fillMaxSize() else Modifier.fillMaxSize().padding(horizontal = units(0.95), vertical = units(0.7))) { TileContent(shown, scene) }
            }
        }
    }
}

@Composable
private fun AlertView(alert: Alert, engine: Engine?, area: Pair<Pair<Int, Int>, Pair<Int, Int>>, width: Dp, height: Dp, sound: Boolean) {
    val (at, size) = area
    val full = size.first == GRID && size.second == GRID
    val look = LocalLook.current
    Box(
        Modifier.offset(width * at.first / GRID, height * at.second / GRID).size(width * size.first / GRID, height * size.second / GRID)
            .then(if (full) Modifier else Modifier.shadow(units(1)).border(units(0.2), look.accent).padding(units(0.2))).background(Color.Black),
    ) {
        if (engine != null) LiveCamera(engine, alert.camera, sound = sound && alert.camera.alert.sound, fill = false, modifier = Modifier.fillMaxSize())
        Row(Modifier.align(Alignment.TopStart).padding(units(0.8)).clip(RoundedCornerShape(units(0.4))).background(Color(0xBF000000)).padding(horizontal = units(0.9), vertical = units(0.4))) {
            Text(alert.sighting.label, 1.7, color = Color.White, weight = FontWeight.SemiBold)
            Text(alert.camera.name, 1.7, Modifier.padding(start = units(0.7)), color = Color(0xD9FFFFFF))
        }
    }
}

@Composable
private fun SetupCard(info: SetupInfo) = Box(Modifier.fillMaxSize().background(Color(0xA6000000)), contentAlignment = Alignment.Center) {
    val look = LocalLook.current
    Row(
        Modifier.widthIn(max = units(50)).background(look.tile, RoundedCornerShape(units(1))).padding(units(2.2)),
        horizontalArrangement = Arrangement.spacedBy(units(2.4)), verticalAlignment = Alignment.CenterVertically,
    ) {
        if (info.address == null) {
            Text("This device has no network connection. Connect it to your Wi-Fi or router first.", 1.6, lines = 4)
            return@Row
        }
        QrCode("${info.address}/#code=${info.code}", Modifier.size(units(13)))
        Column(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(units(0.5))) {
            Text("Set up this board from your computer", 1.9, weight = FontWeight.SemiBold, lines = 2)
            Text("On the same network, open this address in a browser:", 1.2, color = look.quiet, lines = 2)
            Text(info.address.removePrefix("http://"), 2.2, color = look.accent, weight = FontWeight.SemiBold)
            Text("Then type this code:", 1.2, Modifier.padding(top = units(0.4)), color = look.quiet)
            Text(info.code.chunked(3).joinToString(" "), 3, weight = FontWeight.SemiBold)
            Text("Or scan with your phone. Press Back to close.", 1.05, Modifier.fillMaxWidth(), color = look.quiet, lines = 2)
        }
    }
}

@Composable
private fun QrCode(text: String, modifier: Modifier) {
    val code = remember(text) { QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 2)) }
    Canvas(modifier.background(Color.White)) {
        val cell = size.width / code.width
        for (y in 0 until code.height) for (x in 0 until code.width) {
            // Drawn a hair too large, so that no light gaps show between cells.
            if (code[x, y]) drawRect(Color.Black, Offset(x * cell, y * cell), Size(cell + 0.5f, cell + 0.5f))
        }
    }
}
