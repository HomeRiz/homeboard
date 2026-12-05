package com.evofactory.homeboard

import android.os.Build
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import org.conscrypt.Conscrypt
import javax.net.ssl.SSLException
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager
import kotlin.math.ceil
import kotlin.math.floor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import java.util.Locale
import org.json.JSONException
import org.json.JSONObject

private const val FRIGATE_PORT = 8971
private const val LOGIN_PATH = "/api/login"
private const val SOCKET_PATH = "/ws"
private const val SOCKET_PING_MS = 30_000L
// Alerts and detections are asked for this many at a time: the newest, then older ones as the Clips
// tab nears its end, as far back as Frigate keeps them
const val ALERTS_PAGE = 50
// The alerts row shows those of the last days only, and says "No Recent Alerts" without
const val ALERTS_WITHIN_DAYS = 7
private const val THUMBNAILS_KEPT = ALERTS_PAGE * 2

// Recordings are saved in pieces of about 10 seconds: an alert younger than this may have none yet
private const val VIDEO_EXPECTED_WITHIN_S = 60

// Long enough after an alert for its last recordings to have been saved
private const val VIDEO_SETTLED_AFTER_S = 300

private const val FRIGATE_CONNECT_TIMEOUT_MS = 10_000L

// Frigate puts a clip together before sending it, which takes a while for a long one
private const val FRIGATE_READ_TIMEOUT_MS = 30_000L

// Saved clips in a case whose name starts with this, in any case, aren't shown: the user's way to keep
// clips off the family TV
const val PRIVATE_CASE_PREFIX = "private"

// Frigate's default pre_capture and post_capture, when its configuration can't be read
private const val DEFAULT_CAPTURE_S = 5.0

/**
 * Can't reach or log in to Frigate. With [stopRetrying], trying again won't help until the settings
 * change. With [unreachable] nothing got through, as when the TV's network is still coming back
 * after standby, so trying again soon costs nothing.
 */
class FrigateException(message: String, val stopRetrying: Boolean = false, val unreachable: Boolean = false, cause: Throwable? = null) : Exception(message, cause) {
    init {
        AppLog.w("Frigate", message, cause)
    }
}

/**
 * Where Frigate is and how the TV logs in. Frigate has no refresh token, so the [password] is kept
 * to log in again when the login expires. [certPin]: the certificate seen when connecting from the
 * settings, since Frigate's is self-signed and nothing else can vouch for it. The settings may hold
 * what was typed before a connection ever worked: [isSet] is false until it's safe to use, as an
 * https:// server without a pin would be sent the password whatever certificate it shows, which
 * only [trustsFirstCertificate] allows, once.
 */
data class FrigateServer(val url: String = "", val username: String = "", val password: String = "", val certPin: String = "") {
    val isSet get() = normalizeFrigateUrl(url) == url && username.isNotEmpty() && password.isNotEmpty() &&
        (certPin.isNotEmpty() || url.startsWith("http://"))

    /** The password is known, e.g. imported, but this TV never connected: the first connection accepts the certificate */
    val trustsFirstCertificate get() = !isSet && normalizeFrigateUrl(url) == url && username.isNotEmpty() && password.isNotEmpty()
}

/** Android 9 has no TLS 1.3, which Frigate's HTTPS port can insist on: Conscrypt brings it */
private fun frigateSslContext(): SSLContext =
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider())
    else SSLContext.getInstance("TLS")

/** The Clips tab's lists. [api]: the review severity, or "export" for the clips saved in Frigate. */
enum class FrigateKind(val api: String, val title: String) {
    Alert("alert", "Alerts"),
    Detection("detection", "Detections"),

    /** Frigate's exports, shown as "Saved" */
    Export("export", "Saved"),
}

/**
 * A clip Frigate can give: a review item, alert or detection, whose [endTime] is null while it's
 * going on, or an export, saved in Frigate as a file of its own ([videoPath]), with its [name] and
 * the [caseName] it's filed in.
 */
/** front_door → Front door */
fun frigateCameraName(camera: String): String = camera.replace('_', ' ').replaceFirstChar { it.uppercase() }

