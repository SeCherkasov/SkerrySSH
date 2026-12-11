package app.skerry.shared.ssh

import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class SshAgentForwardingTest {
    @Test fun fragmentedFramesAndMultipleRequestsRemainSeparate() {
        val input = object : ByteArrayInputStream(byteArrayOf(0, 0, 0, 1, 11, 0, 0, 0, 1, 17)) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int = super.read(bytes, offset, minOf(1, length))
        }
        assertContentEquals(byteArrayOf(11), readAgentFrame(input))
        assertContentEquals(byteArrayOf(17), readAgentFrame(input))
        assertNull(readAgentFrame(input))
    }

    @Test fun partialAndOversizedFramesFailClosed() {
        assertFailsWith<EOFException> { readAgentFrame(ByteArrayInputStream(byteArrayOf(0, 0))) }
        assertFailsWith<EOFException> { readAgentFrame(ByteArrayInputStream(byteArrayOf(0, 0, 0, 2, 11))) }
        assertFailsWith<IOException> { readAgentFrame(ByteArrayInputStream(byteArrayOf(-1, -1, -1, -1))) }
    }
}
