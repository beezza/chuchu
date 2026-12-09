package com.jossephus.chuchu.service.forward

import java.net.URI
import java.net.URISyntaxException

/**
 * A link that points at the remote machine's own loopback interface, such as a
 * dev server printing `http://localhost:3000`. Opened as-is on the phone it
 * would reach the phone itself, so it is served through an SSH forward instead.
 */
class LocalLinkTarget private constructor(
    private val uri: URI,
    /** Host the SSH server connects to; sshd resolves names on its side. */
    val dialHost: String,
    /** Remote port, from the URL or the scheme default. */
    val port: Int,
    /** Host to put in the URL the phone browser opens. */
    private val browserHost: String,
) {
    /** The URL to open once the forward listens on [localPort] on the phone. */
    fun urlForLocalPort(localPort: Int): String = buildString {
        append(uri.scheme).append("://")
        uri.rawUserInfo?.let { append(it).append('@') }
        append(browserHost).append(':').append(localPort)
        append(uri.rawPath.orEmpty())
        uri.rawQuery?.let { append('?').append(it) }
        uri.rawFragment?.let { append('#').append(it) }
    }

    /** "localhost:3000" style label for dialogs and errors. */
    val label: String
        get() = "${uri.host}:$port"

    companion object {
        fun parse(url: String): LocalLinkTarget? {
            val uri =
                try {
                    URI(url)
                } catch (_: URISyntaxException) {
                    return null
                }
            val scheme = uri.scheme?.lowercase() ?: return null
            val defaultPort =
                when (scheme) {
                    "http" -> 80
                    "https" -> 443
                    else -> return null
                }
            val host = uri.host?.lowercase() ?: return null
            val port = if (uri.port in 1..65535) uri.port else defaultPort
            return when {
                host == "localhost" || host.endsWith(".localhost") ->
                    LocalLinkTarget(uri, "localhost", port, uri.host)
                host == "[::1]" -> LocalLinkTarget(uri, "::1", port, uri.host)
                isIpv4Loopback(host) -> LocalLinkTarget(uri, host, port, uri.host)
                // Servers bound to every interface print the wildcard address.
                // Browsers refuse to navigate to it, so the phone opens
                // localhost while the server is dialed over IPv4 loopback.
                host == "0.0.0.0" -> LocalLinkTarget(uri, "127.0.0.1", port, "localhost")
                host == "[::]" -> LocalLinkTarget(uri, "localhost", port, "localhost")
                else -> null
            }
        }

        private fun isIpv4Loopback(host: String): Boolean {
            val parts = host.split('.')
            if (parts.size != 4 || parts[0] != "127") return false
            return parts.all { part -> part.toIntOrNull()?.let { it in 0..255 } == true }
        }
    }
}
