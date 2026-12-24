package org.mantelboard.server

import kotlinx.coroutines.flow.MutableStateFlow
import org.mantelboard.engine.Store
import org.mantelboard.model.randomHex
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Who may change the settings. The board shows a code on its own screen, and a
 * browser that enters it gets a signed cookie. Only someone who can see the
 * board can get in, and there is no password to choose or forget.
 */
class Access(private val store: Store) {
    private val random = SecureRandom()
    private var secret = store.read(FILE) ?: newSecret()
    private var misses = 0
    private var blockedUntil = 0L

    val code = MutableStateFlow(newCode())

    /** True once a browser has been connected, so the board can stop showing how. */
    val connected = MutableStateFlow(store.read(CONNECTED) != null)

    /** Goes up each time a browser signs in, so the board can close its setup card. */
    val signIns = MutableStateFlow(0)

    private fun newSecret() = randomHex(32).also { store.write(FILE, it) }
    private fun newCode() = "%06d".format(random.nextInt(1_000_000))

    enum class Result { OK, WRONG, WAIT }

    @Synchronized
    fun tryCode(given: String, now: Long = System.currentTimeMillis()): Result {
        if (now < blockedUntil) return Result.WAIT
        if (!same(given.filter(Char::isDigit), code.value)) {
            if (++misses >= 5) {
                misses = 0
                blockedUntil = now + 60_000
                code.value = newCode()
            }
            return Result.WRONG
        }
        misses = 0
        code.value = newCode()
        store.write(CONNECTED, "yes")
        connected.value = true
        signIns.value++
        return Result.OK
    }

    fun ticket(now: Long = System.currentTimeMillis()): String {
        val until = now + DAYS * 24 * 3600_000L
        return "$until.${sign(until.toString())}"
    }

    fun accepts(ticket: String?, now: Long = System.currentTimeMillis()): Boolean {
        val (until, signature) = ticket?.split('.')?.takeIf { it.size == 2 } ?: return false
        return same(signature, sign(until)) && (until.toLongOrNull() ?: 0) > now
    }

    /** Signs out every browser. */
    @Synchronized
    fun forgetAll() {
        secret = newSecret()
    }

    private fun sign(text: String): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")) }
        return mac.doFinal(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun same(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    companion object {
        const val DAYS = 180
        private const val FILE = "access.key"
        private const val CONNECTED = "connected"
    }
}
