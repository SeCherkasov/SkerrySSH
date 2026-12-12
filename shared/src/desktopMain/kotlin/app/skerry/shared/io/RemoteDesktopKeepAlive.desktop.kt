package app.skerry.shared.io

import java.net.Socket
import jdk.net.ExtendedSocketOptions.TCP_KEEPCOUNT
import jdk.net.ExtendedSocketOptions.TCP_KEEPIDLE
import jdk.net.ExtendedSocketOptions.TCP_KEEPINTERVAL

internal actual fun Socket.tuneKeepAlive() {
    val options = supportedOptions()
    if (TCP_KEEPIDLE in options) setOption(TCP_KEEPIDLE, KEEP_IDLE_SECONDS)
    if (TCP_KEEPINTERVAL in options) setOption(TCP_KEEPINTERVAL, KEEP_INTERVAL_SECONDS)
    if (TCP_KEEPCOUNT in options) setOption(TCP_KEEPCOUNT, KEEP_PROBE_COUNT)
}