class FrigateAlert(
    val id: String,
    val camera: String,
    val startTime: Double,
    val endTime: Double?,
    private val thumbPath: String,
    val objects: List<String>,
    val kind: FrigateKind = FrigateKind.Alert,
    val videoPath: String? = null,
    val name: String? = null,
    val caseName: String? = null,
) {
    /** Where Frigate serves the thumbnail; null if the path isn't under its clips folder */
    val thumbnailPath: String? get() = thumbPath.takeIf { "/clips/" in it }?.let { "/clips/" + it.substringAfter("/clips/") }

    /** front_door → Front door */
    val cameraName: String get() = frigateCameraName(camera)

    /** e.g. "Front door · person, car", or an export's name */
    val title: String
        get() = name?.takeIf { it.isNotEmpty() }
            ?: listOf(cameraName, objects.joinToString(", ")).filter { it.isNotEmpty() }.joinToString(" · ")
}

/**
 * Seconds of recording around an alert or detection: what Frigate keeps (its `pre_capture` and
 * `post_capture`), or the clips' padding chosen in the Frigate dialog
 */
data class FrigateCapture(val pre: Double, val post: Double) {
    companion object {
        val None = FrigateCapture(0.0, 0.0)
        /** The clips' padding until changed: 4 s, as Frigate's own app opens a review item (`REVIEW_PADDING`) */
        const val CLIP_DEFAULT_S = 4
        val CLIP_RANGE = 0..60
    }
}

/**
 * For the Frigate dialog, e.g. "Frigate keeps 7 s before and 10 s after alerts, 5 s before and after
 * detections (its pre_capture and post_capture)." As in the iPad app. Null until read.
 */
fun frigateKeptNote(times: Map<String, FrigateCapture>?, padding: FrigateCapture): String? {
    if (times.isNullOrEmpty()) return null
    fun seconds(values: List<Double>): String {
        val low = values.min().toInt()
        val high = values.max().toInt()
        return if (low == high) "$low s" else "$low to $high s"
    }
    class Kept(val text: String, val pre: Double, val post: Double)
    fun kept(kind: FrigateKind): Kept? {
        val found = times.filterKeys { it.startsWith("${kind.api}/") }.values.toList()
        if (found.isEmpty()) return null
        val pre = seconds(found.map { it.pre })
        val post = seconds(found.map { it.post })
        return Kept(if (pre == post) "$pre before and after" else "$pre before and $post after", found.minOf { it.pre }, found.minOf { it.post })
    }
    val alerts = kept(FrigateKind.Alert)
    val detections = kept(FrigateKind.Detection)
    val parts = if (alerts != null && detections != null && alerts.text == detections.text) {
        listOf("${alerts.text} alerts and detections")
    } else {
        listOfNotNull(alerts?.let { "${it.text} alerts" }, detections?.let { "${it.text} detections" })
    }
    if (parts.isEmpty()) return null
    var note = "Frigate keeps ${parts.joinToString(", ")} (its pre_capture and post_capture)."
    if (listOfNotNull(alerts, detections).any { padding.pre > it.pre || padding.post > it.post }) {
        note += " Beyond that, a clip only gets more where Frigate records continuously."
    }
    return note
}

/**
 * Address as typed → base URL, e.g. "192.168.1.30" → "https://192.168.1.30:8971": https:// is
 * assumed without a scheme, and Frigate's logged-in port without a port either. Null if invalid.
 */
fun normalizeFrigateUrl(input: String): String? {
    val text = input.trim()
    if (text.isEmpty()) return null
    val withScheme = when {
        "://" in text -> text
        ':' in text -> "https://$text"
        else -> "https://${text.trimEnd('/')}:$FRIGATE_PORT"
    }
    // Only the server: anything copied from the browser after it (e.g. /review) goes
    val url = withScheme.toHttpUrlOrNull() ?: return null
    return url.newBuilder().encodedPath("/").query(null).fragment(null).build().toString().trimEnd('/')
}

/**
 * Accepts a certificate the system trusts for the address used, as with a real one (e.g. Let's
 * Encrypt): it may be renewed at any time. Otherwise only the one pinned, since Frigate's own is
 * self-signed and nothing else can vouch for it; with no pin, any, as the first connection is made
 * from the settings by someone who knows this is their server. It remembers what it saw for saving
 * as the pin, and a certificate refused for not being the pinned one in [offered].
 */
private class PinningTrustManager(private val pin: String) : X509ExtendedTrustManager() {
    @Volatile var seen = ""
    @Volatile var changed = false
    @Volatile var offered = ""

