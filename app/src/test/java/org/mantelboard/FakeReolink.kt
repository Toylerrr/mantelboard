package org.mantelboard

import java.io.Closeable
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/** Stands in for the port 9000 of a Reolink device with two cameras, of which the second offers only large pictures. */
class FakeReolink(private val picture: ByteArray, private val video: List<ByteArray>) : Closeable {
    private val server = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
    val port get() = server.localPort
    val seen = CopyOnWriteArrayList<String>()
    @Volatile var signIns = 0

    init {
        thread(isDaemon = true) { runCatching { while (true) server.accept().let { s -> thread(isDaemon = true) { runCatching { serve(s) }; s.close() } } } }
    }

    override fun close() = server.close()

    private fun serve(s: Socket) {
        val input = DataInputStream(s.getInputStream())
        val key = SecretKeySpec(md5("abc123-cam-pass").take(16).toByteArray(), "AES")
        fun aes(mode: Int, b: ByteArray) = Cipher.getInstance("AES/CFB/NoPadding").apply { init(mode, key, IvParameterSpec("0123456789abcdef".toByteArray())) }.doFinal(b)
        fun lock(t: String) = aes(Cipher.ENCRYPT_MODE, "<?xml version=\"1.0\" encoding=\"UTF-8\" ?>\n$t".toByteArray())
        while (true) {
            val head = ByteBuffer.wrap(ByteArray(20).also(input::readFully)).order(ByteOrder.LITTLE_ENDIAN)
            check(head.getInt() == 0x0ABCDEF0)
            val command = head.getInt()
            val size = head.getInt()
            val who = head.getInt()
            head.getShort()
            val split = if (head.getShort().toInt() == 0x6414) Integer.reverseBytes(input.readInt()) else 0
            val body = ByteArray(size).also(input::readFully)
            val text = if (command == 1) xor(body, 250).decodeToString() else aes(Cipher.DECRYPT_MODE, body.copyOfRange(split, size)).decodeToString()
            fun answer(b: ByteArray, status: Int = 200, at: Int = 0, number: Int = who, legacy: Boolean = false, magic: Int = 0x0ABCDEF0) {
                val h = ByteBuffer.allocate(if (legacy) 20 else 24).order(ByteOrder.LITTLE_ENDIAN).putInt(magic).putInt(command).putInt(b.size).putInt(number).putShort(status.toShort()).putShort((if (legacy) 0x6614 else 0).toShort())
                if (!legacy) h.putInt(at)
                s.getOutputStream().write(h.array() + b)
            }
            when (command) {
                1 -> if (size == 0) answer(xor("<?xml version=\"1.0\" ?><body><Encryption><nonce>abc123</nonce></Encryption></body>".toByteArray(), who and 255), 0xDD02, legacy = true)
                else {
                    signIns++
                    answer(ByteArray(0), if ("<userName>${md5("adminabc123")}</userName>" in text && "<password>${md5("cam-passabc123")}</password>" in text) 200 else 401)
                }
                109 -> {
                    val channel = Regex("<channelId>(\\d+)").find(text)!!.groupValues[1]
                    val type = Regex("<streamType>(\\w+)").find(text)!!.groupValues[1]
                    seen += "picture $channel $type"
                    if (channel == "1" && type == "sub") { answer(ByteArray(0), 400); continue }
                    answer(lock("<body><Snap><pictureSize>${picture.size}</pictureSize></Snap></body>"))
                    val about = lock("<Extension><binaryData>1</binaryData><encryptLen>16</encryptLen></Extension>")
                    val first = picture.copyOf(100)
                    aes(Cipher.ENCRYPT_MODE, first.copyOf(16)).copyInto(first)
                    answer(about + first, at = about.size, number = 0, magic = 0x0FEDCBA0)
                    answer(picture.copyOfRange(100, picture.size), number = 0)
                    answer(ByteArray(0), number = 0)
                }
                3 -> {
                    seen += "video ${text.substringAfter("<channelId>").substringBefore('<')} ${text.substringAfter("<streamType>").substringBefore('<')}"
                    answer(ByteArray(0))
                    video.forEach { answer(it) }
                }
                4 -> seen += "stop"
                2 -> return
            }
        }
    }

    private fun md5(s: String) = MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02X".format(it) }.take(31)

    private fun xor(data: ByteArray, offset: Int): ByteArray {
        val key = byteArrayOf(0x1F, 0x2D, 0x3C, 0x4B, 0x5A, 0x69, 0x78, -1)
        return ByteArray(data.size) { (data[it].toInt() xor key[(offset + it) % 8].toInt() xor offset).toByte() }
    }
}
