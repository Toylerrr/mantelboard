package org.mantelboard.ui

import android.graphics.Matrix
import android.util.Log
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.datasource.DefaultHttpDataSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.mantelboard.data.Cameras
import org.mantelboard.data.explain
import org.mantelboard.engine.Engine
import org.mantelboard.model.CameraConfig
import org.mantelboard.model.CameraType

class Shot(val image: ImageBitmap? = null, val at: Long = 0, val problem: String? = null)

/** Still pictures, refreshed for as long as the caller is on screen. */
@Composable
fun cameraShots(engine: Engine, camera: CameraConfig, seconds: Double): Shot {
    val shot by produceState(Shot(), camera, seconds) {
        while (true) {
            value = try {
                val picture = decodePicture(engine.cameras.picture(camera), 1280)
                if (picture != null) Shot(picture.asImageBitmap(), System.currentTimeMillis()) else Shot(value.image, value.at, "That picture could not be read")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Shot(value.image, value.at, explain(e))
            }
            delay((seconds * 1000).toLong())
        }
    }
    return shot
}

/** Live video. Tries each way the camera offers, and shows quick still pictures while none of them plays. */
@Composable
fun LiveCamera(engine: Engine, camera: CameraConfig, sound: Boolean, fill: Boolean, modifier: Modifier = Modifier) {
    var ways by remember(camera) { mutableStateOf<List<Cameras.Live>>(emptyList()) }
    var tried by remember(camera) { mutableStateOf(0) }
    var failed by remember(camera) { mutableStateOf(false) }
    var playing by remember(camera) { mutableStateOf(false) }
    var round by remember(camera) { mutableStateOf(0) }
    val first = remember(camera, round) { engine.cameras.lastPlayed(camera) }

    LaunchedEffect(camera, round) {
        ways = try {
            engine.cameras.live(camera)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        failed = ways.isEmpty()
    }
    LaunchedEffect(failed) {
        if (failed) {
            delay(30_000) // Try again now and then.
            tried = 0
            failed = false
            round++
        }
    }
    val at = if (ways.isEmpty()) 0 else (first + tried) % ways.size
    fun next() {
        playing = false
        if (tried + 1 < ways.size) tried++ else failed = true
    }
    LaunchedEffect(ways, at, playing, failed) {
        if (ways.isEmpty() || playing || failed) return@LaunchedEffect
        delay(15_000) // Some devices accept the request and then send nothing.
        next()
    }

    Box(modifier, contentAlignment = Alignment.Center) {
        // A still picture fills the seconds before the video starts.
        if (!playing && camera.type != CameraType.RTSP) {
            val shot = cameraShots(engine, camera, if (failed) 1.0 else 5.0)
            shot.image?.let { Image(it, camera.name, Modifier.fillMaxSize(), contentScale = if (fill) ContentScale.Crop else ContentScale.Fit) }
        }
        if (ways.isNotEmpty() && !failed) {
            key(at, round) { Stream(ways[at], sound, fill, Modifier.fillMaxSize(), onPlaying = { playing = true; engine.cameras.played(camera, at) }, onFail = ::next) }
        } else if (failed && camera.type == CameraType.RTSP) {
            Text("No video from ${camera.name}", 1.1, color = LocalLook.current.quiet, modifier = Modifier.align(Alignment.Center))
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun Stream(way: Cameras.Live, sound: Boolean, fill: Boolean, modifier: Modifier, onPlaying: () -> Unit, onFail: () -> Unit) {
    val context = LocalContext.current
    var video by remember(way) { mutableStateOf(VideoSize.UNKNOWN) }
    val player = remember(way) {
        // Short buffers: this is a doorbell, not a film.
        val load = DefaultLoadControl.Builder().setBufferDurationsMs(1000, 5000, 250, 500).build()
        ExoPlayer.Builder(context).setLoadControl(load).build().apply {
            setMediaSource(when (way) {
                is Cameras.Live.Own -> reolinkSource(way.login, way.channel, way.quality, sound)
                is Cameras.Live.Address -> {
                    val item = MediaItem.Builder().setUri(way.url)
                    if (way.url.startsWith("rtsp", true)) RtspMediaSource.Factory().setForceUseRtpTcp(true).setTimeoutMs(8000).createMediaSource(item.build())
                    else HlsMediaSource.Factory(DefaultHttpDataSource.Factory()).createMediaSource(item.setMimeType(MimeTypes.APPLICATION_M3U8).build())
                }
            })
            setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), sound)
            if (!sound) trackSelectionParameters = trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
            addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() = onPlaying()
                override fun onVideoSizeChanged(videoSize: VideoSize) { video = videoSize }
                override fun onPlayerError(error: PlaybackException) {
                    Log.w("Video", "${if (way is Cameras.Live.Own) "Own protocol" else "Address"} failed: ${error.errorCodeName}, ${error.cause?.message?.take(120)}")
                    onFail()
                }
                override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_ENDED) onFail() }
            })
            playWhenReady = true
            prepare()
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    // A TextureView, unlike a SurfaceView, turns with the board when the TV hangs on its side.
    AndroidView(
        factory = { TextureView(it).also(player::setVideoTextureView) },
        update = { view -> view.fit(video, fill); view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> view.fit(video, fill) } },
        modifier = modifier,
    )
}

/** A TextureView stretches its picture. This puts the right shape back. */
private fun TextureView.fit(video: VideoSize, fill: Boolean) {
    if (video.width == 0 || video.height == 0 || width == 0 || height == 0) return
    val sx = width / (video.width * video.pixelWidthHeightRatio)
    val sy = height / video.height.toFloat()
    val s = if (fill) maxOf(sx, sy) else minOf(sx, sy)
    setTransform(Matrix().apply { setScale(s / sx, s / sy, width / 2f, height / 2f) })
}
