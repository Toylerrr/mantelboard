package org.mantelboard.ui

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.ts.AdtsReader
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.H264Reader
import androidx.media3.extractor.ts.H265Reader
import androidx.media3.extractor.ts.SeiReader
import androidx.media3.extractor.ts.TsPayloadReader
import org.mantelboard.data.Baichuan
import org.mantelboard.data.BaichuanLogin
import org.mantelboard.data.Quality
import org.mantelboard.data.Trouble
import java.io.IOException
import kotlin.math.abs

/** Plays live video that comes over Reolink's own protocol. [channel] counts from 0. */
@OptIn(UnstableApi::class)
fun reolinkSource(login: BaichuanLogin, channel: Int, quality: Quality, sound: Boolean): MediaSource =
    ProgressiveMediaSource.Factory({ ReolinkData(login, channel, quality) }, ExtractorsFactory { arrayOf(ReolinkExtractor(sound)) })
        // The board has its own way of trying again.
        .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(0))
        .createMediaSource(MediaItem.fromUri("reolink://${login.host}/$channel"))

@OptIn(UnstableApi::class)
private class ReolinkData(private val login: BaichuanLogin, private val channel: Int, private val quality: Quality) : BaseDataSource(true), DataSource {
    private var connection: Baichuan? = null
    private var piece = ByteArray(0)
    private var at = 0

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        try {
            connection = Baichuan.open(login).also { it.startVideo(channel, quality) }
        } catch (e: Trouble) {
            throw IOException(e.message, e)
        }
        transferStarted(dataSpec)
        return C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (at == piece.size) {
            piece = connection!!.nextVideo(patience = 10)
            at = 0
        }
        val n = minOf(length, piece.size - at)
        piece.copyInto(buffer, offset, at, at + n)
        at += n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = connection?.let { Uri.parse("reolink://${login.host}/$channel") }

    override fun close() {
        val open = connection ?: return
        connection = null
        open.close()
        transferEnded()
    }
}

/**
 * Unpacks the camera's container. Each frame has a header that starts with four
 * characters: "00dc" for a keyframe, "01dc" for another frame, "05wb" for AAC
 * sound, "01wb" for ADPCM sound and "1001" or "1002" for facts about the stream.
 * The first digit of a video frame is the lens.
 */
@OptIn(UnstableApi::class)
class ReolinkExtractor(private val sound: Boolean) : Extractor {
    private class Frame(val video: Boolean, val time: Long, val data: ByteArray)

    private lateinit var output: ExtractorOutput
    private val head = ByteArray(24)
    private var filled = 0
    private var video: ElementaryStreamReader? = null
    private var audio: ElementaryStreamReader? = null
    private var mime = ""
    private var lens = 0
    private var ready = false
    private var hasSound = false
    /** Frames that wait until it is known whether there is sound. */
    private val waiting = mutableListOf<Frame>()
    private var lastMicros = 0L
    private var time = 0L
    private var soundTime = 0L

    override fun sniff(input: ExtractorInput) = true

    override fun init(output: ExtractorOutput) {
        this.output = output
        output.seekMap(SeekMap.Unseekable(C.TIME_UNSET))
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (filled < 8) {
            if (!input.readFully(head, filled, 8 - filled, true)) return Extractor.RESULT_END_OF_INPUT
            filled = 8
        }
        val digit = head[0].toInt() - '0'.code
        val kind = String(head, 1, 3, Charsets.ISO_8859_1)
        val named = String(head, 4, 3, Charsets.ISO_8859_1)
        when {
            digit in 0..9 && (kind == "0dc" || kind == "1dc") && named == "H26" -> {
                input.readFully(head, 8, 16)
                val size = int(8)
                val extra = int(12)
                if (size !in 1..MOST_BYTES || extra !in 0..MOST_EXTRA) throw IOException("The video could not be read")
                input.skipFully(extra)
                val data = body(input, size)
                onVideo(digit, kind == "0dc", int(16).toLong() and 0xFFFFFFFF, data)
            }
            digit == 0 && (kind == "5wb" || kind == "1wb") -> {
                val size = (head[4].toInt() and 255) or (head[5].toInt() and 255 shl 8)
                val data = body(input, size)
                if (kind == "5wb") onSound(data)
            }
            digit == 1 && (kind == "001" || kind == "002") -> input.skipFully(32 - 8)
            else -> {
                // Lost the place: look for the next header one byte further on.
                head.copyInto(head, 0, 1, 8)
                filled = 7
                return Extractor.RESULT_CONTINUE
            }
        }
        filled = 0
        return Extractor.RESULT_CONTINUE
    }