    private val system: X509TrustManager? = runCatching {
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(null as KeyStore?) }
            .trustManagers.filterIsInstance<X509TrustManager>().first()
    }.onFailure { AppLog.w("Frigate", "No system trust store", it) }.getOrNull()

    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?, socket: Socket?) =
        check(chain, (socket as? SSLSocket)?.handshakeSession?.peerHost) {
            (system as? X509ExtendedTrustManager)?.checkServerTrusted(chain, authType, socket) ?: system?.checkServerTrusted(chain, authType)
        }

    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?, engine: SSLEngine?) =
        check(chain, engine?.handshakeSession?.peerHost ?: engine?.peerHost) {
            (system as? X509ExtendedTrustManager)?.checkServerTrusted(chain, authType, engine) ?: system?.checkServerTrusted(chain, authType)
        }

    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?) =
        check(chain, null) { system?.checkServerTrusted(chain, authType) }

    private fun check(chain: Array<out X509Certificate>, host: String?, systemCheck: () -> Unit) {
        val certificate = chain.firstOrNull() ?: throw CertificateException("No certificate")
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString("") { "%02x".format(it) }
        val trusted = pin.isEmpty() || fingerprint == pin ||
            (system != null && host != null && certificateNames(certificate, host) && runCatching(systemCheck).isSuccess)
        if (!trusted) {
            offered = fingerprint
            changed = true
            throw CertificateException("Not the certificate this TV knows, and not one the system trusts for $host")
        }
        seen = fingerprint
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String?) = throw CertificateException()
    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String?, socket: Socket?) = throw CertificateException()
    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String?, engine: SSLEngine?) = throw CertificateException()

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** Whether [certificate] is for [host], by its subject alternative names: a DNS name, with a wildcard for one leftmost label, or an IP address */
internal fun certificateNames(certificate: X509Certificate, host: String): Boolean {
    val names = runCatching { certificate.subjectAlternativeNames }.getOrNull() ?: return false
    val wanted = host.trimEnd('.').lowercase()
    val isAddress = wanted.contains(':') || wanted.all { it.isDigit() || it == '.' }
    return names.any { entry ->
        val type = entry.getOrNull(0) as? Int
        val name = (entry.getOrNull(1) as? String)?.trimEnd('.')?.lowercase() ?: return@any false
        when {
            isAddress -> type == 7 && runCatching { InetAddress.getByName(name) == InetAddress.getByName(wanted) }.getOrDefault(false)
            type != 2 -> false
            name.startsWith("*.") -> {
                val suffix = name.substring(1)
                wanted.endsWith(suffix) && wanted.length > suffix.length && '.' !in wanted.substring(0, wanted.length - suffix.length)
            }
            else -> name == wanted
        }
    }
}

/** Talks to one Frigate: logs in when it's asked to, including for the video player, which shares [http]. */
class FrigateClient(private val server: FrigateServer) {
    private val trust = PinningTrustManager(server.certPin)
    private val thumbnails = LruCache<String, ImageBitmap>(THUMBNAILS_KEPT)
    private val videoFound = LruCache<String, Boolean>(THUMBNAILS_KEPT)
    private val loginLock = Any()

    @Volatile private var token: String? = null

    /** The certificate of the last connection, to save as the server's [FrigateServer.certPin] */
    val seenCertPin: String get() = trust.seen

