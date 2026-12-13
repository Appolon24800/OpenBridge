package org.openbridge.app.engine

/**
 * Notices a watch that is connected over the data layer and never attached its internet proxy, and
 * asks for one bounce of the data-layer link.
 *
 * A healthy watch dials the proxy within four seconds of each Bluetooth link it has with the phone:
 * its system starts `sysproxy` when the companion's link comes up (watch log 00:54:27 and 19:12:54 on
 * 2026-11-29). It stops the proxy when the data-layer socket closes and drops the link half a second
 * later. If a proxy session was still open at that moment, the proxy is still being torn down when the
 * link returns, and the watch marks it "already running, set connected" without a socket. It then never
 * dials again until its proxy has fully stopped and a new link comes up. That is what an app update
 * of OpenBridge does: the process dies with its proxy session open, the service returns within two
 * seconds and the link with it (19:21:28 to 19:21:32; no proxy session for the next three hours).
 *
 * The cure is a link the watch sees as new while no proxy session exists: the data-layer session ends,
 * the watch stops its idle proxy at once and drops the link, and the next link starts the proxy. The
 * watchdog asks for that once the data-layer session and the proxy listener have both been up for
 * [graceMillis] with no proxy session accepted since the session came up. It asks at most
 * [maxBounces] times in a row, so a watch that never dials for its own reasons is left alone. A proxy
 * session gives the bounces back: the stuck state can come again with any later link, and the
 * companion service runs for days. Until 2026-12-13 the two bounces were for the whole run of the
 * service, so after the second stuck link of a run the watch stayed without internet.
 *
 * No Android classes; the companion service feeds it the session state and the proxy status.
 */
class ProxyWatchdog(
    private val graceMillis: Long = DEFAULT_GRACE_MILLIS,
    private val maxBounces: Int = DEFAULT_MAX_BOUNCES,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** When the data-layer session came up, or null while it is not up. */
    private var sessionUpAt: Long? = null

    /** When the proxy listener started to listen, or null while it does not. */
    private var listeningAt: Long? = null

    /** A proxy session was accepted since the session came up: the watch manages its own proxy. */
    private var proxyAttached = false

    private var bounces = 0

    /** The data-layer session became `Connected`. */
    fun sessionUp() {
        if (sessionUpAt != null) return
        sessionUpAt = clock()
        proxyAttached = false
    }

    /** The data-layer session is no longer up (connecting, reconnecting, idle or failed). */
    fun sessionDown() {
        sessionUpAt = null
    }

    /** The proxy listener is listening. */
    fun listening() {
        if (listeningAt == null) listeningAt = clock()
    }

    /** The proxy listener stopped or failed. */
    fun notListening() {
        listeningAt = null
    }

    /** The relay accepted a proxy session from the watch. */
    fun proxySession() {
        proxyAttached = true
        bounces = 0
    }

    /** When a bounce becomes due, in ms, or null when none is pending. */
    fun deadline(): Long? {
        val session = sessionUpAt ?: return null
        val listening = listeningAt ?: return null
        if (proxyAttached || bounces >= maxBounces) return null
        return maxOf(session, listening) + graceMillis
    }

    /** True when a bounce is due now. Each call that returns true uses one of [maxBounces]. */
    fun takeBounce(): Boolean {
        val due = deadline() ?: return false
        if (clock() < due) return false
        bounces++
        return true
    }

    /** True when the watch is connected, the listener listens, and the watchdog has no bounce left. */
    fun gaveUp(): Boolean = deadline() == null && bounces >= maxBounces && !proxyAttached && sessionUpAt != null && listeningAt != null

    companion object {
        /** The watch took up to four seconds (service record lookup included); twenty leaves room. */
        const val DEFAULT_GRACE_MILLIS = 20_000L

        const val DEFAULT_MAX_BOUNCES = 2
    }
}
