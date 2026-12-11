package app.skerry.shared.ssh

import app.skerry.shared.container.shellCommandLine
import app.skerry.shared.sftp.SftpClient
import app.skerry.shared.sftp.SshjSftpClient
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.ConnectionException
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.connection.channel.forwarded.RemotePortForwarder
import net.schmizz.sshj.transport.TransportException

/**
 * Live sshj connection: exec/shell/SFTP/forwards over one authenticated client. [upstream] holds
 * the ProxyJump hop clients this connection is tunneled through (entry point first, empty for a
 * direct connection); they only live to carry [client]'s traffic and are closed with it.
 */
internal class SshjConnection(
    private val client: SSHClient,
    override val cipher: String?,
    override val serverVersion: String?,
    private val upstream: List<SSHClient> = emptyList(),
    private val shellCommand: List<String>? = null,
    private val disconnectTimeoutMillis: Long = DISCONNECT_TIMEOUT_MILLIS,
    agent: SshAgent? = null,
) : SshConnection {

    private val agentForwarding = agent?.let { SshjAgentForwarding(client.connection, it) }

    private fun startSession(): Session = if (agentForwarding == null) client.startSession() else
        AgentSessionChannel(client.connection).apply {
            try { open(); requestAgent() } catch (e: Exception) { runCatching { close() }; throw e }
        }

    override val isConnected: Boolean
        get() = client.isConnected && client.isAuthenticated

    // Test-only view of the transport socket: the TCP_NODELAY wiring (TcpNoDelaySocketFactory
    // installed in dial()) is not observable from the peer, so the test asserts on the socket.
    internal val transportSocket: java.net.Socket? get() = client.socket

    override suspend fun exec(command: String): ExecResult = withContext(Dispatchers.IO) {
        try {
            // Entire exec is under a timeout: otherwise a server process that hangs without closing
            // stdout (`tail -f`, waiting for input) would block readAtMost forever, and cmd.join(timeout)
            // would never be reached. withTimeoutOrNull cancels the inner work and returns null (like
            // measureRoundTrip), without conflating a timeout with external cancellation; reads under
            // runInterruptible are actually interruptible.
            val result = withTimeoutOrNull(EXEC_TIMEOUT_SECONDS * 1000L) {
                startSession().use { session ->
                    val cmd = session.exec(command)
                    // Output is capped: an untrusted/hung server must not be able to exhaust client
                    // memory with a verbose stream. Both streams share the channel window and are
                    // drained together, each to EOF: one left unread fills the window, and the
                    // command then blocks writing to it and never closes the other.
                    val (stdout, stderr) = coroutineScope {
                        val out = async { runInterruptible { cmd.inputStream.readCapped(MAX_EXEC_OUTPUT_BYTES) } }
                        val err = async { runInterruptible { cmd.errorStream.readCapped(MAX_EXEC_OUTPUT_BYTES) } }
                        out.await().decodeToString() to err.await().decodeToString()
                    }
                    runInterruptible { cmd.join(EXEC_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
                    ExecResult(exitCode = cmd.exitStatus, stdout = stdout, stderr = stderr)
                }
            }
            result ?: throw SshConnectionException("Command execution timed out")
        } catch (e: IOException) {
            throw SshConnectionException("Command execution failed", e)
        }
    }

    override suspend fun measureRoundTrip(): Long? = withContext(Dispatchers.IO) {
        if (!client.isConnected) return@withContext null
        val startNanos = System.nanoTime()
        // Timeout is enforced externally via withTimeoutOrNull: on expiry the coroutine is cancelled
        // (interrupting the blocking retrieve via runInterruptible) and a clean null is returned, rather
        // than guessing "reply or timeout" from elapsed time. External cancellation is not swallowed.
        withTimeoutOrNull(PING_TIMEOUT_MILLIS) {
            // sendGlobalRequest is OUTSIDE runInterruptible: the Promise is registered in sshj's state
            // before we enter the interruptible wait for the reply, so interruption never leaves a
            // dangling Promise (worst case, connection teardown on disconnect picks it up).
            val replied = try {
                val promise = client.connection.sendGlobalRequest(KEEPALIVE_REQUEST, true, ByteArray(0))
                // keepalive@openssh.com, wantReply=true: OpenSSH replies SUCCESS (retrieve returns);
                // other servers reply REQUEST_FAILURE (retrieve throws ConnectionException). Both count
                // as a round trip.
                runInterruptible { promise.retrieve() }
                true
            } catch (e: ConnectionException) {
                true // REQUEST_FAILURE is a server reply; the round trip happened
            } catch (e: TransportException) {
                false // transport broke; no round trip
            }
            if (replied) (System.nanoTime() - startNanos) / 1_000_000 else null
        }
    }

    override suspend fun openShell(size: PtySize, term: String): ShellChannel =
        withContext(Dispatchers.IO) {
            try {
                openShellChannel(startSession(), size, term, shellCommand)
            } catch (e: IOException) {
                throw SshConnectionException("Failed to open shell channel", e)
            }
        }

    override suspend fun openSftp(): SftpClient = withContext(Dispatchers.IO) {
        try {
            SshjSftpClient(client.newSFTPClient())
        } catch (e: IOException) {
            throw SshConnectionException("Failed to open SFTP subsystem", e)
        }
    }

    override suspend fun forwardLocal(spec: LocalForwardSpec): PortForward =
        withContext(Dispatchers.IO) {
            // Each accepted connection is tunneled ourselves through a direct-tcpip channel to
            // destHost:destPort — this gives traffic counters and pause (see [SshjLocalForward]);
            // sshj's stock LocalPortForwarder hides the pumping internally.
            SshjLocalForward(client, bindForwardListener(spec.bindHost, spec.bindPort), spec.destHost, spec.destPort)
        }

    override suspend fun forwardRemote(spec: RemoteForwardSpec): PortForward =
        withContext(Dispatchers.IO) {
            try {
                SshjRemoteForward.open(
                    client.remotePortForwarder,
                    RemotePortForwarder.Forward(spec.bindHost, spec.bindPort),
                    spec.destHost,
                    spec.destPort,
                )
            } catch (e: IOException) {
                throw PortForwardException(
                    "Server rejected remote forward ${spec.bindHost}:${spec.bindPort}", e,
                )
            }
        }

    override suspend fun forwardDynamic(spec: DynamicForwardSpec): PortForward =
        withContext(Dispatchers.IO) {
            // Listener as for `-L`; each accepted connection then speaks the SOCKS5 protocol.
            SshjDynamicForward(client, bindForwardListener(spec.bindHost, spec.bindPort))
        }

    override suspend fun disconnect() {
        // NonCancellable: a caller cancelled mid-teardown must not leave the jump hops connected;
        // every step is bounded, so this cannot outlive the caller by more than those bounds.
        withContext(Dispatchers.IO + NonCancellable) {
            agentForwarding?.close()
            shutDown(client)
            // ProxyJump hops die with the session: closing the target client only closes its
            // direct-tcpip channel — each hop's own transport must be shut down too. Reverse
            // (innermost-first) order, same hang guard per hop. A tunnelled target has no socket of
            // its own, so a stuck write on it is ended here, when the hop carrying it goes down.
            upstream.asReversed().forEach { shutDown(it) }
        }
    }

    /**
     * Graceful disconnect of [target], bounded by [disconnectTimeoutMillis]. Writing
     * SSH_MSG_DISCONNECT to a dead peer (full TCP buffer) blocks in a socket write that answers
     * neither an interrupt nor a coroutine timeout, and this runs on tab close. So the write gets a
     * thread of its own, and when the bound passes the socket is closed under it — which is what
     * ends that write. `close()` would not do: sshj's `close()` is `disconnect()` again.
     */
    private suspend fun shutDown(target: SSHClient) {
        val graceful = thread(isDaemon = true, name = "skerry-ssh-disconnect") {
            runCatching { target.disconnect() }
        }
        runInterruptible { graceful.join(disconnectTimeoutMillis) }
        if (graceful.isAlive) runCatching { target.socket?.close() }
    }

    /**
     * Reads the stream to EOF, keeping the first [limit] bytes. Everything past the limit is read and
     * discarded rather than left unread: unread bytes hold the channel window shut (see [exec]).
     */
    private fun InputStream.readCapped(limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (true) {
            val n = read(chunk)
            if (n < 0) break
            val keep = minOf(n, limit - out.size())
            if (keep > 0) out.write(chunk, 0, keep)
        }
        return out.toByteArray()
    }

    private companion object {
        const val EXEC_TIMEOUT_SECONDS = 30L
        const val KEEPALIVE_REQUEST = "keepalive@openssh.com"
        const val PING_TIMEOUT_MILLIS = 5_000L
        const val DISCONNECT_TIMEOUT_MILLIS = 5_000L
        const val MAX_EXEC_OUTPUT_BYTES = 1 * 1024 * 1024 // 1 MiB per stdout and per stderr
    }
}

/**
 * Bind a local listener for forwards (`-L`, `-D`): bound ourselves so the actual port can be read
 * when bindPort=0, and "port in use" is caught as [PortForwardException] before the accept loop
 * starts. The socket is closed on a failed bind — its fd would otherwise linger until GC.
 *
 * The socket keeps whatever bind exclusivity the platform gives it. `SO_REUSEADDR` used to be set
 * here for the TIME_WAIT case, where on Unix the JDK sets it for a `ServerSocket` anyway — but on
 * Windows asking for it drops `SO_EXCLUSIVEADDRUSE`, and any other local process, elevated or not,
 * can then bind the same `127.0.0.1:port` and receive the connections meant for the tunnel: the
 * database credentials on a `-L`, or the choice of destination on a hijacked SOCKS5 `-D` (#311).
 */
internal fun bindForwardListener(
    bindHost: String,
    bindPort: Int,
    newSocket: () -> ServerSocket = ::ServerSocket,
): ServerSocket {
    var socket: ServerSocket? = null
    return try {
        newSocket().apply {
            socket = this
            bind(InetSocketAddress(bindHost, bindPort))
        }
    } catch (e: IOException) {
        runCatching { socket?.close() }
        throw PortForwardException("Failed to bind local port $bindHost:$bindPort", e)
    }
}

/**
 * Open the interactive channel on an already-open [session]: the account's login shell, or —
 * with [command] — that argv run on the same PTY (container exec; quoted with
 * [shellCommandLine], the server hands it to the login shell). On a failed PTY/shell request the
 * channel is closed before rethrowing — abandoned open channels accumulate on the connection until
 * disconnect.
 */
internal fun openShellChannel(
    session: Session,
    size: PtySize,
    term: String,
    command: List<String>? = null,
): SshjShellChannel =
    try {
        session.allocatePTY(term, size.cols, size.rows, size.widthPx, size.heightPx, emptyMap())
        val line = command?.takeIf { it.isNotEmpty() }?.let(::shellCommandLine)
        SshjShellChannel(session, if (line == null) session.startShell() else session.exec(line))
    } catch (e: Exception) {
        runCatching { session.close() }
        throw e
    }
