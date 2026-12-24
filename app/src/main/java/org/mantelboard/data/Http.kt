package org.mantelboard.data

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionSpec
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import org.mantelboard.BuildConfig
import org.mantelboard.model.AppJson
import org.mantelboard.model.randomHex
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A problem worth showing to the person, in words they can act on. */
open class Trouble(message: String, val status: Int = 0) : Exception(message)

fun explain(e: Throwable): String = when (e) {
    is Trouble -> e.message!!
    is UnknownHostException -> "That host name was not found"
    is ConnectException -> "Connection refused. Check the address and port"
    is SocketTimeoutException -> "Timed out"
    is SSLException -> "The certificate was not trusted. Turn on “Accept self-signed certificate” if this is your own device"
    is SerializationException, is IllegalArgumentException -> "The answer was not in the expected format"
    is NoRouteToHostException -> "Nothing answered at that address"
    is IOException -> "The connection failed" + e.message?.let { " ($it)" }.orEmpty()
    else -> "Something went wrong"
}

class Login(val username: String, val password: String)

class Reply(val bytes: ByteArray, val contentType: String?) {
    val text: String get() = bytes.toString(Charsets.UTF_8)
    val json: JsonElement
        get() = try {
            AppJson.parseToJsonElement(text)
        } catch (_: SerializationException) {
            throw Trouble("The answer was not valid JSON")
        }
}

object Http {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .build()

    /** For cameras and home servers that the person marked as self-signed. */
    val trusting: OkHttpClient by lazy {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustAll), SecureRandom()) }
        // Older cameras know only ciphers that OkHttp leaves out by default.
        val anyTls = ConnectionSpec.Builder(ConnectionSpec.COMPATIBLE_TLS).allEnabledTlsVersions().allEnabledCipherSuites().build()
        client.newBuilder().sslSocketFactory(context.socketFactory, trustAll).hostnameVerifier { _, _ -> true }
            .connectionSpecs(listOf(anyTls, ConnectionSpec.CLEARTEXT)).build()
    }

    fun client(insecure: Boolean) = if (insecure) trusting else client

    fun url(raw: String): HttpUrl = raw.trim().replace(Regex("^webcals?:", RegexOption.IGNORE_CASE), "https:").toHttpUrlOrNull()
        ?: throw Trouble("That address is not valid. It should start with http:// or https://")

    suspend fun fetch(
        url: String,
        login: Login? = null,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        contentType: String = "application/json",
        insecure: Boolean = false,
        maxBytes: Long = 12L * 1024 * 1024,
        redirects: Boolean = true,
    ): Reply {
        val target = url(url)
        val who = login?.takeIf { it.username.isNotEmpty() } ?: target.username.takeIf { it.isNotEmpty() }?.let { Login(it, target.password) }
        val request = Request.Builder()
            .url(target.newBuilder().username("").password("").build())
            .header("User-Agent", "Mantelboard/${BuildConfig.VERSION_NAME}")
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            // Bytes, not a string, so that no charset is added to the content type.
            .apply { if (body != null) post(body.toByteArray().toRequestBody(contentType.toMediaType())) }
            .build()
        val http = client(insecure).let {
            if (who == null && redirects) it
            else it.newBuilder().followRedirects(redirects).apply { if (who != null) authenticator(PasswordAuth(who)) }.build()
        }
        return http.newCall(request).await { response ->
            if (!response.isSuccessful) {
                val refused = response.code == 401 || response.code == 403
                throw Trouble("${if (refused) "Access was refused" else "The server answered with an error"} (HTTP ${response.code})", response.code)
            }
            val buffer = Buffer()
            val source = response.body.source()
            while (source.read(buffer, 64 * 1024) != -1L) if (buffer.size > maxBytes) throw Trouble("The answer is too large")
            Reply(buffer.readByteArray(), response.header("Content-Type"))
        }
    }
}

suspend fun <T> Call.await(read: (Response) -> T): T = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)
        override fun onResponse(call: Call, response: Response) {
            val result = runCatching { response.use(read) }
            result.fold({ continuation.resume(it) }, { continuation.resumeWithException(it) })
        }
    })
}

/** Basic and digest sign-in. Many cameras accept only digest. */
class PasswordAuth(private val login: Login) : Authenticator {
    override fun authenticate(route: okhttp3.Route?, response: Response): Request? {
        if (response.request.header("Authorization") != null) return null
        // Never hand the password to another host after a redirect.
        val first = generateSequence(response) { it.priorResponse }.last().request.url
        if (first.host != response.request.url.host || first.port != response.request.url.port) return null
        val challenges = response.headers("WWW-Authenticate")
        val digest = challenges.firstOrNull { it.trim().startsWith("Digest", true) && !it.contains("SHA-", true) }
        val value = when {
            digest != null -> digestAnswer(digest, response.request)
            challenges.any { it.trim().startsWith("Basic", true) } -> Credentials.basic(login.username, login.password, Charsets.UTF_8)
            else -> return null
        }
        return response.request.newBuilder().header("Authorization", value).build()
    }

    private fun digestAnswer(challenge: String, request: Request): String {
        fun field(name: String) = Regex("(?:^|[\\s,])$name=(?:\"([^\"]*)\"|([^\\s,]+))", RegexOption.IGNORE_CASE).find(challenge)
            ?.let { m -> m.groupValues[1].ifEmpty { m.groupValues[2] } }
        val realm = field("realm").orEmpty()
        val nonce = field("nonce").orEmpty()
        val path = request.url.encodedPath + request.url.encodedQuery?.let { "?$it" }.orEmpty()
        val qop = field("qop")?.split(",")?.map { it.trim() }?.contains("auth") == true
        val cnonce = randomHex(8)
        val ha1 = md5("${login.username}:$realm:${login.password}")
        val ha2 = md5("${request.method}:$path")
        val answer = if (qop) md5("$ha1:$nonce:00000001:$cnonce:auth:$ha2") else md5("$ha1:$nonce:$ha2")
        return buildString {
            append("Digest username=\"${login.username}\", realm=\"$realm\", nonce=\"$nonce\", uri=\"$path\", response=\"$answer\"")
            field("algorithm")?.let { append(", algorithm=$it") }
            field("opaque")?.let { append(", opaque=\"$it\"") }
            if (qop) append(", qop=auth, nc=00000001, cnonce=\"$cnonce\"")
        }
    }

    private fun md5(s: String) = MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}
