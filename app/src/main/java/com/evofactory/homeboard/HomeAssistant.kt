package com.evofactory.homeboard

import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import kotlin.math.roundToInt

private const val COMMAND_TIMEOUT_MS = 10_000L
private const val NO_ANSWER = "No answer from Home Assistant"

// Longer than OkHttp's connect timeout, so an unreachable address reports why
private const val LOGIN_TIMEOUT_MS = 15_000L

// Identifies the TV to Home Assistant's login: shown as the client of its refresh token in the
// Home Assistant profile. Any URL will do, as long as the redirect address is on the same host.
private const val CLIENT_ID = "https://www.evofactory.com/homeboard/"
private const val REDIRECT_URI = "https://www.evofactory.com/homeboard/"

/**
 * Can't reach or log in to Home Assistant, the connection dropped, or a command failed. [code] is
 * Home Assistant's error code for a failed command, e.g. "not_found".
 */
class HaException(
    message: String,
    val tokenRejected: Boolean = false,
    cause: Throwable? = null,
    val code: String? = null,
) : Exception(message, cause) {
    init {
        AppLog.w("HomeAssistant", message, cause)
    }
}

/**
 * Where Home Assistant is and how the TV logs in: a long-lived access [token], or the
 * [refreshToken] from logging in with a username and password (the password isn't kept).
 */
data class HaServer(val url: String, val token: String = "", val refreshToken: String = "") {
    val isSet get() = url.isNotEmpty() && (token.isNotEmpty() || refreshToken.isNotEmpty())

    /** Access token for one connection: the long-lived token, or a new one (they last 30 minutes) */
    suspend fun accessToken(): String {
        if (refreshToken.isEmpty()) return token
        val reply = postForm(
            "$url/auth/token",
            "grant_type" to "refresh_token",
            "refresh_token" to refreshToken,
            "client_id" to CLIENT_ID,
        )
        return reply.optString("access_token").ifEmpty { throw HaException("Unexpected reply from Home Assistant") }
    }
}

/** Where a login with username and password stands */
sealed interface HaLoginStep {
    /** Home Assistant wants the two-factor code; [error] if the last one was wrong */
    class NeedsCode(val flowId: String, val error: String? = null) : HaLoginStep

    class LoggedIn(val refreshToken: String) : HaLoginStep
}

/**
 * Logs in with a username and password, like Home Assistant's own apps. Throws [HaException] if
 * they're wrong; a user with two-factor authentication gets [HaLoginStep.NeedsCode].
 */
suspend fun haLogIn(baseUrl: String, username: String, password: String): HaLoginStep {
    val flow = postJson(
        "$baseUrl/auth/login_flow",
        JSONObject()
            .put("client_id", CLIENT_ID)
            .put("handler", JSONArray().put("homeassistant").put(JSONObject.NULL))
            .put("redirect_uri", REDIRECT_URI),
    )
    val flowId = flow.optString("flow_id").ifEmpty { throw HaException("Unexpected reply from Home Assistant") }
    val fields = JSONObject().put("username", username).put("password", password)
    return continueLogIn(baseUrl, flowId, fields)
}

/** Sends the two-factor code of a login that's waiting for it */
suspend fun haSendCode(baseUrl: String, flowId: String, code: String): HaLoginStep =
    continueLogIn(baseUrl, flowId, JSONObject().put("code", code))

/** Ends a username-and-password login: its refresh token stops working. Best effort. */
suspend fun haRevoke(server: HaServer) {
    if (server.refreshToken.isEmpty()) return
    try {
        postForm("${server.url}/auth/revoke", "token" to server.refreshToken)
    } catch (_: HaException) {
        // Unreachable: it stays listed in the Home Assistant profile, where it can be removed
    }
}