    /** A certificate refused for not being the one pinned, nor one the system trusts: to accept, or not */
    val changedCertPin: String? get() = trust.offered.takeIf { trust.changed }

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(FRIGATE_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(FRIGATE_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .sslSocketFactory(
            frigateSslContext().apply { init(null, arrayOf(trust), SecureRandom()) }.socketFactory,
            trust,
        )
        // A self-signed certificate rarely names the address it's reached at: the pin identifies it.
        // The trust manager checks the names of one the system trusts
        .hostnameVerifier { _, _ -> true }
        .addInterceptor { chain ->
            val current = token
            val request = chain.request()
            chain.proceed(
                if (current == null || request.url.encodedPath == LOGIN_PATH) request
                else request.newBuilder().header("Authorization", "Bearer $current").build(),
            )
        }
        // A login lasts 24 hours by default. Whenever there's none or it's expired, Frigate answers
        // 401: log in, once, and send the request again
        .authenticator { _, response ->
            if (response.priorResponse != null || response.request.url.encodedPath == LOGIN_PATH) return@authenticator null
            val sent = response.request.header("Authorization")
            val fresh = synchronized(loginLock) {
                // Another request may have logged in meanwhile
                token?.takeIf { "Bearer $it" != sent } ?: logIn().also { token = it }
            }
            fresh?.let { response.request.newBuilder().header("Authorization", "Bearer $it").build() }
        }
        .build()

    /** The token, or null if the username or password is refused. It only comes as a cookie. */
    private fun logIn(): String? {
        val body = JSONObject().put("user", server.username).put("password", server.password).toString()
        val request = Request.Builder()
            .url(server.url + LOGIN_PATH)
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(request).execute().use { response ->
            if (response.code == 400 || response.code == 401) return null
            if (response.code == 429) throw IOException("too many failed logins, try again later")
            if (!response.isSuccessful) throw IOException("its login answered HTTP ${response.code}")
            // The cookie's name can be configured; its value is a JSON web token, with its 3 parts
            return response.headers("Set-Cookie")
                .map { it.substringBefore(';').substringAfter('=') }
                .firstOrNull { value -> value.count { it == '.' } == 2 }
                ?: throw IOException("its login gave no token")
        }
    }

    private suspend fun <T> get(path: String, read: (ResponseBody) -> T): T = withContext(Dispatchers.IO) {
        try {
            http.newCall(Request.Builder().url(server.url + path).build()).execute().use { response ->
                when {
                    response.code == 401 -> throw FrigateException("Frigate refused the login: check the username and password", stopRetrying = true)
                    !response.isSuccessful -> throw FrigateException("Frigate at ${server.url} answered HTTP ${response.code}")
                }
                read(response.body)
            }
        } catch (e: IOException) {
            throw FrigateException(failureText(e), stopRetrying = trust.changed, unreachable = !trust.changed && isUnreachable(e), cause = e)
        }
    }

    private fun isUnreachable(e: IOException) = e is UnknownHostException || e is SocketException || e is SocketTimeoutException

    private fun failureText(e: IOException): String = when {
        trust.changed -> "Frigate's certificate changed: accept the new one only if you know it was renewed or replaced."
        e is UnknownHostException -> "Unknown address: ${server.url}"
        isUnreachable(e) -> "Can't reach Frigate at ${server.url}"
        e is SSLException -> "HTTPS problem: ${e.message}"
        else -> "Problem with Frigate: ${e.message ?: e.javaClass.simpleName}"
    }

    /**
     * Calls [onAlertChanged] whenever Frigate says an alert started, changed or ended, on one of
     * OkHttp's threads, until the connection is lost. Returns what went wrong.
     */
    suspend fun watchAlerts(onConnected: () -> Unit, onAlertChanged: () -> Unit): String {
        val lost = CompletableDeferred<String>()
        val socket = http.newBuilder().pingInterval(SOCKET_PING_MS, TimeUnit.MILLISECONDS).build().newWebSocket(
            Request.Builder().url(server.url + SOCKET_PATH).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) = onConnected()

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (isAlertChange(text)) onAlertChanged()
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    lost.complete("Frigate closed it ($code)")
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    lost.complete(response?.let { "HTTP ${it.code}" } ?: t.message ?: t.javaClass.simpleName)
                }
            },
        )
        try {
            return lost.await()
        } finally {
            socket.cancel()
        }
    }

    /** Frigate's version as it gives it, e.g. 0.18.2-7a5bd5f; throws [FrigateException] */
    suspend fun version(): String = get("/api/version") { it.string().trim() }

    /** The latest alerts, newest first; throws [FrigateException] */
    suspend fun alerts(): List<FrigateAlert> = reviews(FrigateKind.Alert)

    /**
     * The latest review items of one severity, alert or detection, newest first, a page of them: the
     * newest, or with [before] those that started before then. Throws [FrigateException].
     */
    suspend fun reviews(kind: FrigateKind, before: Double? = null, camera: String? = null): List<FrigateAlert> {
        // Without a start, Frigate only gives the last 24 hours, and 0.18 takes after=0 as none
        // (`params.after or 24 hours ago`): 1 is the first it has
        val range = "after=1" + (before?.let { "&before=" + String.format(Locale.ROOT, "%.6f", it) } ?: "") +
            (camera?.let { "&cameras=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: "")
        return get("/api/review?severity=${kind.api}&limit=$ALERTS_PAGE&$range") { body ->
            try {
                val array = JSONArray(body.string())
                List(array.length()) { parseAlert(array.getJSONObject(it), kind) }.filterNotNull().sortedByDescending { it.startTime }
            } catch (_: JSONException) {
                throw FrigateException("Frigate's list of ${kind.api}s wasn't the JSON list it should be")
            }
        }
    }

    /**
     * The clips saved in Frigate (its exports): first those in no case, then each case's, the case
     * with the newest clip first, newest first within each. Those still being made are left out, and
     * so are those in a case whose name starts with "Private". Throws [FrigateException].
     */
    suspend fun exports(): List<FrigateAlert> {
        val array = get("/api/exports") { body ->
            try {
                JSONArray(body.string())
            } catch (_: JSONException) {
                throw FrigateException("Frigate's list of exports wasn't the JSON list it should be")
            }
        }
        // Frigate before 0.18 has no cases: then every clip is in none
        val caseNames = try {
            get("/api/cases") { body ->
                val cases = JSONArray(body.string())
                (0 until cases.length()).mapNotNull { cases.optJSONObject(it) }
                    .associate { it.optString("id") to it.optString("name") }
            }
        } catch (e: FrigateException) {
            AppLog.i("Frigate", "No export cases from Frigate: saved clips aren't grouped")
            emptyMap()
        } catch (_: JSONException) {
            emptyMap()
        }
        var hidden = 0
        val clips = (0 until array.length()).mapNotNull { index ->
            val json = array.optJSONObject(index) ?: return@mapNotNull null
            if (json.optBoolean("in_progress")) return@mapNotNull null
            val video = json.optString("video_path").takeIf { "/exports/" in it } ?: return@mapNotNull null
            val date = seconds(json, "date") ?: return@mapNotNull null
            // The case's id, or the case itself
            val case = json.opt("export_case") ?: json.opt("export_case_id")
            val caseName = when (case) {
                is JSONObject -> case.optString("name").ifEmpty { caseNames[case.optString("id")] }
                is String -> caseNames[case]
                is Number -> caseNames[case.toString()]
                else -> null
            }?.takeIf { it.isNotEmpty() }
            if (caseName != null && caseName.lowercase().startsWith(PRIVATE_CASE_PREFIX)) {
                hidden++
                return@mapNotNull null
            }
            FrigateAlert(
                id = "export-${json.optString("id")}",
                camera = json.optString("camera"),
                startTime = date,
                endTime = date,
                thumbPath = json.optString("thumb_path"),
                objects = emptyList(),
                kind = FrigateKind.Export,
                videoPath = "/exports/" + video.substringAfter("/exports/"),
                name = json.optString("name").takeIf { it.isNotEmpty() },
                caseName = caseName,
            )
        }
        if (hidden > 0) AppLog.i("Frigate", "$hidden saved clips left out: their case's name starts with \"Private\"")
        // Newest first, then grouped by case, in the order of each case's newest clip, those in none first
        val newest = clips.sortedByDescending { it.startTime }
        val order = newest.map { it.caseName }.distinct().sortedBy { it != null }
        return order.flatMap { name -> newest.filter { it.caseName == name } }
    }

    /** Frigate's configuration as it gives it (`/api/config`), for importing its cameras. Throws [FrigateException]. */
    suspend fun configuration(): String = get("/api/config") { it.string() }

    // Each camera's capture times, read once from Frigate's configuration, by "alert/driveway"
    @Volatile private var captureTimes: Map<String, FrigateCapture>? = null

    /** Frigate's configuration may have changed: read it again on the next clip or query */
    fun forgetCaptureTimes() {
        captureTimes = null
    }
    private val captureLock = Mutex()

    /**
     * Reads each camera's `record.alerts` and `record.detections` `pre_capture` and `post_capture`
     * from Frigate's configuration, once per start (see [forgetCaptureTimes]); an account that can't read it gets Frigate's default, 5 s.
     */
    suspend fun loadCaptureTimes(): Map<String, FrigateCapture> = captureLock.withLock {
        captureTimes ?: try {
            get("/api/config") { body -> parseCaptureTimes(JSONObject(body.string())) }
        } catch (e: FrigateException) {
            AppLog.w("Frigate", "Couldn't read Frigate's configuration for its pre_capture and post_capture: clips get Frigate's default, 5 s before and after")
            emptyMap()
        } catch (e: JSONException) {
            AppLog.w("Frigate", "Frigate's configuration isn't JSON: clips get the default pre_capture and post_capture", e)
            emptyMap()
        }.also { captureTimes = it }
    }

    /** Kept in memory while the list refreshes; null if there's none to show */
    suspend fun thumbnail(alert: FrigateAlert): ImageBitmap? {
        val path = alert.thumbnailPath ?: return null
        thumbnails.get(path)?.let { return it }
        return try {
            get(path) { body -> BitmapFactory.decodeStream(body.byteStream())?.asImageBitmap() }?.also { thumbnails.put(path, it) }
        } catch (_: FrigateException) {
            null
        }
    }

    /**
     * Whether Frigate has recordings for the alert's clip; null if it can't be told yet, including
     * just after the alert started, when the first ones aren't saved yet. The answer is kept once
     * it won't change: found, or still none long after the end. Only throws [FrigateException] when
     * asking about the next alerts is pointless. Files gone from the disk still count: Frigate only looks at its database.
     */
    suspend fun hasVideo(alert: FrigateAlert): Boolean? {
        videoFound.get(alert.id)?.let { return it }
        val (start, end) = clipRange(alert)
        val found = try {
            get("/api/${alert.camera}/recordings?after=$start&before=$end") { body -> JSONArray(body.string()).length() > 0 }
        } catch (e: FrigateException) {
            // Unreachable: the next alerts would each wait out the timeout, holding up the refresh
            if (e.stopRetrying || e.unreachable) throw e
            return null
        } catch (e: JSONException) {
            AppLog.w("Frigate", "Unexpected recordings reply for ${alert.id}", e)
            return null
        }
        val now = System.currentTimeMillis() / 1000.0
        if (!found && now - alert.startTime < VIDEO_EXPECTED_WITHIN_S) return null
        if (found || (alert.endTime != null && now - alert.endTime > VIDEO_SETTLED_AFTER_S)) videoFound.put(alert.id, found)
        return found
    }

    /**
     * An export's own file, or Frigate's HLS of what was recorded during the alert or detection, with
     * [padding] before and after it (Frigate dialog), never past now. Frigate's review times are the
     * activity alone, so a clip cut to them starts and ends too tight. HLS, not Frigate's `clip.mp4`:
     * Frigate pipes that out of ffmpeg as it's made, a fragmented MP4 with no index, in which Media3
     * can't seek. The HLS is 10 s segments that start on keyframes, so a seek fetches only its segment.
     */
    fun clipUrl(alert: FrigateAlert, padding: FrigateCapture): String {
        alert.videoPath?.let { return server.url + it }
        val (start, end) = clipWindow(alert, padding)
        return clipUrl(alert, start, end)
    }

    /** The times an alert's or detection's clip covers, in seconds since 1970: the alert with [padding] around it, never past now */
    fun clipWindow(alert: FrigateAlert, padding: FrigateCapture): Pair<Long, Long> {
        val now = System.currentTimeMillis() / 1000.0
        val start = floor(alert.startTime - padding.pre).toLong()
        val end = ceil(alert.endTime?.let { minOf(it + padding.post, now) } ?: now).toLong()
        return start to end
    }

    /** An alert's or detection's clip covering these times: Frigate puts together the recordings in them, leaving out the gaps between */
    fun clipUrl(alert: FrigateAlert, start: Long, end: Long): String =
        "${server.url}/vod/${alert.camera}/start/$start/end/$end/index.m3u8"

    /**
     * The pieces of recording Frigate has of a camera that overlap these times, oldest first, as
     * start and end in seconds since 1970: what a clip can be widened to. Throws [FrigateException].
     */
    suspend fun recordings(camera: String, after: Double, before: Double): List<Pair<Double, Double>> =
        get("/api/$camera/recordings?after=${String.format(Locale.ROOT, "%.3f", after)}&before=${String.format(Locale.ROOT, "%.3f", before)}") { body ->
            try {
                val array = JSONArray(body.string())
                List(array.length()) { array.getJSONObject(it) }.mapNotNull { item ->
                    val start = item.optDouble("start_time").takeIf { !it.isNaN() }
                    val end = item.optDouble("end_time").takeIf { !it.isNaN() }
                    if (start != null && end != null) start to end else null
                }
            } catch (_: JSONException) {
                throw FrigateException("Frigate's list of the $camera camera's recordings wasn't the JSON list it should be")
            }
        }

    private fun clipRange(alert: FrigateAlert): Pair<Long, Long> =
        floor(alert.startTime).toLong() to ceil(alert.endTime ?: (System.currentTimeMillis() / 1000.0)).toLong()

    // Saving clips (Frigate's exports)

    /**
     * The login's role at Frigate, "admin" or "viewer" (or a custom role), from `/api/profile`; null
     * when Frigate doesn't say. Only admins may file a saved clip in a case.
     */
    suspend fun role(): String? = try {
        get("/api/profile") { JSONObject(it.string()).optString("role").ifEmpty { null } }
    } catch (_: FrigateException) {
        null
    } catch (_: JSONException) {
        null
    }

    /** Frigate's export cases, by name (Frigate 0.18 and later). Throws [FrigateException]. */
    suspend fun cases(): List<FrigateCase> = get("/api/cases") { body ->
        try {
            val array = JSONArray(body.string())
            (0 until array.length()).mapNotNull { array.optJSONObject(it) }
                .mapNotNull { json ->
                    val id = json.opt("id")?.toString()?.takeIf { it.isNotEmpty() && it != "null" } ?: return@mapNotNull null
                    FrigateCase(id, json.optString("name").ifEmpty { return@mapNotNull null })
                }
                .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        } catch (_: JSONException) {
            throw FrigateException("Frigate's list of export cases wasn't the JSON list it should be")
        }
    }

    /** Makes a new export case, as Frigate's Export dialog does (admins only). Throws [FrigateException]. */
    suspend fun createCase(name: String): FrigateCase {
        val json = post("/api/cases", JSONObject().put("name", name), "make the case \"$name\"")
        val id = json.opt("id")?.toString()?.takeIf { it.isNotEmpty() && it != "null" }
            ?: throw FrigateException("Frigate made the case \"$name\" but didn't give its id")
        return FrigateCase(id, json.optString("name").ifEmpty { name })
    }

    /**
     * Asks Frigate to save the camera's recording of these times as a clip of its own, as its Export
     * dialog does; returns the export's id, whose job [exportJob] follows. An empty [name] leaves it to
     * Frigate, which names it by camera and times. Throws [FrigateException].
     */
    suspend fun startExport(camera: String, start: Long, end: Long, name: String, caseId: String?): String {
        val body = JSONObject().put("source", "recordings")
        if (name.isNotEmpty()) body.put("name", name)
        if (caseId != null) body.put("export_case_id", caseId)
        val json = post("/api/export/$camera/start/$start/end/$end", body, "save the clip")
        return json.opt("export_id")?.toString()?.takeIf { it.isNotEmpty() && it != "null" }
            ?: throw FrigateException("Frigate accepted the clip to save but gave no export id: ${json.toString().take(200)}")
    }

    /** Where Frigate is with saving a clip: queued, running, success, failed or cancelled. Throws [FrigateException]. */
    suspend fun exportJob(id: String): FrigateExportJob = get("/api/jobs/export/$id") { body ->
        val json = try {
            JSONObject(body.string())
        } catch (_: JSONException) {
            throw FrigateException("Frigate's answer about saving the clip $id wasn't JSON")
        }
        val status = json.optString("status").ifEmpty { throw FrigateException("Frigate's answer about saving the clip $id had no status") }
        FrigateExportJob(
            status = status,
            percent = json.optDouble("progress_percent").takeIf { !it.isNaN() },
            error = json.optString("error_message").takeIf { it.isNotEmpty() && it != "null" },
        )
    }

    /**
     * POSTs JSON with the login. Frigate's refusals come with a `message` (or FastAPI's `detail`),
     * which the error gives, with the HTTP status; [doing] says what was asked, e.g. "save the clip".
     */
    private suspend fun post(path: String, json: JSONObject, doing: String): JSONObject = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(server.url + path)
            .post(json.toString().toRequestBody("application/json".toMediaType()))
            .build()
        try {
            http.newCall(request).execute().use { response ->
                val text = response.body.string()
                val reply = try { JSONObject(text) } catch (_: JSONException) { null }
                if (response.code == 401) throw FrigateException("Frigate refused the login: check the username and password", stopRetrying = true)
                if (!response.isSuccessful) {
                    val reason = reply?.optString("message")?.takeIf { it.isNotEmpty() }
                        ?: reply?.optString("detail")?.takeIf { it.isNotEmpty() && !it.startsWith("[") }
                        ?: reply?.optJSONArray("detail")?.let { details ->
                            (0 until details.length()).mapNotNull { details.optJSONObject(it)?.optString("msg") }.joinToString("; ")
                        }
                    val said = reason?.let { ": $it" } ?: ""
                    throw FrigateException(
                        when {
                            response.code == 403 -> "Frigate refused to $doing for this login (HTTP 403)$said. Frigate lets only admins file saved clips in a case."
                            response.code == 404 && reason == null -> "Frigate at ${server.url} has no $path (HTTP 404): this version of Frigate can't $doing for apps; Frigate 0.18 can."
                            else -> "Frigate couldn't $doing (HTTP ${response.code})$said"
                        },
                    )
                }
                reply ?: throw FrigateException("Frigate's answer when asked to $doing wasn't JSON: ${text.take(200)}")
            }
        } catch (e: IOException) {
            throw FrigateException(failureText(e), stopRetrying = trust.changed, unreachable = !trust.changed && isUnreachable(e), cause = e)
        }
    }
}

