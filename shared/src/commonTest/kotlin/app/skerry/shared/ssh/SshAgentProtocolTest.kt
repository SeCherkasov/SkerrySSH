package app.skerry.shared.ssh

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class SshAgentProtocolTest {
    private var signs = 0
    private val agent = object : SshAgent {
        override suspend fun identities() = listOf(AgentIdentity(byteArrayOf(1, 2), "key"))
        override suspend fun sign(publicKey: ByteArray, data: ByteArray, flags: Int): AgentSignature? {
            signs++
            assertContentEquals(byteArrayOf(1, 2), publicKey)
            assertContentEquals(byteArrayOf(3), data)
            assertEquals(4, flags)
            return AgentSignature("rsa-sha2-512", byteArrayOf(7))
        }
    }

    @Test fun identitiesAreEncodedAsSshStrings() = runTest {
        assertContentEquals(byteArrayOf(12, 0, 0, 0, 1, 0, 0, 0, 2, 1, 2, 0, 0, 0, 3, 107, 101, 121),
            SshAgentProtocol.respond(byteArrayOf(11), agent))
    }

    @Test fun signReplyContainsAlgorithmAndSignatureBlob() = runTest {
        val response = SshAgentProtocol.respond(byteArrayOf(13, 0, 0, 0, 2, 1, 2, 0, 0, 0, 1, 3, 0, 0, 0, 4), agent)
        assertEquals(14, response[0].toInt())
        assertContentEquals("rsa-sha2-512".encodeToByteArray(), response.copyOfRange(9, 21))
        assertEquals(7, response.last().toInt())
        assertEquals(1, signs)
    }

    @Test fun mutationsExtensionsAndMalformedRequestsFailWithoutSigning() = runTest {
        for (request in listOf(byteArrayOf(), byteArrayOf(17), byteArrayOf(27), byteArrayOf(11, 0),
            byteArrayOf(13, -1, -1, -1, -1), byteArrayOf(13, 0, 0, 0, 0))) {
            assertContentEquals(byteArrayOf(5), SshAgentProtocol.respond(request, agent))
        }
        assertEquals(0, signs)
    }

    @Test fun oversizedFramesAreRejectedBeforeAllocation() {
        for (header in listOf(byteArrayOf(0, 0, 0, 0), byteArrayOf(-1, -1, -1, -1), byteArrayOf(0, 4, 0, 1))) {
            assertEquals(null, SshAgentProtocol.frameLength(header))
        }
        assertEquals(1, SshAgentProtocol.frameLength(byteArrayOf(0, 0, 0, 1)))
    }
}
