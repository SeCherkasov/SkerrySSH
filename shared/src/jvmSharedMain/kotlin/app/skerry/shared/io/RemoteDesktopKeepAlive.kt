package app.skerry.shared.io

import java.io.IOException
import java.net.Socket

/**
 * A still or hidden desktop may send no frames indefinitely. Probe the TCP peer instead.
 * On a quiet connection with no outstanding writes the target is 60 + 3 × 10 ≈ 90 seconds
 * from the last response. OS scheduling, sleep and TCP retransmission can extend this.
 * A proxy that still acknowledges TCP is indistinguishable from a healthy peer here.
 */
internal fun Socket.enableRemoteDesktopKeepAlive() {
    try {
        keepAlive = true
        tuneKeepAlive()
    } catch (_: IOException) {
        // Optional socket tuning must not prevent a connection on a restricted network stack.
    } catch (_: UnsupportedOperationException) {
        // Keep the system defaults when the socket provider cannot tune individual probes.
    }
}

internal const val KEEP_IDLE_SECONDS = 60
internal const val KEEP_INTERVAL_SECONDS = 10
internal const val KEEP_PROBE_COUNT = 3

internal expect fun Socket.tuneKeepAlive()
