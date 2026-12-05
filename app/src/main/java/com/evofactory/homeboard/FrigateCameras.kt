package com.evofactory.homeboard

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID

/**
 * A camera found in Frigate's configuration: a Frigate camera, or a go2rtc stream no Frigate camera
 * uses. Relay addresses are Frigate's restream without a login; a direct address is the camera's own,
 * without its login when Frigate masked it (`…NeedsLogin`). As the iPad's `FrigateCameraOffer`.
 */
data class FrigateCameraOffer(
    val id: String,
    val name: String,
    val relayUrl: String = "",
    val directUrl: String = "",
    val subRelayUrl: String = "",
    val subDirectUrl: String = "",
    val directNeedsLogin: Boolean = false,
    val subDirectNeedsLogin: Boolean = false,
)

/** What importing one offer does to the TV's cameras */
data class FrigateCameraPlan(
    // The camera already here that has one of the offer's addresses
    val existing: Camera?,
    // The camera as it would be saved; null when the offer has no address that can be used
    val result: Camera?,
    // Direct addresses left out: Frigate masked their login and none was found or given
    val leftOut: Int = 0,
) {
    val changes: Boolean get() = result != null && result != existing
}

/** A camera's four addresses, by stream and kind */
private enum class Slot {
    Relay, Direct, SubRelay, SubDirect;

    val isRelay get() = this == Relay || this == SubRelay

    fun of(camera: Camera): String = when (this) {
        Relay -> camera.relayUrl
        Direct -> camera.directUrl
        SubRelay -> camera.subRelayUrl
        SubDirect -> camera.subDirectUrl
    }

    fun of(offer: FrigateCameraOffer): String = when (this) {
        Relay -> offer.relayUrl
        Direct -> offer.directUrl
        SubRelay -> offer.subRelayUrl
        SubDirect -> offer.subDirectUrl
    }

    fun set(camera: Camera, address: String): Camera = when (this) {
        Relay -> camera.copy(relayUrl = address)
        Direct -> camera.copy(directUrl = address)
        SubRelay -> camera.copy(subRelayUrl = address)
        SubDirect -> camera.copy(subDirectUrl = address)
    }
}

/**
 * The cameras in Frigate's configuration, and how to add them to the TV's or bring those already
 * there up to date: Frigate's cameras first, in its own order (`ui.order`), then the go2rtc streams no
 * camera uses (a stream and its "_sub" make one camera). The same reading as the iPad's
 * `FrigateCameraImport`: change both together.
 */
