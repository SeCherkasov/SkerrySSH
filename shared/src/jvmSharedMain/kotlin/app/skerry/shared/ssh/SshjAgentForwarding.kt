package app.skerry.shared.ssh

import java.io.EOFException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.SSHPacket
import net.schmizz.sshj.connection.Connection
import net.schmizz.sshj.connection.channel.OpenFailException
import net.schmizz.sshj.connection.channel.direct.SessionChannel
import net.schmizz.sshj.connection.channel.forwarded.AbstractForwardedChannel
import net.schmizz.sshj.connection.channel.forwarded.AbstractForwardedChannelOpener

/** Owns all forwarded-agent work and channels for exactly one authenticated target connection. */
internal class SshjAgentForwarding(private val connection: Connection, private val agent: SshAgent) :
    AbstractForwardedChannelOpener("auth-agent@openssh.com", connection) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val channels = ConcurrentHashMap.newKeySet<AgentChannel>()
    private val active = AtomicBoolean(true)

    init { connection.attach(this) }

    override fun handleOpen(packet: SSHPacket) {
        val recipient = packet.readUInt32AsInt()
        val window = packet.readUInt32()
        val maxPacket = packet.readUInt32()
        synchronized(channels) {
            if (!active.get() || channels.size >= MAX_CHANNELS || packet.available() != 0) {
                connection.sendOpenFailure(recipient, OpenFailException.Reason.ADMINISTRATIVELY_PROHIBITED,
                    "Agent channel unavailable")
                return
            }
            val channel = AgentChannel(connection, recipient, window, maxPacket)
            channels.add(channel)
            channel.confirm()
            scope.launch {
                try {
                    withTimeout(CHANNEL_TIMEOUT_MILLIS) {
                        while (true) {
                            val request = runInterruptible { readAgentFrame(channel.inputStream) } ?: break
                            val response = SshAgentProtocol.respond(request, agent)
                            runInterruptible {
                                channel.outputStream.write(SshAgentProtocol.frame(response))
                                channel.outputStream.flush()
                            }
                        }
                    }
                } catch (_: java.io.IOException) {
                    // Malformed/truncated peer traffic closes only its own channel.
                } finally {
                    runCatching { channel.close() }
                    channels.remove(channel)
                }
            }
        }
    }

    fun close() {
        active.set(false)
        connection.forget(this)
        scope.cancel()
        // The owning SSHClient disconnect closes every channel. Closing them synchronously here
        // could wait for peer acknowledgement ahead of the connection's bounded shutdown.
    }

    private class AgentChannel(connection: Connection, recipient: Int, window: Long, packet: Long) :
        AbstractForwardedChannel(connection, "auth-agent@openssh.com", recipient, window, packet, "", 0)

    private companion object {
        const val MAX_CHANNELS = 8
        const val CHANNEL_TIMEOUT_MILLIS = 120_000L
    }
}

/** No agent body is allocated until its unsigned length has passed the common bound. */
internal fun readAgentFrame(input: InputStream): ByteArray? {
    val first = input.read()
    if (first < 0) return null
    val header = ByteArray(4)
    header[0] = first.toByte()
    input.readFully(header, 1, 3)
    val length = SshAgentProtocol.frameLength(header) ?: throw java.io.IOException("Invalid agent frame")
    return ByteArray(length).also { input.readFully(it, 0, it.size) }
}

private fun InputStream.readFully(bytes: ByteArray, offset: Int, length: Int) {
    var done = 0
    while (done < length) {
        val count = read(bytes, offset + done, length - done)
        if (count < 0) throw EOFException("Truncated agent frame")
        done += count
    }
}

/** sshj has no public agent request API; expose its protected channel request through a subtype. */
internal class AgentSessionChannel(connection: Connection) : SessionChannel(connection) {
    fun requestAgent() {
        sendChannelRequest("auth-agent-req@openssh.com", false, Buffer.PlainBuffer())
    }
}