private suspend fun continueLogIn(baseUrl: String, flowId: String, fields: JSONObject): HaLoginStep {
    var step = postJson("$baseUrl/auth/login_flow/$flowId", fields.put("client_id", CLIENT_ID))
    // A user with several two-factor methods chooses one first: take the first
    if (step.optString("step_id") == "select_mfa_module") {
        val module = step.optJSONArray("data_schema")?.optJSONObject(0)?.optJSONArray("options")
            ?.optJSONArray(0)?.optString(0) ?: throw HaException("Unexpected reply from Home Assistant")
        step = postJson(
            "$baseUrl/auth/login_flow/$flowId",
            JSONObject().put("client_id", CLIENT_ID).put("multi_factor_auth_module", module),
        )
    }
    val error = step.optJSONObject("errors")?.optString("base")
    return when (step.optString("type")) {
        "create_entry" -> {
            // The result is a one-time code, exchanged for the refresh token
            val reply = postForm(
                "$baseUrl/auth/token",
                "grant_type" to "authorization_code",
                "code" to step.getString("result"),
                "client_id" to CLIENT_ID,
            )
            HaLoginStep.LoggedIn(
                reply.optString("refresh_token").ifEmpty { throw HaException("Unexpected reply from Home Assistant") },
            )
        }
        "form" -> when {
            step.optString("step_id") == "mfa" ->
                HaLoginStep.NeedsCode(flowId, if (error == "invalid_code") "Wrong code, try again" else null)
            error == "invalid_auth" -> throw HaException("Wrong username or password")
            else -> throw HaException("Login failed${error?.let { ": $it" } ?: ""}")
        }
        "abort" -> throw HaException(
            when (val reason = step.optString("reason")) {
                "too_many_retry" -> "Too many wrong codes: log in again"
                "login_expired" -> "The login took too long: log in again"
                else -> "Login stopped: $reason"
            },
        )
        else -> throw HaException("Unexpected reply from Home Assistant")
    }
}

private suspend fun postJson(url: String, body: JSONObject): JSONObject =
    post(url, body.toString().toRequestBody("application/json".toMediaType()))

private suspend fun postForm(url: String, vararg fields: Pair<String, String>): JSONObject =
    post(url, FormBody.Builder().apply { fields.forEach { (name, value) -> add(name, value) } }.build())

private suspend fun post(url: String, body: okhttp3.RequestBody): JSONObject = withContext(Dispatchers.IO) {
    val baseUrl = url.substringBefore("/auth/")
    val request = Request.Builder().url(url).post(body).build()
    try {
        httpClient.newCall(request).execute().use { response ->
            val text = response.body.string()
            when {
                // Refresh token revoked or made for another client ID, or the user was removed or deactivated
                response.code == 400 && url.endsWith("/auth/token") ->
                    throw HaException("Home Assistant ended the TV's login: log in again", tokenRejected = true)
                response.code == 403 -> throw HaException("Home Assistant refused: too many failed logins, or user disabled")
                !response.isSuccessful -> throw HaException("No Home Assistant login at $baseUrl (HTTP ${response.code})")
            }
            try {
                if (text.isBlank()) JSONObject() else JSONObject(text)
            } catch (_: JSONException) {
                throw HaException("Unexpected reply from Home Assistant")
            }
        }
    } catch (e: IOException) {
        throw HaException(describeFailure(baseUrl, e, null), cause = e)
    }
}

/**
 * An entity's state and attributes (friendly name, unit…). Home Assistant's friendly name starts
 * with the device's name, e.g. "Kitchen Sensor Kitchen PM10" for "Kitchen PM10" on the device
 * "Kitchen Sensor": [entityName] is the name without it, when known. [area] is its room, if any.
 */
