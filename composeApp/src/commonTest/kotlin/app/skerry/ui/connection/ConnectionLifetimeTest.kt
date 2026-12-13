@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package app.skerry.ui.connection

import app.skerry.shared.files.SftpFileBrowser
import app.skerry.shared.sftp.SftpClient
import app.skerry.shared.ssh.LocalForwardSpec
import app.skerry.shared.ssh.PortForward
import app.skerry.shared.ssh.SshAuth
import app.skerry.shared.ssh.SshConnection
import app.skerry.ui.files.localFake
import app.skerry.ui.files.remoteFake
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class ConnectionLifetimeTest {
    @Test
    fun `callback closing its session and then failing releases transport once`() = runTest {
        val base = FakeSshConnection(FakeShellChannel())
        var closes = 0
        val connection = object : SshConnection by base {
            override suspend fun disconnect() { closes++; base.disconnect() }
        }
        val (controller, scope) = controllerWith(FakeSshTransport(connection))
        controller.connect(testTarget, SshAuth.Password("pw")) {
            controller.disconnect()
            error("callback failed after close")
        }
        assertEquals(ConnectionUiState.Form, controller.uiState)
        assertEquals(1, closes)
        scope.cancel()
    }

    @Test
    fun `late sftp result is closed instead of returned to replaced session`() = runTest {
        val client = remoteFake()
        var closes = 0
        val tracked = object : SftpClient by client {
            override suspend fun close() { closes++; client.close() }
        }
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val base = FakeSshConnection(FakeShellChannel())
        val connection = object : SshConnection by base {
            override suspend fun openSftp(): SftpClient = withContext(NonCancellable) {
                started.complete(Unit)
                finish.await()
                tracked
            }
        }
        val replacement = FakeSshConnection(FakeShellChannel())
        val (controller, scope) = controllerWith(
            ScriptedTransport(listOf(Result.success(connection), Result.success(replacement))),
        )
        controller.connect(testTarget, SshAuth.Password("pw"))
        val opening = async { assertFailsWith<IllegalStateException> { controller.openSftp() } }
        started.await()
        controller.disconnect()
        controller.connect(testTarget, SshAuth.Password("pw"))
        finish.complete(Unit)
        opening.await()
        assertEquals(1, closes)
        assertIs<ConnectionUiState.Connected>(controller.uiState)
        controller.disconnect()
        scope.cancel()
    }

    @Test
    fun `late transfer setup cannot cache an old channel in replacement session`() = runTest {
        val client = remoteFake()
        var closes = 0
        val tracked = object : SftpClient by client {
            override suspend fun close() { closes++; client.close() }
        }
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val base = FakeSshConnection(FakeShellChannel())
        val connection = object : SshConnection by base {
            override suspend fun openSftp(): SftpClient = withContext(NonCancellable) {
                started.complete(Unit)
                finish.await()
                tracked
            }
        }
        val replacement = FakeSshConnection(FakeShellChannel(), remoteFake())
        val (controller, scope) = controllerWith(
            ScriptedTransport(listOf(Result.success(connection), Result.success(replacement))),
        )
        controller.connect(testTarget, SshAuth.Password("pw"))
        val browser = SftpFileBrowser(localFake(), "local")
        val opening = async {
            assertFailsWith<IllegalStateException> { controller.openTransferCoordinator(browser, "old") }
        }
        started.await()
        controller.disconnect()
        controller.connect(testTarget, SshAuth.Password("pw"))
        finish.complete(Unit)
        opening.await()
        assertEquals(1, closes)
        controller.openTransferCoordinator(browser, "new")
        assertEquals(1, replacement.openSftpCalls)
        controller.disconnect()
        scope.cancel()
    }

    @Test
    fun `forwarding result arriving after disconnect closes once`() = runTest {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var closes = 0
        val handle = object : PortForward {
            override val isActive = true
            override val isPaused = false
            override val boundPort = 1234
            override val bytesUp = 0L
            override val bytesDown = 0L
            override suspend fun pause() = Unit
            override suspend fun resume() = Unit
            override suspend fun close() { closes++ }
        }
        val base = FakeSshConnection(FakeShellChannel())
        val connection = object : SshConnection by base {
            override suspend fun forwardLocal(spec: LocalForwardSpec): PortForward = withContext(NonCancellable) {
                started.complete(Unit)
                finish.await()
                handle
            }
        }
        val (controller, scope) = controllerWith(FakeSshTransport(connection))
        controller.connect(testTarget, SshAuth.Password("pw"))
        controller.openPortForwards().addLocal(1234, "destination", 22)
        started.await()
        controller.disconnect()
        finish.complete(Unit)
        testScheduler.runCurrent()
        controller.disconnect()
        assertEquals(1, closes)
        scope.cancel()
    }

}
