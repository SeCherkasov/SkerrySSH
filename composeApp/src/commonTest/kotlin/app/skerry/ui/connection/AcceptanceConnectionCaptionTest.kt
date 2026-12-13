package app.skerry.ui.connection

import app.skerry.shared.host.Host
import app.skerry.shared.ssh.ConnectionType
import kotlin.test.Test
import kotlin.test.assertEquals

/** #498: captions used by both prompts and session chrome preserve the endpoint without an empty user. */
class AcceptanceConnectionCaptionTest {
    @Test fun usernameLessNetworkCaptionsOmitSeparator() {
        for (type in listOf(ConnectionType.VNC, ConnectionType.TELNET)) {
            assertEquals("127.0.0.1:18590", profile(type).connectionSubtitle(), type.name)
        }
    }

    @Test fun namedUserAndSanitizationArePreserved() {
        assertEquals("alice@127.0.0.1:18590", profile(ConnectionType.SSH).copy(username = "alice").connectionSubtitle())
        assertEquals("127.0.0.1:18590", profile(ConnectionType.VNC).copy(address = "127.0.0.1\u202E").connectionSubtitle())
    }

    @Test fun localShellCaptionStillNamesTheShell() {
        assertEquals("/bin/bash", profile(ConnectionType.LOCAL).copy(address = "/bin/bash").connectionSubtitle())
        assertEquals("local shell", profile(ConnectionType.LOCAL).copy(address = "").connectionSubtitle())
    }

    private fun profile(type: ConnectionType) = Host("host", "Server", "127.0.0.1", 18590, "", connectionType = type)
}
