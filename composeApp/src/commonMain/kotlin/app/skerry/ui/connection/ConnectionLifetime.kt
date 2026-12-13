package app.skerry.ui.connection

import app.skerry.shared.sftp.SftpClient
import app.skerry.shared.ssh.DynamicForwardSpec
import app.skerry.shared.ssh.LocalForwardSpec
import app.skerry.shared.ssh.PortForward
import app.skerry.shared.ssh.RemoteForwardSpec
import app.skerry.shared.ssh.ShellChannel
import app.skerry.shared.ssh.SshConnection
import app.skerry.shared.terminal.TerminalSession
import app.skerry.ui.files.TransferCoordinator
import app.skerry.ui.forward.PortForwardController
import app.skerry.ui.metrics.HostMetricsController
import app.skerry.ui.terminal.ThroughputController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Owns one setup attempt, then the adopted session. Controller accesses are under its state lock. */
internal class ConnectionLifetime(private val cleanupScope: CoroutineScope) {
    var connection: SshConnection? = null
    var channel: ShellChannel? = null
    var sessionScope: CoroutineScope? = null
    var attached: TerminalSession? = null
    var portForwards: PortForwardController? = null
    var sftp: SftpClient? = null
    var transfers: TransferCoordinator? = null
    var metrics: HostMetricsController? = null
    var throughput: ThroughputController? = null
    var ping: PingController? = null
    private val lock = Any()
    private var released = false
    private val forwards = mutableSetOf<PortForward>()

    /** Called once by the setup owner or by the controller after adoption, never both. */
    fun release() {
        val ownedForwards = synchronized(lock) {
            if (released) return
            released = true
            forwards.toList().also { forwards.clear() }
        }
        stopServices()
        cleanup {
            ownedForwards.forEach { runCatching { it.close() } }
        }
        sessionScope?.cancel()
        closeSftp(sftp, transfers)
        connection?.let { conn -> cleanup { runCatching { conn.disconnect() } } }
        attached?.let { external -> cleanup { runCatching { external.close() } } }
    }

    // Enter the protected close even if the parent is already cancelling, while keeping
    // the job attached so shutdown can await the transport and any pending editor writes.
    fun cleanup(block: suspend () -> Unit) {
        cleanupScope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) { block() }
        }
    }

    private fun stopServices() {
        portForwards?.stop()
        portForwards?.closeAll()
        metrics?.stop()
        throughput?.stop()
        ping?.stop()
    }

    fun closeSftp(client: SftpClient?, coordinator: TransferCoordinator? = null) {
        if (client == null) return
        coordinator?.releaseQueued()
        cleanup {
            runCatching { coordinator?.awaitEditorWrites() }
            runCatching { client.close() }
        }
    }

    /** A cached controller may outlive its tab: reject work and close late forwarding handles. */
    fun forwardingConnection(): SshConnection {
        val conn = connection ?: error("No active connection for port forwarding")
        return object : SshConnection by conn {
            override suspend fun forwardLocal(spec: LocalForwardSpec): PortForward =
                openForward { conn.forwardLocal(spec) }
            override suspend fun forwardRemote(spec: RemoteForwardSpec): PortForward =
                openForward { conn.forwardRemote(spec) }
            override suspend fun forwardDynamic(spec: DynamicForwardSpec): PortForward =
                openForward { conn.forwardDynamic(spec) }
        }
    }

    private suspend fun openForward(open: suspend () -> PortForward): PortForward {
        check(synchronized(lock) { !released }) { "Session ended during port forwarding setup" }
        val handle = ownedForward(open())
        val accepted = synchronized(lock) {
            if (released) false else { forwards += handle; true }
        }
        if (accepted) return handle
        cleanup { runCatching { handle.close() } }
        error("Session ended during port forwarding setup")
    }

    private fun ownedForward(handle: PortForward): PortForward {
        var closed = false
        return object : PortForward by handle {
            override suspend fun close() {
                synchronized(lock) {
                    if (closed) return
                    closed = true
                    forwards.remove(this)
                }
                withContext(NonCancellable) { handle.close() }
            }
        }
    }
}
