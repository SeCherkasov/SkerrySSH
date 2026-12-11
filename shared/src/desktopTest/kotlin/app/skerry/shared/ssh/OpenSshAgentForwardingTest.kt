package app.skerry.shared.ssh

import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import net.schmizz.sshj.common.Buffer
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import app.skerry.shared.host.Host
import app.skerry.shared.host.VaultHostStore
import app.skerry.shared.vault.Credential
import app.skerry.shared.vault.CredentialSecret
import app.skerry.shared.vault.CredentialStore
import app.skerry.shared.vault.FileSecurityLog
import app.skerry.shared.vault.FileVault
import app.skerry.shared.vault.IonspinVaultCrypto
import app.skerry.shared.vault.SecurityEventType
import app.skerry.shared.vault.initializeVaultCrypto
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem

/** Opt-in real OpenSSH proof: SKERRY_OPENSSH_TESTS=1; sshd, ssh-keygen, ssh-add and git must be installed. */
class OpenSshAgentForwardingTest {
    @Test fun remoteSshAddAndGitCloneUseForwardedSignerAndDisabledSessionsHaveNoAgent() = runBlocking {
        assumeTrue(System.getenv("SKERRY_OPENSSH_TESTS") == "1", "Real OpenSSH fixture is opt-in")
        initializeVaultCrypto()
        ensureCryptoProvider()
        val fixture = Fixture(Files.createTempDirectory("skerry-agent-"))
        try {
            fixture.start()
            verifyListedKeysAndClone(fixture)
            verifyInteractiveSession(fixture)
            verifyDisabledSession(fixture)
        } finally { fixture.close() }
    }

    private suspend fun verifyListedKeysAndClone(fixture: Fixture) {
        val connection = fixture.transport.connect(fixture.target, fixture.auth)
        try {
            val listed = connection.exec("ssh-add -L")
            assertEquals(0, listed.exitCode, listed.stderr)
            assertEquals(1, listed.stdout.trim().lines().size)
            assertEquals(fixture.publicText.split(' ').take(2), listed.stdout.trim().split(' ').take(2))
            val fingerprints = connection.exec("ssh-add -l")
            assertEquals(0, fingerprints.exitCode, fingerprints.stderr)
            assertEquals(1, fingerprints.stdout.trim().lines().size)
            val directory = fixture.directory
            command(directory, "git", "init", "--bare", directory.resolve("source.git").toString())
            val remoteSsh = "ssh -F /dev/null -p ${fixture.target.port} -o BatchMode=yes -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o IdentityFile=none"
            val clone = connection.exec("env -i PATH=/usr/bin:/bin HOME='$directory' SSH_AUTH_SOCK=\"\$SSH_AUTH_SOCK\" GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_SYSTEM=/dev/null GIT_SSH_COMMAND='$remoteSsh' git clone '${fixture.target.username}@127.0.0.1:${directory.resolve("source.git")}' '${directory.resolve("clone")}'")
            assertEquals(0, clone.exitCode, clone.stderr)
            assertTrue(fixture.audit.recent().any { it.type == SecurityEventType.AgentSignature && it.detail == "forwarded" },
                "git did not issue an audited vault signature")
            assertEquals(1, fixture.confirmations)
        } finally { connection.disconnect() }
    }

    private suspend fun verifyInteractiveSession(fixture: Fixture) {
        val interactive = fixture.transport.connect(fixture.target.copy(shellCommand = listOf("ssh-add", "-l")), fixture.auth)
        try {
            val shell = interactive.openShell()
            try {
                val output = withTimeout(15_000) { shell.output.toList().fold(byteArrayOf()) { a, b -> a + b }.decodeToString() }
                assertTrue(output.contains("SHA256:"), "PTY session did not receive agent access: $output")
            } finally { shell.close() }
        } finally { interactive.disconnect() }
    }

    private suspend fun verifyDisabledSession(fixture: Fixture) {
        val disabled = fixture.transport.connect(fixture.target.copy(agentHostId = null), fixture.auth)
        try {
            val result = disabled.exec("test -z \"\$SSH_AUTH_SOCK\"")
            assertEquals(0, result.exitCode, "disabled session exposed an agent")
        } finally { disabled.disconnect() }
    }