class HaEntity(
    val id: String,
    val state: String,
    val attributes: JSONObject,
    val entityName: String? = null,
    val area: String? = null,
) {
    val domain get() = id.substringBefore('.')
    val fullName: String get() = attributes.string("friendly_name") ?: id
    val name: String get() = entityName ?: fullName
    val unit: String? get() = attributes.string("unit_of_measurement")

    /** What it measures or detects, e.g. "temperature" or "door"; null if not set */
    val deviceClass: String? get() = attributes.string("device_class")

    /** Material Design Icons name, as on the Home Assistant dashboard: the one set for it, or its type's */
    val icon: String get() = attributes.string("icon") ?: defaultHaIcon(domain, deviceClass, state)

    /** Scenes, scripts and buttons: shown as buttons that run them */
    val isAction get() = domain in ActionDomains

    /** What can be shown above the app row: actions, weather, sensors and binary sensors (doors, motion…) */
    val isPickable get() = isAction || domain in setOf("weather", "sensor", "binary_sensor")

    /** Weather: the current temperature, in [temperatureUnit] */
    val temperature: Double? get() = attributes.optDouble("temperature").takeUnless { it.isNaN() }
    val temperatureUnit: String? get() = attributes.string("temperature_unit")

    /** A climate's set temperature, or its range in heat/cool, e.g. "21.0°" or "19.0–24.0°" */
    private val climateTarget: String?
        get() {
            fun value(key: String) = attributes.optDouble(key).takeUnless { it.isNaN() }
            value("temperature")?.let { return "%.1f°".format(java.util.Locale.ROOT, it) }
            val low = value("target_temp_low") ?: return null
            val high = value("target_temp_high") ?: return null
            return "%.1f–%.1f°".format(java.util.Locale.ROOT, low, high)
        }

    /** A cover's position, 0 closed to 100 fully open, when it reports one */
    val coverPosition: Int?
        get() = attributes.takeIf { it.has("current_position") }?.optDouble("current_position")?.takeUnless { it.isNaN() }?.roundToInt()

    /** The reading as shown, e.g. "12.4 °C" or "Open"; a dash while the sensor has no value */
    val reading: String
        get() = when {
            state in setOf("unavailable", "unknown", "") -> "—"
            domain == "weather" ->
                listOfNotNull(weatherLabel(state), temperature?.let { "${it.roundToInt()} ${temperatureUnit.orEmpty()}".trim() })
                    .joinToString(" · ")
            domain == "binary_sensor" -> binarySensorLabel(deviceClass, state) ?: state
            deviceClass == "timestamp" -> formatTimestamp(state) ?: state
            // Fixed states, e.g. "running_rinse": shown "Running rinse"
            deviceClass == "enum" -> state.words()
            // From dashboards: lights, switches, covers… show their state in words
            // Its mode, then the temperature it's set to (a range in heat/cool), e.g. "Heat → 21.0°"
            domain == "climate" -> listOfNotNull(state.words(), climateTarget).joinToString(CLIMATE_ARROW)
            // How far it's open, e.g. "45% open", following it as it moves; "Closed" at 0
            domain == "cover" && coverPosition != null -> if (coverPosition == 0) "Closed" else "$coverPosition% open"
            domain in PersonDomains -> when (state) {
                "home" -> "Home"
                "not_home" -> "Away"
                else -> state.words()
            }
            domain !in ValueDomains && unit == null -> state.words()
            else -> listOfNotNull(state, unit).joinToString(" ")
        }
}

/** A state as words: "not_home" → "Not home" */
private fun String.words() = replace('_', ' ').replaceFirstChar { it.uppercase() }

// Whose state is a value to show as it is, e.g. "21.5" or "Partly cloudy"
private val ValueDomains = setOf("sensor", "input_number", "number", "input_text", "text", "counter", "select", "input_select")

private val PersonDomains = setOf("person", "device_tracker")

/** A sensor's time, e.g. "2026-11-03T05:12:00+00:00", in local time: 06:12 today, otherwise with the date */
private fun formatTimestamp(state: String): String? {
    val time = try {
        OffsetDateTime.parse(state).atZoneSameInstant(ZoneId.systemDefault())
    } catch (_: DateTimeParseException) {
        return null
    }
    val pattern = if (time.toLocalDate() == LocalDate.now()) "HH:mm" else "d MMM HH:mm"
    return time.format(DateTimeFormatter.ofPattern(pattern))
}

/** One step of a weather forecast: an hour or a day */
class HaForecast(json: JSONObject) {
    /** When it starts; null if Home Assistant gave no time this app understands */
    val time: ZonedDateTime? = json.string("datetime")?.let {
        try {
            OffsetDateTime.parse(it).atZoneSameInstant(ZoneId.systemDefault())
        } catch (_: DateTimeParseException) {
            null
        }
    }
    val condition: String? = json.string("condition")
    val temperature: Double? = json.optDouble("temperature").takeUnless { it.isNaN() }

    /** The day's lowest temperature, in daily forecasts */
    val lowTemperature: Double? = json.optDouble("templow").takeUnless { it.isNaN() }

    /** Chance of rain in %, or else the expected amount in mm (or inches); what the source gives */
    val rainChance: Double? = json.optDouble("precipitation_probability").takeUnless { it.isNaN() }
    val rain: Double? = json.optDouble("precipitation").takeUnless { it.isNaN() }
}

/**
 * One of Home Assistant's notifications, the list under its bell: added by automations with
 * `persistent_notification.create`, or by Home Assistant itself. [message] is Markdown.
 */
class HaNotification(json: JSONObject) {
    val id: String = json.optString("notification_id")
    val title: String? = json.string("title")
    val message: String = json.optString("message")

