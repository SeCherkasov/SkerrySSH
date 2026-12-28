package app.skerry.android

import app.skerry.shared.jumpshell.JumpShellRefusedException
import app.skerry.shared.jumpshell.JumpShellTransport
import app.skerry.shared.ssh.SharedConnectionPool
import app.skerry.shared.ssh.SshAuth
import app.skerry.shared.ssh.SshJump
import app.skerry.shared.ssh.SshTarget
import app.skerry.shared.ssh.SshTransport
import java.io.File
import java.nio.file.Files
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidSettingsIoTest {
    private val dir = Files.createTempDirectory("android-settings").toFile()

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun jumpShellRefusesImmediatelyWhileTheOldOptInIsStillOnDisk() = runTest {
        val io = AndroidSettingsIo(backgroundScope, StandardTestDispatcher(testScheduler))
        val flag = File(dir, FLAG_JUMP_VIA_SHELL_OFFERED.name).apply { writeText("true") }
        val setting = AndroidJumpShellPreference(io)
        setting.initialize(FLAG_JUMP_VIA_SHELL_OFFERED.read(dir))
        val pool = SharedConnectionPool(object : SshTransport {
            override suspend fun connect(target: SshTarget, auth: SshAuth) = error("revoked opt-in reached the SSH dial")
        }, backgroundScope)
        val transport = JumpShellTransport(pool, setting::isEnabled)
        val auth = SshAuth.Password("test")
        val jump = SshJump("jump.example", username = "user", auth = auth)
        val target = SshTarget("target.example", username = "user", jump = jump, jumpShell = true)

        setting.set(dir, false)
        assertTrue(FLAG_JUMP_VIA_SHELL_OFFERED.read(dir))
        val refusal = assertFailsWith<JumpShellRefusedException> { transport.connect(target, auth) }
        assertEquals(JumpShellRefusedException.Reason.DISABLED, refusal.reason)
        runCurrent()
        assertEquals("false", flag.readText())
    }

    @Test
    fun startupReadsTheLastQueuedChoiceForTheSameFlag() = runTest {
        val pendingIo = ArrayDeque<Runnable>()
        val newestFirst = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                pendingIo.addLast(block)
            }
        }
        val io = AndroidSettingsIo(backgroundScope, newestFirst)
        val flag = File(dir, FLAG_LOCK_ON_BACKGROUND.name).apply { writeText("true") }

        io.write(flag, "true")
        io.write(flag, "false")
        val startup = async { io.load { AndroidStartupSettings.read(dir) } }
        runCurrent()
        while (pendingIo.isNotEmpty()) {
            pendingIo.removeLast().run()
            runCurrent()
        }

        assertTrue(startup.isCompleted)
        assertFalse(startup.await().lockOnBackground)
        assertEquals("false", flag.readText())
    }

    @Test
    fun cancelledStartupReleasesTheQueueForAReplacementActivity() = runTest {
        val io = AndroidSettingsIo(backgroundScope, StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Unit>()
        val oldStartup = async {
            io.load {
                entered.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
        }
        runCurrent()
        assertTrue(entered.isCompleted)

        io.write(File(dir, FLAG_SECURITY_KEYS.name), "false")
        oldStartup.cancelAndJoin()
        val newStartup = async { io.load { AndroidStartupSettings.read(dir) } }
        runCurrent()

        assertFalse(newStartup.await().securityKeysEnabled)
        assertEquals("false", File(dir, FLAG_SECURITY_KEYS.name).readText())
    }

    @Test
    fun startupSnapshotPreservesPersistedValuesAndSecurityDefaults() {
        File(dir, FLAG_CLIPBOARD_WRITE.name).writeText("true\n")
        File(dir, FLAG_LOCK_ON_BACKGROUND.name).writeText("garbled")
        File(dir, "collapsed_groups").writeText(" first \n\nsecond\nfirst\n")

        val settings = AndroidStartupSettings.read(dir)

        assertTrue(settings.allowServerClipboardWrite)
        assertTrue(settings.lockOnBackground)
        assertFalse(settings.securityKeysEnabled)
        assertFalse(settings.offerSudoPassword)
        assertEquals(setOf("first", "second"), settings.collapsedGroups)
    }
}