/** One of Frigate's export cases, which file saved clips together (Frigate 0.18) */
data class FrigateCase(val id: String, val name: String)

/** Where Frigate is with saving a clip (`/api/jobs/export/<id>`): [status] queued, running, success, failed or cancelled */
data class FrigateExportJob(val status: String, val percent: Double?, val error: String?)

/** Frigate's /api/config gives each camera's settings with the global ones already applied */
private fun parseCaptureTimes(root: JSONObject): Map<String, FrigateCapture> {
    fun record(section: JSONObject?, kind: String) = section?.optJSONObject("record")?.optJSONObject(kind)
    fun value(key: String, vararg sections: JSONObject?): Double =
        sections.firstNotNullOfOrNull { section ->
            section?.optDouble(key)?.takeIf { !it.isNaN() && it >= 0 }?.coerceAtMost(300.0)
        } ?: DEFAULT_CAPTURE_S
    val cameras = root.optJSONObject("cameras") ?: JSONObject()
    val times = mutableMapOf<String, FrigateCapture>()
    for (kind in listOf("alerts", "detections")) {
        val global = record(root, kind)
        for (name in cameras.keys()) {
            val own = record(cameras.optJSONObject(name), kind)
            times["${kind.dropLast(1)}/$name"] = FrigateCapture(value("pre_capture", own, global), value("post_capture", own, global))
        }
    }
    AppLog.i("Frigate", "Clips padded per camera: " + times.toSortedMap().entries.joinToString("; ") { (key, capture) ->
        "$key ${capture.pre.toInt()} s before, ${capture.post.toInt()} s after"
    })
    return times
}

