package com.evofactory.homeboard

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * An rtsp:// or rtsps:// address taken apart, as the iPad's `RtspAddress` does: its host and port
 * (554 when not given), its login, and [bare], the address without the login.
 */
data class RtspAddress(
    val secure: Boolean,
    val host: String,
    val port: Int,
    val bare: String,
    val user: String?,
    val password: String?,
) {
    companion object {
        fun parse(text: String): RtspAddress? {
            val trimmed = text.trim()
            val schemeEnd = trimmed.indexOf("://").takeIf { it > 0 } ?: return null
            val scheme = trimmed.substring(0, schemeEnd).lowercase()
            if (scheme != "rtsp" && scheme != "rtsps") return null
            var rest = trimmed.substring(schemeEnd + 3)
            var user: String? = null
            var password: String? = null
            // The login ends at the last @ before the host's own part, which has no @
            val at = rest.lastIndexOf('@')
            if (at >= 0) {
                val login = rest.substring(0, at)
                rest = rest.substring(at + 1)
                val colon = login.indexOf(':')
                if (colon >= 0) {
                    user = decode(login.substring(0, colon))
                    password = decode(login.substring(colon + 1))
                } else {
                    user = decode(login)
                }
                if (user.isNullOrEmpty()) user = null
            }
            val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' }.let { if (it < 0) rest.length else it }
            val authority = rest.substring(0, authorityEnd)
            val path = rest.substring(authorityEnd)
            var host = authority
            var port = 554
            if (authority.startsWith("[")) {
                val close = authority.indexOf(']').takeIf { it > 0 } ?: return null
                host = authority.substring(1, close)
                val after = authority.substring(close + 1)
                if (after.startsWith(":")) port = after.drop(1).toIntOrNull() ?: return null
            } else {
                val colon = authority.lastIndexOf(':')
                if (colon >= 0) {
                    host = authority.substring(0, colon)
                    port = authority.substring(colon + 1).toIntOrNull() ?: return null
                }
            }
            if (host.isEmpty()) return null
            return RtspAddress(scheme == "rtsps", host, port, "$scheme://$authority$path", user, password)
        }

        private fun decode(text: String): String = runCatching { URLDecoder.decode(text.replace("+", "%2B"), "UTF-8") }.getOrDefault(text)
    }
}

/** A login to put into RTSP addresses */
data class RtspLogin(val user: String, val password: String) {
    val isEmpty: Boolean get() = user.isEmpty() && password.isEmpty()

    /** The address with this login in it, in place of any it had */
    fun applyTo(address: String): String {
        val schemeEnd = address.indexOf("://").takeIf { it >= 0 } ?: return address
        var rest = address.substring(schemeEnd + 3)
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' }.let { if (it < 0) rest.length else it }
        val at = rest.substring(0, authorityEnd).lastIndexOf('@')
        if (at >= 0) rest = rest.substring(at + 1)
        val login = encode(user) + if (password.isEmpty()) "" else ":" + encode(password)
        return address.substring(0, schemeEnd + 3) + login + "@" + rest
    }

    private fun encode(text: String): String =
        URLEncoder.encode(text, "UTF-8").replace("+", "%20")
            // Allowed as they are in a login (RFC 3986 sub-delims and unreserved)
            .replace("%21", "!").replace("%24", "$").replace("%26", "&").replace("%27", "'")
            .replace("%28", "(").replace("%29", ")").replace("%2A", "*").replace("%2B", "+")
            .replace("%2C", ",").replace("%3B", ";").replace("%3D", "=").replace("%7E", "~")
}

/** Two RTSP addresses are the same stream when their scheme, host, port and path match, whatever their login */
fun rtspKey(address: String): String? {
    val a = RtspAddress.parse(address) ?: return null
    val rest = a.bare.substringAfter("://")
    val pathStart = rest.indexOfFirst { it == '/' || it == '?' }
    val path = if (pathStart < 0) "" else rest.substring(pathStart)
    return "${if (a.secure) "rtsps" else "rtsp"}://${a.host.lowercase()}:${a.port}$path"
}
