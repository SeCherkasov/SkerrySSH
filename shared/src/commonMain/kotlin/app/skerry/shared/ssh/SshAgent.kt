package app.skerry.shared.ssh

import kotlin.coroutines.cancellation.CancellationException

/** Session-scoped, allowlisted signing authority. It never exports private keys. */
interface SshAgent {
    suspend fun identities(): List<AgentIdentity>
    suspend fun sign(publicKey: ByteArray, data: ByteArray, flags: Int): AgentSignature?
}

class AgentIdentity(val publicKey: ByteArray, val comment: String)
class AgentSignature(val algorithm: String, val signature: ByteArray)

/** Read-only OpenSSH agent protocol. Mutation and extension requests always fail closed. */
object SshAgentProtocol {
    const val MAX_FRAME_BYTES: Int = 256 * 1024
    private const val MAX_IDENTITIES = 128
    private val failure get() = byteArrayOf(5)

    /** Validate the unsigned length before a stream consumer allocates its body. */
    fun frameLength(header: ByteArray): Int? {
        if (header.size != 4) return null
        val size = header.fold(0L) { value, byte -> (value shl 8) or (byte.toLong() and 255) }
        return size.takeIf { it in 1..MAX_FRAME_BYTES.toLong() }?.toInt()
    }

    fun frame(payload: ByteArray): ByteArray {
        require(payload.size in 1..MAX_FRAME_BYTES)
        return uint32(payload.size) + payload
    }

    suspend fun respond(request: ByteArray, agent: SshAgent): ByteArray {
        if (request.size !in 1..MAX_FRAME_BYTES) return failure
        return try {
            val reader = Reader(request)
            when (reader.byte()) {
                11 -> {
                    reader.end()
                    val identities = agent.identities()
                    require(identities.size <= MAX_IDENTITIES)
                    val parts = identities.map { string(it.publicKey) + string(it.comment.encodeToByteArray()) }
                    require(parts.sumOf { it.size.toLong() } + 5 <= MAX_FRAME_BYTES)
                    byteArrayOf(12) + uint32(parts.size) + parts.fold(byteArrayOf()) { bytes, part -> bytes + part }
                }
                13 -> {
                    val key = reader.string()
                    val data = reader.string()
                    val flags = reader.uint32()
                    reader.end()
                    require(flags in setOf(0, 2, 4))
                    val result = agent.sign(key, data, flags) ?: return failure
                    val blob = string(result.algorithm.encodeToByteArray()) + string(result.signature)
                    require(blob.size + 5 <= MAX_FRAME_BYTES)
                    byteArrayOf(14) + string(blob)
                }
                else -> failure
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failure
        }
    }

    private fun uint32(value: Int) = byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(),
        (value ushr 8).toByte(), value.toByte())

    private fun string(bytes: ByteArray): ByteArray {
        require(bytes.size <= MAX_FRAME_BYTES)
        return uint32(bytes.size) + bytes
    }

    private class Reader(private val bytes: ByteArray) {
        private var offset = 0
        fun byte(): Int { require(offset < bytes.size); return bytes[offset++].toInt() and 255 }
        fun uint32(): Int {
            require(bytes.size - offset >= 4)
            val value = (0 until 4).fold(0L) { v, _ -> (v shl 8) or byte().toLong() }
            require(value <= Int.MAX_VALUE)
            return value.toInt()
        }
        fun string(): ByteArray {
            val size = uint32()
            require(size <= bytes.size - offset)
            return bytes.copyOfRange(offset, offset + size).also { offset += size }
        }
        fun end() { require(offset == bytes.size) }
    }
}