    /** In ms; null if Home Assistant gave no time this app understands */
    val createdAt: Long? = json.string("created_at")?.let {
        try {
            OffsetDateTime.parse(it).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
            null
        }
    }
}

// Scenes and scripts are turned on, buttons pressed
private val ActionDomains = setOf("scene", "script", "button", "input_button")
private val PressedDomains = setOf("button", "input_button")

private class HaRegistryEntry(val name: String?, val area: String?)

/** The string at [key]; null if missing, null or empty */
private fun JSONObject.string(key: String): String? = if (isNull(key)) null else optString(key).ifEmpty { null }

private fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

fun isHaAction(entityId: String) = entityId.substringBefore('.') in ActionDomains

fun isHaWeather(entityId: String) = entityId.substringBefore('.') == "weather"

// That OK can switch on and off on the Assistant tab. Not covers or locks: a slip of the remote
// shouldn't open the garage or the front door.
private val ToggleDomains = setOf("light", "switch", "input_boolean", "fan", "automation")

// Whose state is one of a list of options, chosen from a menu
private val SelectDomains = setOf("select", "input_select")

fun isHaToggle(entityId: String) = entityId.substringBefore('.') in ToggleDomains

/** A select or input select: OK opens a menu of its options */
fun isHaSelect(entityId: String) = entityId.substringBefore('.') in SelectDomains

/** The type an entity is listed under when it has no room: its domain, with helper buttons among the buttons */
fun haEntityType(entityId: String) = entityId.substringBefore('.').let { if (it == "input_button") "button" else it }

// The pings notice a server that vanished without closing the connection (e.g. Home Assistant
// restarting, Wi-Fi gone)
internal val httpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .build()
}

/**
 * Address as typed → base URL, e.g. "192.168.1.20" → "http://192.168.1.20:8123": http:// is
 * assumed without a scheme, and Home Assistant's port 8123 without a port either. Null if invalid.
 */
fun normalizeHaUrl(input: String): String? {
    val text = input.trim()
    if (text.isEmpty()) return null
    val withScheme = when {
        "://" in text -> text
        ':' in text -> "http://$text"
        else -> "http://${text.trimEnd('/')}:8123"
    }
    // Only the server: anything copied from the browser after it (e.g. /lovelace/0) goes
    val url = withScheme.toHttpUrlOrNull() ?: return null
    return url.newBuilder().encodedPath("/").query(null).fragment(null).build().toString().trimEnd('/')
}

/**
 * Connects to the WebSocket API of the Home Assistant at [server], logs in, runs [block], then
 * disconnects. Call it on the main thread: commands and events are handled there. Throws
 * [HaException] if Home Assistant can't be reached, rejects the login, or the connection drops.
 */
suspend fun <T> haSession(server: HaServer, block: suspend HaSession.() -> T): T {
    val baseUrl = server.url
    val token = server.accessToken()
    val incoming = Channel<JSONObject>(Channel.UNLIMITED)
    val request = Request.Builder().url("$baseUrl/api/websocket").build()
    val socket = httpClient.newWebSocket(request, object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            // Parsed here, off the main thread: the full entity list can be large
            try {
                incoming.trySend(JSONObject(text))
            } catch (_: JSONException) {
                incoming.close(HaException("Unexpected reply from Home Assistant"))
                webSocket.cancel()
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            incoming.close(HaException("Home Assistant closed the connection"))
            webSocket.close(1000, null)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            incoming.close(HaException(describeFailure(baseUrl, t, response), cause = t))
        }
    })
    try {
        logIn(socket, incoming, token)
        return coroutineScope {
            val session = HaSession(socket, baseUrl, token)
            // A dropped connection ends this loop with an HaException, which cancels the block
            val reader = launch { for (message in incoming) session.dispatch(message) }
            block(session).also { reader.cancel() }
        }
    } finally {
        // Politely if still connected
        if (!socket.close(1000, null)) socket.cancel()
    }
}

private suspend fun logIn(socket: WebSocket, incoming: ReceiveChannel<JSONObject>, token: String) {
    val reply = withTimeoutOrNull(LOGIN_TIMEOUT_MS) {
        var message = incoming.receive()
        if (message.optString("type") == "auth_required") {
            socket.send(JSONObject().put("type", "auth").put("access_token", token).toString())
            message = incoming.receive()
        }
        message
    } ?: throw HaException(NO_ANSWER)
    when (reply.optString("type")) {
        "auth_ok" -> Unit
        "auth_invalid" -> throw HaException("Home Assistant rejected the token", tokenRejected = true)
        else -> throw HaException("Unexpected reply from Home Assistant")
    }
}