private fun parseAlert(json: JSONObject, kind: FrigateKind = FrigateKind.Alert): FrigateAlert? {
    val data = json.optJSONObject("data") ?: json.optString("data").let { runCatching { JSONObject(it) }.getOrNull() }
    val objects = data?.optJSONArray("objects")
    return FrigateAlert(
        id = json.getString("id"),
        camera = json.getString("camera"),
        startTime = seconds(json, "start_time") ?: return null,
        endTime = seconds(json, "end_time"),
        thumbPath = json.optString("thumb_path"),
        objects = List(objects?.length() ?: 0) { objects!!.optString(it).removeSuffix("-verified") }.filter { it.isNotEmpty() }.distinct(),
        kind = kind,
    )
}

/** Most of what comes through the socket is about other things. A review that can't be read may be an alert. */
private fun isAlertChange(message: String): Boolean {
    if ("reviews" !in message) return false
    return runCatching {
        val root = JSONObject(message)
        if (root.optString("topic") != "reviews") return false
        JSONObject(root.optString("payload")).optJSONObject("after")?.optString("severity") != "detection"
    }.getOrDefault(true)
}

/** A time in seconds; Frigate gives a number, though its API description says a date */
private fun seconds(json: JSONObject, key: String): Double? {
    if (json.isNull(key)) return null
    json.optDouble(key).takeUnless { it.isNaN() }?.let { return it }
    return try {
        OffsetDateTime.parse(json.optString(key)).toEpochSecond().toDouble()
    } catch (_: DateTimeParseException) {
        null
    }
}