    private inner class Fixture(val directory: Path) : AutoCloseable {
        private var daemon: Process? = null
        private val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        private val publicBlob = Buffer.PlainBuffer().putPublicKey(pair.public).compactData
        val publicText = "ssh-rsa " + Base64.getEncoder().encodeToString(publicBlob) + " forwarded-test"
        private val login = directory.resolve("login")
        val target = SshTarget("127.0.0.1", ServerSocket(0).use { it.localPort },
            System.getProperty("user.name"), agentHostId = "fixture")
        lateinit var auth: SshAuth
        lateinit var audit: FileSecurityLog
        lateinit var transport: SshjTransport
        var confirmations = 0

        fun start() {
            val sshd = listOf("/usr/sbin/sshd", "/usr/bin/sshd").firstOrNull { Files.isExecutable(Path.of(it)) }
            assumeTrue(sshd != null, "sshd is unavailable")
            command(directory, "ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", login.toString())
            val hostKey = directory.resolve("host")
            command(directory, "ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", hostKey.toString())
            val authorized = directory.resolve("authorized_keys")
            Files.writeString(authorized, Files.readString(Path.of("$login.pub")) + publicText + "\n")
            val config = writeDaemonConfig(hostKey, authorized)
            val log = directory.resolve("sshd.log")
            daemon = isolatedProcess(directory, sshd!!, "-D", "-e", "-f", config.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start()
            awaitDaemon(log)
            configureVault()
            auth = SshAuth.PublicKey(Files.readString(login))
        }

        private fun writeDaemonConfig(hostKey: Path, authorized: Path): Path {
            val config = directory.resolve("sshd_config")
            Files.writeString(config, """
                ListenAddress 127.0.0.1
                Port ${target.port}
                HostKey $hostKey
                PidFile ${directory.resolve("pid")}
                AuthorizedKeysFile $authorized
                StrictModes no
                UsePAM no
                PasswordAuthentication no
                KbdInteractiveAuthentication no
                PubkeyAuthentication yes
                AllowAgentForwarding yes
                AllowTcpForwarding yes
                PermitUserRC no
                LogLevel ERROR
            """.trimIndent() + "\n")
            return config
        }

        private fun awaitDaemon(log: Path) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            var ready = false
            while (System.nanoTime() < deadline && daemon?.isAlive == true) {
                ready = runCatching { Socket("127.0.0.1", target.port).use { true } }.getOrDefault(false)
                if (ready) break
                Thread.sleep(25)
            }
            assertTrue(ready, "sshd failed: ${Files.readString(log)}")
        }

        private fun configureVault() {
            val fs = FakeFileSystem()
            val crypto = IonspinVaultCrypto()
            val vault = FileVault("/vault".toPath(), crypto, "fixture", fs, now = { "now" })
            vault.createWithDataKey(crypto.newDataKey())
            VaultHostStore(vault).put(Host("fixture", "fixture", target.host, target.port, target.username,
                agentForwarding = true, agentKeyIds = listOf("forwarded")))
            val pemBody = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(pair.private.encoded)
            CredentialStore(vault).put(Credential("forwarded", "forwarded-test",
                CredentialSecret.PrivateKey("-----BEGIN PRIVATE KEY-----\n$pemBody\n-----END PRIVATE KEY-----\n")))
            CredentialStore(vault).put(Credential("denied", "denied-login-key",
                CredentialSecret.PrivateKey(Files.readString(login))))
            audit = FileSecurityLog("/events".toPath(), fs) { "now" }
            val factory = vaultAgentFactory(vault, audit) { _, _ -> confirmations++; AgentDecision.Session }
            transport = SshjTransport(HostKeyVerifier { null }, agentFactory = factory)
        }

        override fun close() {
            daemon?.destroy()
            daemon?.waitFor(5, TimeUnit.SECONDS)
            if (daemon?.isAlive == true) daemon?.destroyForcibly()
            directory.toFile().deleteRecursively()
        }
    }

    private fun isolatedProcess(directory: Path, vararg arguments: String): ProcessBuilder =
        ProcessBuilder(*arguments).directory(directory.toFile()).apply {
            environment().clear()
            environment().putAll(mapOf("PATH" to "/usr/bin:/bin", "HOME" to directory.toString(),
                "GIT_CONFIG_NOSYSTEM" to "1", "GIT_CONFIG_GLOBAL" to "/dev/null", "GIT_CONFIG_SYSTEM" to "/dev/null"))
        }

    private fun command(directory: Path, vararg arguments: String) {
        val output = directory.resolve("command.log")
        val process = isolatedProcess(directory, *arguments).redirectErrorStream(true)
            .redirectOutput(output.toFile()).start()
        try {
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), "fixture command timed out")
            assertEquals(0, process.exitValue(), Files.readString(output))
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }
}