internal fun describeFailure(baseUrl: String, t: Throwable, response: Response?): String = when {
    response != null -> "No Home Assistant at $baseUrl (HTTP ${response.code})"
    t is UnknownHostException -> "Unknown address: $baseUrl"
    t is ConnectException || t is SocketTimeoutException -> "Can't reach Home Assistant at $baseUrl"
    t is SSLException -> "HTTPS problem: ${t.message}"
    else -> "Connection lost: ${t.message ?: t.javaClass.simpleName}"
}

/**
 * A logged-in connection, see [haSession]. Use it on the main thread only. [accessToken] is the
 * token it logged in with, also good for Home Assistant's REST API at [baseUrl] while it lasts.
 */
class HaSession internal constructor(private val socket: WebSocket, val baseUrl: String, internal val accessToken: String) {
    private var lastId = 0
    private val results = mutableMapOf<Int, CompletableDeferred<Any>>()
    private val subscriptions = mutableMapOf<Int, (JSONObject) -> Unit>()

    /** Sends a command and returns its result; throws [HaException] if Home Assistant reports an error */
    suspend fun command(type: String, fields: JSONObject.() -> Unit = {}): Any = send(++lastId, type, fields)

    /** Starts a subscription: [onEvent] gets each of its events for as long as the session lasts */
    suspend fun subscribe(type: String, fields: JSONObject.() -> Unit = {}, onEvent: (JSONObject) -> Unit) {
        val id = ++lastId
        // Registered first: the first event can follow the result immediately
        subscriptions[id] = onEvent
        try {
            send(id, type, fields)
        } catch (e: HaException) {
            subscriptions.remove(id)
            throw e
        }
    }

    /** All entities with their current state */
    suspend fun getStates(): List<HaEntity> {
        val registry = registry()
        val states = command("get_states") as? JSONArray ?: throw HaException("Unexpected reply from Home Assistant")
        return states.objects().map { state ->
            val id = state.getString("entity_id")
            val entry = registry[id]
            HaEntity(id, state.optString("state"), state.optJSONObject("attributes") ?: JSONObject(), entry?.name, entry?.area)
        }
    }

    /**
     * Each entity's name without its device's name, and its room, by entity id, from Home
     * Assistant's registries (as its own dashboards do). An entity's room is its device's, unless
     * set for the entity itself. Empty if this Home Assistant doesn't tell.
     */
    private suspend fun registry(): Map<String, HaRegistryEntry> {
        val entities = (optionalCommand("config/entity_registry/list_for_display") as? JSONObject)
            ?.optJSONArray("entities") ?: return emptyMap()
        val areaNames = (optionalCommand("config/area_registry/list") as? JSONArray).objects()
            .associate { it.optString("area_id") to it.string("name") }
        val deviceAreas = (optionalCommand("config/device_registry/list") as? JSONArray).objects()
            .associate { it.optString("id") to it.string("area_id") }
        return entities.objects().associate { entry ->
            val areaId = entry.string("ai") ?: entry.string("di")?.let { deviceAreas[it] }
            entry.optString("ei") to HaRegistryEntry(entry.string("en"), areaId?.let { areaNames[it] })
        }
    }

    private suspend fun optionalCommand(type: String): Any? = try {
        command(type)
    } catch (_: HaException) {
        null
    }

    /**
     * Keeps [entities] up to date with the given entities, starting with their current state.
     * Uses Home Assistant's compact format: "a" added (full state), "c" changes, "r" removed.
     */
    suspend fun followEntities(entityIds: List<String>, entities: MutableMap<String, HaEntity>) {
        val registry = registry()
        subscribe("subscribe_entities", { put("entity_ids", JSONArray(entityIds)) }) { event ->
            event.optJSONObject("a")?.let { added ->
                for (id in added.keys()) {
                    val state = added.getJSONObject(id)
                    entities[id] = HaEntity(
                        id,
                        state.optString("s"),
                        state.optJSONObject("a") ?: JSONObject(),
                        registry[id]?.name,
                        registry[id]?.area,
                    )
                }
            }
            event.optJSONObject("c")?.let { changed ->
                for (id in changed.keys()) {
                    val old = entities[id] ?: continue
                    val diff = changed.getJSONObject(id)
                    val attributes = JSONObject(old.attributes.toString())
                    val plus = diff.optJSONObject("+")
                    plus?.optJSONObject("a")?.let { for (key in it.keys()) attributes.put(key, it.get(key)) }
                    diff.optJSONObject("-")?.optJSONArray("a")?.let { for (i in 0 until it.length()) attributes.remove(it.getString(i)) }
                    entities[id] = HaEntity(id, plus?.optString("s", old.state) ?: old.state, attributes, old.entityName, old.area)
                }
            }
            event.optJSONArray("r")?.let { for (i in 0 until it.length()) entities.remove(it.getString(i)) }
        }
    }