    /** Frames are padded to eight bytes. */
    private fun body(input: ExtractorInput, size: Int): ByteArray {
        val data = ByteArray(size)
        input.readFully(data, 0, size)
        input.skipFully((8 - size % 8) % 8)
        return data
    }

    private fun int(at: Int) = (0..3).sumOf { (head[at + it].toInt() and 255) shl (8 * it) }

    private fun onVideo(digit: Int, keyframe: Boolean, micros: Long, data: ByteArray) {
        if (mime.isEmpty()) {
            if (!keyframe) return // It cannot be shown without the keyframe before it.
            mime = codecOf(data) ?: if (head[7] == '5'.code.toByte()) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264
            lens = digit
            lastMicros = micros
        }
        if (digit != lens) return
        if (keyframe && codecOf(data).let { it != null && it != mime }) throw IOException("The camera switched to another video format")
        val step = (micros - lastMicros) and 0xFFFFFFFF // The camera's clock wraps around.
        time += if (step <= 5_000_000) step else 40_000 // A larger jump means that the clock was set.
        lastMicros = micros
        pass(Frame(true, time, data))
    }

    private fun onSound(data: ByteArray) {
        if (!sound || mime.isEmpty()) return
        hasSound = true
        // Sound carries no time of its own. It counts by itself and follows the video if they drift apart.
        if (abs(soundTime - time) > 500_000) soundTime = time
        pass(Frame(false, soundTime, data))
        var at = 0
        while (at + 7 <= data.size && data[at] == 0xFF.toByte()) {
            val size = (data[at + 3].toInt() and 3 shl 11) or (data[at + 4].toInt() and 255 shl 3) or (data[at + 5].toInt() and 255 shr 5)
            soundTime += 1024 * 1_000_000L / RATES[(data[at + 2].toInt() shr 2 and 15).coerceAtMost(RATES.size - 1)]
            at += maxOf(size, 7)
        }
    }

    private fun pass(frame: Frame) {
        if (ready) return deliver(frame)
        waiting += frame
        if (sound && !hasSound && frame.time < 700_000) return
        val ids = TsPayloadReader.TrackIdGenerator(1, 1)
        val sei = SeiReader(emptyList(), MimeTypes.VIDEO_MP2T)
        video = (if (mime == MimeTypes.VIDEO_H265) H265Reader(sei, MimeTypes.VIDEO_MP2T) else H264Reader(sei, false, false, MimeTypes.VIDEO_MP2T)).also { it.createTracks(output, ids) }
        if (hasSound) audio = AdtsReader(false, MimeTypes.VIDEO_MP2T).also { it.createTracks(output, ids) }
        output.endTracks()
        ready = true
        waiting.forEach(::deliver)
        waiting.clear()
    }

    private fun deliver(frame: Frame) {
        val reader = (if (frame.video) video else audio) ?: return
        reader.packetStarted(frame.time, TsPayloadReader.FLAG_DATA_ALIGNMENT_INDICATOR)
        // A marker between pictures lets the reader finish each one as soon as the next begins.
        if (frame.video) reader.consume(ParsableByteArray(if (mime == MimeTypes.VIDEO_H265) MARK_H265 else MARK_H264))
        reader.consume(ParsableByteArray(frame.data))
    }

    override fun seek(position: Long, timeUs: Long) {
        filled = 0
        video?.seek()
        audio?.seek()
    }

    override fun release() = Unit

    companion object {
        private const val MOST_BYTES = 16 * 1024 * 1024
        private val RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
        private const val MOST_EXTRA = 64 * 1024
        private val MARK_H264 = byteArrayOf(0, 0, 0, 1, 9, 0xF0.toByte())
        private val MARK_H265 = byteArrayOf(0, 0, 0, 1, 0x46, 1, 0x50)

        /** Judged by the parameter sets of a keyframe, since the name in the header can be wrong. */
        fun codecOf(data: ByteArray): String? {
            for (i in 0 until data.size - 3) {
                if (data[i] != 0.toByte() || data[i + 1] != 0.toByte() || data[i + 2] != 1.toByte()) continue
                val type = data[i + 3].toInt()
                if (type < 0) continue
                if (type shr 1 and 0x3F in 32..33) return MimeTypes.VIDEO_H265
                if (type and 0x1F == 7) return MimeTypes.VIDEO_H264
            }
            return null
        }
    }
}
