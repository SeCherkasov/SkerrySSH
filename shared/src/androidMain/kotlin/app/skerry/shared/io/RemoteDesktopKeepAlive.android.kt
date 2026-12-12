package app.skerry.shared.io

import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants.IPPROTO_TCP
import java.io.UncheckedIOException
import java.net.Socket

// Linux UAPI <linux/tcp.h>. Android exposes setsockoptInt but omits these names.
private const val TCP_KEEPIDLE = 4
private const val TCP_KEEPINTVL = 5
private const val TCP_KEEPCNT = 6

internal actual fun Socket.tuneKeepAlive() {
    // Before Q, fromSocket borrows the live descriptor. Keep OS defaults on those releases.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
    try {
        ParcelFileDescriptor.fromSocket(this).use { copy ->
            Os.setsockoptInt(copy.fileDescriptor, IPPROTO_TCP, TCP_KEEPIDLE, KEEP_IDLE_SECONDS)
            Os.setsockoptInt(copy.fileDescriptor, IPPROTO_TCP, TCP_KEEPINTVL, KEEP_INTERVAL_SECONDS)
            Os.setsockoptInt(copy.fileDescriptor, IPPROTO_TCP, TCP_KEEPCNT, KEEP_PROBE_COUNT)
        }
    } catch (_: ErrnoException) {
        // The kernel may disallow per-socket tuning.
    } catch (_: UncheckedIOException) {
        // fromSocket could not duplicate the descriptor.
    }
}