    /**
     * Keeps [onForecast] up to date with a weather entity's forecast of [type]: "hourly" or
     * "daily". Home Assistant sends it again whenever it's updated. False if this weather has no
     * forecast of that type (each weather service offers its own).
     */
    suspend fun followForecast(entityId: String, type: String, onForecast: (List<HaForecast>) -> Unit): Boolean = try {
        subscribe("weather/subscribe_forecast", {
            put("entity_id", entityId)
            put("forecast_type", type)
        }) { event ->
            onForecast(event.optJSONArray("forecast").objects().map(::HaForecast))
        }
        true
    } catch (_: HaException) {
        false
    }

    /**
     * Keeps [notifications] up to date with Home Assistant's notifications, by id, starting with
     * the current ones, calling [onNew] when one is added later. False if this Home Assistant
     * doesn't offer them.
     */
    suspend fun followNotifications(notifications: MutableMap<String, HaNotification>, onNew: () -> Unit): Boolean = try {
        subscribe("persistent_notification/subscribe") { event ->
            val changed = event.optJSONObject("notifications") ?: return@subscribe
            val ids = changed.keys().asSequence().toList()
            val type = event.optString("type")
            if (type == "removed") {
                ids.forEach { notifications.remove(it) }
                return@subscribe
            }
            // "current" has them all: those dismissed while disconnected go
            if (type == "current") notifications.keys.retainAll(ids.toSet())
            for (id in ids) changed.optJSONObject(id)?.let { notifications[id] = HaNotification(it) }
            // "added", or "updated" when one is created again under its id: unread again
            if (type != "current" && ids.isNotEmpty()) {
                AppLog.i("HaAlerts", "Persistent notification $type: ${ids.joinToString()}")
                onNew()
            }
        }
        true
    } catch (_: HaException) {
        false
    }

    /** The dashboards: Home Assistant's default one, Overview, then the ones added to it */
    suspend fun dashboards(): List<HaDashboardInfo> =
        listOf(HaDashboardInfo(null, "Overview")) +
            (optionalCommand("lovelace/dashboards/list") as? JSONArray).objects().mapNotNull { board ->
                val path = board.string("url_path") ?: return@mapNotNull null
                HaDashboardInfo(path, board.string("title") ?: path)
            }

    /**
     * A dashboard's layout, by its [urlPath] (null for the default one), as Home Assistant stores
     * it; null if it has none, e.g. when Home Assistant builds it itself
     */
    suspend fun dashboardConfig(urlPath: String?): JSONObject? = try {
        command("lovelace/config") { if (urlPath != null) put("url_path", urlPath) } as? JSONObject
    } catch (_: HaException) {
        null
    }

    /** Calls [onSaved] when one of the dashboards at [urlPaths] is saved in Home Assistant; false if Home Assistant won't tell */
    suspend fun followDashboardEdits(urlPaths: Set<String?>, onSaved: () -> Unit): Boolean = try {
        subscribe("subscribe_events", { put("event_type", "lovelace_updated") }) { event ->
            // The default dashboard is "lovelace" in the event, but has no url path when read
            val path = event.optJSONObject("data")?.string("url_path")?.takeUnless { it == "lovelace" }
            AppLog.d("HomeAssistant", "Dashboard ${path ?: "Overview"} saved in Home Assistant${if (path in urlPaths) "" else ", not shown here"}")
            if (path in urlPaths) onSaved()
        }
        AppLog.d("HomeAssistant", "Following edits of ${urlPaths.map { it ?: "Overview" }.sorted().joinToString()}")
        true
    } catch (_: HaException) {
        false
    }

