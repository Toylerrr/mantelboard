package org.mantelboard.data

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Reolink's own protocol on port 9000, which its apps use. It works on devices
 * whose web access or RTSP is off or faulty.
 *
 * It has no public description. This follows reolink-desktop (MIT,
 * https://github.com/Toylerrr/reolink-desktop) and reolink_aio (MIT,
 * https://github.com/starkillerOG/reolink_aio).
 */
class BaichuanLogin(val host: String, val username: String, val password: String, val port: Int = Discovery.PORT) {
    /** Devices allow only so many sign-ins at once. */
    internal val places = Semaphore(MOST_CONNECTIONS)

    @Volatile private var refusedAt = 0L

    /** After a refusal, wait: more wrong tries could lock the account. */
    internal var refused: Boolean
        get() = refusedAt != 0L && System.nanoTime() - refusedAt < TimeUnit.MINUTES.toNanos(10)
        set(value) { refusedAt = if (value) System.nanoTime() else 0L }

    private companion object { const val MOST_CONNECTIONS = 6 }
}

enum class Quality(internal val number: Int, internal val handle: Int, internal val stream: String, internal val snap: String) {
    SUB(1, 256, "subStream", "sub"), MAIN(0, 0, "mainStream", "main"),
}

/** One signed-in connection. Its calls block, and it is used by one thread at a time. */
class Baichuan private constructor(private val login: BaichuanLogin) : Closeable {
    private class Message(val command: Int, val channel: Int, val status: Int, val split: Int, val body: ByteArray)
    private enum class Coding { PLAIN, XOR, AES }

    private val socket = Socket()
    private val input: InputStream
    private var coding = Coding.AES
    private var key = ByteArray(16)
    private var signedIn = false
    private var heard = System.nanoTime()
    private var sent = System.nanoTime()
    private var counter = 0

    init {
        try {
            socket.connect(InetSocketAddress(login.host, login.port), 4000)
            socket.soTimeout = 300 // Short, so that a stop is noticed quickly.
            input = socket.getInputStream()
            signIn()
        } catch (e: Exception) {
            socket.close()
            throw e
        }
    }

    val idleSeconds get() = (System.nanoTime() - maxOf(heard, sent)) / 1_000_000_000

    private fun signIn() {
        val deadline = after(6)
        send(LOGIN, ByteArray(0), status = WANT_AES, kind = LEGACY)
        val offer = await(LOGIN, deadline)
        val nonce = Regex("<nonce>([^<]+)</nonce>").find(xor(offer.body, offer.channel).decodeToString())?.groupValues?.get(1)
            ?: throw IOException("The device did not offer a sign-in on port 9000")
        if (offer.status shr 8 == 0xDD) coding = when (offer.status and 0xFF) { 0 -> Coding.PLAIN; 1 -> Coding.XOR; else -> Coding.AES }
        key = md5("$nonce-${login.password}").take(16).toByteArray()
        val body = """<?xml version="1.0" encoding="UTF-8" ?>
<body>
<LoginUser version="1.1">
<userName>${md5(login.username + nonce)}</userName>
<password>${md5(login.password + nonce)}</password>
<userVer>1</userVer>
</LoginUser>
<LoginNet version="1.1">
<type>LAN</type>
<udpPort>0</udpPort>
</LoginNet>
</body>
"""
        // The sign-in itself is always sent in the old coding.
        send(LOGIN, xor(body.toByteArray(), DEVICE))
        val answer = await(LOGIN, deadline)
        if (answer.status == 401) {
            login.refused = true
            throw Trouble("The device refused the user name or password", 401)
        }
        if (answer.status != 200) throw IOException("Sign-in on port 9000 failed with status ${answer.status}")
        signedIn = true
    }

    /** A still picture. [channel] counts from 0. */
    fun picture(channel: Int, quality: Quality): ByteArray {
        val who = channel + 1
        val extension = encode("$XML<Extension version=\"1.1\">\n<channelId>$channel</channelId>\n</Extension>\n", who)
        val body = encode("$XML<body>\n<Snap version=\"1.1\">\n<channelId>$channel</channelId>\n<logicChannel>0</logicChannel>\n<time>0</time>\n<fullFrame>0</fullFrame>\n<streamType>${quality.snap}</streamType>\n</Snap>\n</body>", who)
        val number = ++counter and 0xFFFF
        send(PICTURE, extension + body, who, 0, number, split = extension.size)
        val deadline = after(12)
        var size = -1
        val out = java.io.ByteArrayOutputStream()
        while (size < 0 || out.size() < size) {
            val m = await(PICTURE, deadline)
            if (m.status >= 300) throw IOException("The device has no picture for this camera (status ${m.status})")
            if (size < 0) {
                if (m.body.isEmpty()) continue // The end mark of the picture before.
                size = Regex("<pictureSize>(\\d+)</pictureSize>").find(xml(m.body.copyOf(if (m.split > 0) m.split else m.body.size), m.channel))?.groupValues?.get(1)?.toIntOrNull()
                    ?.takeIf { it in 1..MOST_BYTES } ?: throw IOException("The device did not send a picture")
                if (m.split == 0) continue
            }
            out.write(payload(m))
        }
        return out.toByteArray()
    }

    private var asked: Pair<Int, Quality>? = null

    fun startVideo(channel: Int, quality: Quality) {
        asked = channel to quality
        send(VIDEO, encode(preview(channel, quality, true), channel), channel, quality.number, STREAM_NUMBER)
    }

    private fun preview(channel: Int, q: Quality, start: Boolean) =
        "$XML<body>\n<Preview version=\"1.1\">\n<channelId>$channel</channelId>\n<handle>${q.handle}</handle>${if (start) "\n<streamType>${q.stream}</streamType>" else ""}\n</Preview>\n</body>\n"

    /** The next piece of the video started before, in the camera's own container. Never empty. */
    fun nextVideo(patience: Int): ByteArray {
        val deadline = after(patience)
        while (true) {
            if (System.nanoTime() - sent > TimeUnit.SECONDS.toNanos(10)) send(KEEP_ALIVE, ByteArray(0))
            val m = await(VIDEO, deadline)
            if (m.split == 0) {
                if (m.status >= 300) throw IOException("The device refused the video (status ${m.status})")
                // An answer in XML only says that video will follow.
                if (m.body.isEmpty() || xml(m.body, m.channel).isNotEmpty()) continue
                return m.body
            }
            payload(m).let { if (it.isNotEmpty()) return it }
        }
    }

    override fun close() {
        try {
            if (signedIn && !socket.isClosed) {
                asked?.let { (channel, q) -> send(VIDEO_STOP, encode(preview(channel, q, false), channel), channel, q.number, STREAM_NUMBER) }
                send(LOGOUT, encode("$XML<body>\n<LoginUser version=\"1.1\">\n<userVer>1</userVer>\n</LoginUser>\n</body>\n", DEVICE))
            }
        } catch (_: IOException) {
        }
        runCatching { socket.close() }
        login.places.release()
    }

    // --- Messages ---------------------------------------------------------------------

    /** What follows the XML part. Often only its first bytes are encrypted. */
    private fun payload(m: Message): ByteArray {
        if (m.split == 0) return m.body
        val data = m.body.copyOfRange(m.split, m.body.size)
        val length = Regex("<encryptLen>(\\d+)</encryptLen>", RegexOption.IGNORE_CASE).find(xml(m.body.copyOf(m.split), m.channel))?.groupValues?.get(1)?.toIntOrNull()
        if (length != null && coding == Coding.AES) aes(Cipher.DECRYPT_MODE, data.copyOf(minOf(length, data.size))).copyInto(data)
        return data
    }

    private fun encode(text: String, channel: Int): ByteArray = text.toByteArray().let {
        when (coding) { Coding.PLAIN -> it; Coding.XOR -> xor(it, channel); Coding.AES -> aes(Cipher.ENCRYPT_MODE, it) }
    }

    /** The XML in [data], or nothing if it is something else. */
    private fun xml(data: ByteArray, channel: Int): String {
        val ways = listOf<(ByteArray) -> ByteArray>({ aes(Cipher.DECRYPT_MODE, it) }, { xor(it, channel) }, { it })
        val first = when (coding) { Coding.AES -> 0; Coding.XOR -> 1; Coding.PLAIN -> 2 }
        // A look at the start is enough to tell, and most of what comes is video.
        val start = data.copyOf(minOf(data.size, 5))
        return (ways.drop(first) + ways.take(first)).find { it(start).decodeToString() == "<?xml" }?.invoke(data)?.decodeToString().orEmpty()
    }

    private fun aes(mode: Int, data: ByteArray): ByteArray =
        Cipher.getInstance("AES/CFB/NoPadding").apply { init(mode, SecretKeySpec(key, "AES"), IvParameterSpec("0123456789abcdef".toByteArray())) }.doFinal(data)

    private fun send(command: Int, body: ByteArray, channel: Int = DEVICE, stream: Int = 0, number: Int = 1, status: Int = 0, kind: Int = MODERN, split: Int = 0) {
        val head = ByteBuffer.allocate(if (kind == MODERN) 24 else 20).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(MAGIC).putInt(command).putInt(body.size).put(channel.toByte()).put(stream.toByte()).putShort(number.toShort()).putShort(status.toShort()).putShort(kind.toShort())
        if (kind == MODERN) head.putInt(split)
        socket.getOutputStream().write(head.array() + body)
        sent = System.nanoTime()
    }

    private fun await(command: Int, deadline: Long): Message {
        while (true) next(deadline).let { if (it.command == command) return it }
    }

    private fun next(deadline: Long): Message {
        val head = ByteBuffer.wrap(read(20, deadline)).order(ByteOrder.LITTLE_ENDIAN)
        val magic = head.getInt()
        val command = head.getInt()
        val size = head.getInt()
        if ((magic != MAGIC && magic != MAGIC_REVERSED) || size !in 0..MOST_BYTES) throw IOException("Unexpected data on port 9000")
        val channel = head.get().toInt() and 255
        head.position(16)
        val status = head.getShort().toInt() and 0xFFFF
        val kind = head.getShort().toInt() and 0xFFFF
        val split = if (kind == MODERN || kind == 0) ByteBuffer.wrap(read(4, deadline)).order(ByteOrder.LITTLE_ENDIAN).getInt() else 0
        if (split !in 0..size) throw IOException("Unexpected data on port 9000")
        return Message(command, channel, status, split, read(size, deadline))
    }

    private fun read(size: Int, deadline: Long): ByteArray {
        val out = ByteArray(size)
        var at = 0
        while (at < size) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            try {
                val n = input.read(out, at, size - at)
                if (n < 0) throw IOException("The device closed the connection on port 9000")
                at += n
                heard = System.nanoTime()
            } catch (_: SocketTimeoutException) {
                if (System.nanoTime() - deadline > 0) throw SocketTimeoutException("No answer on port 9000")
            }
        }
        return out
    }

    private fun after(seconds: Int) = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds.toLong())

    companion object {
        /** Connects and signs in. */
        fun open(login: BaichuanLogin): Baichuan {
            if (login.refused) throw Trouble("The device refused the user name or password", 401)
            if (!login.places.tryAcquire(1, TimeUnit.SECONDS)) throw IOException("Too many streams from this device at once")
            try {
                return Baichuan(login)
            } catch (e: Exception) {
                login.places.release()
                throw e
            }
        }

        private const val MAGIC = 0x0ABCDEF0
        private const val MAGIC_REVERSED = 0x0FEDCBA0
        private const val LOGIN = 1
        private const val LOGOUT = 2
        private const val VIDEO = 3
        private const val VIDEO_STOP = 4
        private const val KEEP_ALIVE = 93
        private const val PICTURE = 109
        private const val LEGACY = 0x6514
        private const val MODERN = 0x6414
        private const val WANT_AES = 0xDC12
        /** The channel number in messages about the device itself. */
        private const val DEVICE = 250
        private const val STREAM_NUMBER = 20
        private const val MOST_BYTES = 16 * 1024 * 1024
        private const val XML = "<?xml version=\"1.0\" encoding=\"UTF-8\" ?>\n"
        private val XOR_KEY = intArrayOf(0x1F, 0x2D, 0x3C, 0x4B, 0x5A, 0x69, 0x78, 0xFF)

        private fun xor(data: ByteArray, offset: Int) = ByteArray(data.size) { i -> (data[i].toInt() xor XOR_KEY[(offset + i) % 8] xor offset).toByte() }

        private fun md5(s: String) = MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02X".format(it) }.take(31)
    }
}
