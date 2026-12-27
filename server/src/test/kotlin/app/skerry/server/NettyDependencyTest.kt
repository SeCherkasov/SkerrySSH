package app.skerry.server

import io.netty.util.Version
import kotlin.test.Test
import kotlin.test.assertTrue

class NettyDependencyTest {
    @Test
    fun `server loads a handler with the fragmented SNI fix`() {
        // GHSA-c4c3-7fpv-j4q5, checked against the resolved runtime including the Ktor BOM.
        val handler = Version.identify().getValue("netty-handler").artifactVersion()
        val (major, minor, patch) = handler.split('.').take(3).map(String::toInt)
        assertTrue(
            major > 4 || major == 4 && (minor > 2 || minor == 2 && patch >= 17),
            "Expected Netty 4.2.17.Final or newer, found $handler",
        )
    }
}