    /**
     * Each entity's states since [since] (milliseconds), oldest first, from the state it had then.
     * Home Assistant's compact format: "s" the state, "lc" when it changed (only when not "lu"),
     * "lu" when it was updated, in seconds.
     */
    suspend fun history(entityIds: List<String>, since: Long): Map<String, List<HaHistoryPoint>> {
        val result = command("history/history_during_period") {
            put("start_time", java.time.Instant.ofEpochMilli(since).toString())
            put("entity_ids", JSONArray(entityIds))
            put("minimal_response", true)
            put("no_attributes", true)
            put("significant_changes_only", false)
        } as? JSONObject ?: return emptyMap()
        return withContext(Dispatchers.Default) {
            result.keys().asSequence().associateWith { id ->
                result.optJSONArray(id).objects().mapNotNull { state ->
                    val seconds = state.optDouble("lc").takeUnless { it.isNaN() } ?: state.optDouble("lu")
                    if (seconds.isNaN()) null else HaHistoryPoint((seconds * 1000).toLong(), state.optString("s"))
                }
            }
        }
    }

    /** Switches a light, switch, fan or input boolean on if it's off, and off if it's on */
    suspend fun toggle(entityId: String) = callService(entityId, "toggle")

    /** Sets a select or input select to [option], one of its options */
    suspend fun selectOption(entityId: String, option: String) = callService(entityId, "select_option") { put("option", option) }

    /** Puts a climate entity on one of its presets */
    suspend fun setPresetMode(entityId: String, preset: String) = callService(entityId, "set_preset_mode") { put("preset_mode", preset) }

    /** Opens, stops or closes a cover: [service] is open_cover, stop_cover or close_cover */
    suspend fun moveCover(entityId: String, service: String) = callService(entityId, service)

    /** Runs a scene or script, or presses a button */
    suspend fun run(entityId: String) {
        val domain = entityId.substringBefore('.')
        callService(entityId, if (domain in PressedDomains) "press" else "turn_on")
    }

    /** Runs what a dashboard card's tap runs: its action, with its data and target as the dashboard gives them */
    suspend fun perform(tap: HaTap) {
        AppLog.i("HomeAssistant", "Calling ${tap.domain}.${tap.service} from a dashboard card")
        try {
            command("call_service") {
                put("domain", tap.domain)
                put("service", tap.service)
                tap.target?.let { put("target", it) }
                tap.data?.let { put("service_data", it) }
            }
        } catch (e: HaException) {
            if (e.message == NO_ANSWER) socket.cancel()
            throw e
        }
    }

    /**
     * Calls [service] on [entityId]. No answer means the connection is most likely dead without
     * having noticed, e.g. after the TV changed network: it's dropped, so the next try reconnects
     * rather than waiting for the pings to notice.
     */
    private suspend fun callService(entityId: String, service: String, data: (JSONObject.() -> Unit)? = null) {
        try {
            command("call_service") {
                put("domain", entityId.substringBefore('.'))
                put("service", service)
                put("target", JSONObject().put("entity_id", entityId))
                if (data != null) put("service_data", JSONObject().apply(data))
            }
        } catch (e: HaException) {
            if (e.message == NO_ANSWER) socket.cancel()
            throw e
        }
    }

    private suspend fun send(id: Int, type: String, fields: JSONObject.() -> Unit): Any {
        val result = CompletableDeferred<Any>()
        results[id] = result
        try {
            socket.send(JSONObject().put("id", id).put("type", type).apply(fields).toString())
            // A timeout is reported as an HaException: a TimeoutCancellationException would look
            // like the caller being cancelled
            return withTimeoutOrNull(COMMAND_TIMEOUT_MS) { result.await() }
                ?: throw HaException(NO_ANSWER)
        } finally {
            results.remove(id)
        }
    }

    internal fun dispatch(message: JSONObject) {
        val id = message.optInt("id")
        when (message.optString("type")) {
            "result" -> {
                val result = results[id] ?: return
                if (message.optBoolean("success")) {
                    result.complete(message.opt("result") ?: JSONObject.NULL)
                } else {
                    val error = message.optJSONObject("error")
                    result.completeExceptionally(
                        HaException(
                            error?.string("message") ?: "Home Assistant reported an error",
                            code = error?.string("code"),
                        ),
                    )
                }
            }
            "event" -> subscriptions[id]?.invoke(message.getJSONObject("event"))
        }
    }
}

/** Between a climate's mode and the temperature it's set to, in its reading */
const val CLIMATE_ARROW = " → "