class FrigateCameraImport(
    configuration: String,
    frigateHost: String,
    // Unit tests run without Android's log
    log: (String) -> Unit = { AppLog.i("Frigate", it) },
) {
    val offers = mutableListOf<FrigateCameraOffer>()

    /** go2rtc's RTSP login as Frigate gives it; null when its restream has no login */
    var relayLogin: RtspLogin? = null
        private set

    /** go2rtc has a login whose password Frigate didn't give (masked, or an environment variable's name) */
    var relayLoginMasked = false
        private set

    private class End(val stream: String?, val direct: Pair<String, Boolean>?)

    init {
        val root = try {
            JSONObject(configuration)
        } catch (_: JSONException) {
            throw FrigateException("Frigate's configuration (/api/config) isn't JSON, so its cameras can't be read")
        }
        val go2rtc = root.optJSONObject("go2rtc") ?: JSONObject()
        val rtsp = go2rtc.optJSONObject("rtsp") ?: JSONObject()
        val streams = go2rtc.optJSONObject("streams") ?: JSONObject()
        // e.g. ":8554" or "0.0.0.0:8554"
        val relayPort = rtsp.optString("listen").substringAfterLast(':').toIntOrNull() ?: Camera.RELAY_PORT
        val user = rtsp.optString("username")
        val password = rtsp.optString("password")
        val hidden = password.isEmpty() || password.all { it == '*' } || "{FRIGATE_" in password
        if (user.isNotEmpty() || password.isNotEmpty()) {
            if (hidden) relayLoginMasked = true else relayLogin = RtspLogin(user, password)
        }
        val host = if (':' in frigateHost && !frigateHost.startsWith("[")) "[$frigateHost]" else frigateHost
        val loopback = setOf("127.0.0.1", "localhost", "::1", frigateHost.lowercase())

        fun relayAddress(stream: String) =
            "rtsp://$host:$relayPort/" + stream.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

        // The go2rtc stream an address reads, when it's one of Frigate's restream's
        fun relayStream(address: String): String? {
            val a = RtspAddress.parse(address) ?: return null
            if (a.host.lowercase() !in loopback || a.port != relayPort) return null
            val name = a.bare.substringAfter("://").let { rest -> rest.indexOf('/').let { if (it < 0) "" else rest.substring(it) } }
                .substringBefore('?').trimStart('/').let { URLDecoder.decode(it, "UTF-8") }
            return name.takeIf { streams.has(it) }
        }

        // The camera's own address: without Frigate's mask "*:*@", noting it had a login
        fun direct(address: String): Pair<String, Boolean>? {
            val a = RtspAddress.parse(address) ?: return null
            if (a.host.lowercase() in loopback && a.port == relayPort) return null
            val masked = a.user != null && a.user.all { it == '*' } && (a.password ?: "").all { it == '*' }
            return if (masked) a.bare to true else address to false
        }

        fun sources(stream: String): List<String> = when (val value = streams.opt(stream)) {
            is String -> listOf(value)
            is JSONArray -> (0 until value.length()).mapNotNull { value.opt(it) as? String }
            else -> emptyList()
        }

        // A go2rtc stream's camera address: its first RTSP source, through ffmpeg: and other streams
        fun directOf(stream: String, depth: Int = 0): Pair<String, Boolean>? {
            if (depth >= 4) return null
            for (source in sources(stream)) {
                val s = source.removePrefix("ffmpeg:").substringBefore('#')
                if ("://" in s) {
                    val inner = relayStream(s)
                    if (inner != null) directOf(inner, depth + 1)?.let { return it } else direct(s)?.let { return it }
                } else if (streams.has(s)) {
                    directOf(s, depth + 1)?.let { return it }
                }
            }
            return null
        }

        val streamNames = streams.keys().asSequence().toList().sorted()
        val byDirect = mutableMapOf<String, String>()
        for (name in streamNames) {
            val key = directOf(name)?.let { rtspKey(it.first) } ?: continue
            byDirect.putIfAbsent(key, name)
        }

        // One stream of a camera: the relay it reads, or the one reading the same camera, and the camera's own address
        fun end(address: String): End {
            relayStream(address)?.let { return End(it, directOf(it)) }
            val own = direct(address)
            return End(own?.let { rtspKey(it.first) }?.let { byDirect[it] }, own)
        }

        val used = mutableSetOf<String>()
        val cameras = root.optJSONObject("cameras") ?: JSONObject()
        fun order(name: String) = cameras.optJSONObject(name)?.optJSONObject("ui")?.optInt("order", 0) ?: 0
        val cameraNames = cameras.keys().asSequence().toList().sortedWith(compareBy({ order(it) }, { it }))
        for (name in cameraNames) {
            val camera = cameras.optJSONObject(name) ?: JSONObject()
            val inputsArray = camera.optJSONObject("ffmpeg")?.optJSONArray("inputs") ?: JSONArray()
            val inputs = (0 until inputsArray.length()).mapNotNull { inputsArray.optJSONObject(it) }
            fun roles(input: JSONObject): List<String> =
                input.optJSONArray("roles")?.let { r -> (0 until r.length()).map { r.optString(it) } } ?: emptyList()
            val mainInput = inputs.firstOrNull { "record" in roles(it) } ?: inputs.firstOrNull { "detect" in roles(it) } ?: inputs.firstOrNull()
            val mainPath = mainInput?.optString("path").orEmpty()
            val subPath = inputs.firstOrNull { "detect" in roles(it) && it.optString("path") != mainPath }?.optString("path")
            val main = end(mainPath)
            var sub = subPath?.let(::end)
            if (sub == null) {
                // Frigate's live view's streams, then go2rtc's usual name for a camera's lighter stream
                val liveStreams = camera.optJSONObject("live")?.optJSONObject("streams")
                val live = liveStreams?.let { l -> l.keys().asSequence().mapNotNull { l.opt(it) as? String }.toList() }.orEmpty()
                val candidates = live.filter { it != main.stream && streams.has(it) }
                    .sortedWith(compareBy({ if ("sub" in it) 0 else 1 }, { it })) +
                    listOf((main.stream ?: name) + "_sub").filter { streams.has(it) }
                candidates.firstOrNull()?.let { sub = End(it, directOf(it)) }
            }
            val friendly = camera.optString("friendly_name").takeIf { it.isNotEmpty() && it != "null" }
            var offer = FrigateCameraOffer(
                id = "camera:$name",
                name = friendly ?: frigateCameraName(name),
                relayUrl = main.stream?.let(::relayAddress).orEmpty(),
                directUrl = main.direct?.first.orEmpty(),
                directNeedsLogin = main.direct?.second ?: false,
                subRelayUrl = sub?.stream?.let(::relayAddress).orEmpty(),
                subDirectUrl = sub?.direct?.first.orEmpty(),
                subDirectNeedsLogin = sub?.direct?.second ?: false,
            )
            // The same address twice isn't a substream
            if (rtspKey(offer.subDirectUrl) == rtspKey(offer.directUrl) && offer.relayUrl == offer.subRelayUrl) {
                offer = offer.copy(subRelayUrl = "", subDirectUrl = "")
            }
            listOfNotNull(main.stream, sub?.stream).forEach { used += it }
            offers += offer
        }
        for (name in streamNames) {
            if (name in used) continue
            val subName = name + "_sub"
            if (name.endsWith("_sub") && streams.has(name.dropLast(4)) && name.dropLast(4) !in used) continue
            val hasSub = streams.has(subName) && subName !in used
            val main = directOf(name)
            val sub = if (hasSub) directOf(subName) else null
            offers += FrigateCameraOffer(
                id = "stream:$name",
                name = frigateCameraName(name),
                relayUrl = relayAddress(name),
                directUrl = main?.first.orEmpty(),
                directNeedsLogin = main?.second ?: false,
                subRelayUrl = if (hasSub) relayAddress(subName) else "",
                subDirectUrl = sub?.first.orEmpty(),
                subDirectNeedsLogin = sub?.second ?: false,
            )
            used += name
            if (hasSub) used += subName
        }
        log(
            "Cameras in Frigate's configuration: ${cameras.length()}, go2rtc streams: ${streams.length()}, offered: ${offers.size}, relay login: " +
                when {
                    relayLogin != null -> "given"
                    relayLoginMasked -> "masked"
                    else -> "none"
                },
        )
    }

    /**
     * Plans importing [offer] into [cameras], with the relays' login ([relay], else Frigate's) and the
     * login to give direct addresses whose login Frigate masked and no camera here has ([camera])
     */
    fun plan(offer: FrigateCameraOffer, cameras: List<Camera>, relay: RtspLogin?, camera: RtspLogin?): FrigateCameraPlan {
        val offered = Camera(
            id = "", name = offer.name, relayUrl = offer.relayUrl, directUrl = offer.directUrl,
            subRelayUrl = offer.subRelayUrl, subDirectUrl = offer.subDirectUrl,
        )
        val keys = offered.addresses.mapNotNull(::rtspKey).toSet()
        val existing = cameras.firstOrNull { c -> c.addresses.mapNotNull(::rtspKey).any(keys::contains) }

        // The same address with a login, from any camera here; else the login of another of that camera's streams
        fun known(address: String): String? {
            val key = rtspKey(address) ?: return null
            val host = RtspAddress.parse(address)?.host?.lowercase() ?: return null
            val withLogin = cameras.flatMap { it.addresses }.filter { RtspAddress.parse(it)?.user != null }
            withLogin.firstOrNull { rtspKey(it) == key }?.let { return it }
            val other = withLogin.mapNotNull(RtspAddress::parse).firstOrNull { it.host.lowercase() == host } ?: return null
            return RtspLogin(other.user.orEmpty(), other.password.orEmpty()).applyTo(address)
        }

        val relayLogin = relay?.takeIf { !it.isEmpty } ?: this.relayLogin
        val cameraLogin = camera?.takeIf { !it.isEmpty }
        var leftOut = 0
        fun resolve(slot: Slot): String? {
            val address = slot.of(offer)
            if (address.isEmpty()) return null
            if (slot.isRelay) {
                relayLogin?.let { return it.applyTo(address) }
                return if (relayLoginMasked) known(address) else address
            }
            val needsLogin = if (slot == Slot.Direct) offer.directNeedsLogin else offer.subDirectNeedsLogin
            if (!needsLogin) return address
            (known(address) ?: cameraLogin?.applyTo(address))?.let { return it }
            leftOut++
            return null
        }

        var result = existing ?: Camera(name = offer.name)
        for (slot in Slot.entries) {
            val key = rtspKey(slot.of(offer)) ?: continue
            val address = resolve(slot) ?: continue
            // An address here under another stream or kind moves to where Frigate has it
            for (other in Slot.entries) if (other != slot && rtspKey(other.of(result)) == key) result = other.set(result, "")
            result = slot.set(result, address)
        }
        if (result.url.isEmpty() && result.substreamUrl.isNotEmpty()) {
            // Only a substream could be used: it's the main stream then
            result = result.copy(relayUrl = result.subRelayUrl, directUrl = result.subDirectUrl, subRelayUrl = "", subDirectUrl = "")
        }
        return FrigateCameraPlan(existing, result.takeIf { it.url.isNotEmpty() }, leftOut)
    }

    /**
     * Imports the offers [chosen] into [cameras]: those already here are brought up to date in place,
     * keeping their name and choices, new ones go at the end, under a name not already taken
     */
    fun apply(chosen: List<FrigateCameraOffer>, cameras: List<Camera>, relay: RtspLogin?, camera: RtspLogin?): Triple<List<Camera>, Int, Int> {
        val list = cameras.toMutableList()
        var added = 0
        var updated = 0
        for (offer in chosen) {
            val plan = plan(offer, list, relay, camera)
            val result = plan.result ?: continue
            if (!plan.changes) continue
            val index = plan.existing?.let { e -> list.indexOfFirst { it.id == e.id } } ?: -1
            if (index >= 0) {
                list[index] = result
                updated++
            } else {
                var name = result.name
                var n = 2
                while (list.any { it.name == name }) name = "${result.name} ${n++}"
                list += result.copy(id = UUID.randomUUID().toString(), name = name)
                added++
            }
        }
        return Triple(list, added, updated)
    }
}
