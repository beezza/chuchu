package com.jossephus.chuchu.service.forward

/**
 * Keeps at most one [LocalPortForward] per (SSH endpoint, remote host, remote
 * port), so tapping the same link again reuses the running forward.
 */
class LinkForwardManager {
    data class Key(val endpoint: String, val remoteHost: String, val remotePort: Int)

    private val forwards = HashMap<Key, LocalPortForward>()

    /** Bumped by every stop, so a forward still connecting while its tab closed is discarded. */
    private var stopGeneration = 0L

    /**
     * Returns a live forward for [target] on [endpoint], starting one when
     * needed. Blocks on network I/O: call it off the main thread. [connect]
     * builds an authenticated transport to the endpoint; it runs here and again
     * on the pump thread when the SSH connection has to be rebuilt.
     *
     * The lock is never held while connecting, because stops come from the
     * main thread when a tab closes.
     */
    fun ensure(
        endpoint: String,
        target: LocalLinkTarget,
        connect: () -> ForwardTransport,
    ): LocalPortForward {
        val key = Key(endpoint, target.dialHost, target.port)
        val generation =
            synchronized(forwards) {
                val existing = forwards[key]
                if (existing != null) {
                    if (existing.isAlive) return existing
                    forwards.remove(key)
                    existing.close()
                }
                stopGeneration
            }
        // Same port on the phone keeps the URL, redirects and dev-server host
        // checks unchanged. Ports below 1024 need root on Android.
        val created =
            LocalPortForward(
                remoteHost = target.dialHost,
                remotePort = target.port,
                preferredLocalPort = if (target.port >= 1024) target.port else 0,
                connectTransport = connect,
                threadName = "port-forward-${target.port}",
            )
        val winner =
            synchronized(forwards) {
                when {
                    stopGeneration != generation -> null
                    forwards[key]?.isAlive == true -> forwards.getValue(key)
                    else -> created.also { forwards[key] = it }
                }
            }
        if (winner !== created) created.close()
        return winner ?: throw IllegalStateException("Connection closed while forwarding")
    }

    /** Stops the forwards of [endpoint], e.g. when its last tab closed. */
    fun stopEndpoint(endpoint: String) {
        val stopped =
            synchronized(forwards) {
                stopGeneration += 1
                val keys = forwards.keys.filter { it.endpoint == endpoint }
                keys.mapNotNull { forwards.remove(it) }
            }
        stopped.forEach { it.close() }
    }

    fun stopAll() {
        val stopped =
            synchronized(forwards) {
                stopGeneration += 1
                forwards.values.toList().also { forwards.clear() }
            }
        stopped.forEach { it.close() }
    }
}
