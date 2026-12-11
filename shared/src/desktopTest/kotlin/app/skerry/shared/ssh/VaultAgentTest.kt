package app.skerry.shared.ssh

import app.skerry.shared.host.Host
import app.skerry.shared.host.VaultHostStore
import app.skerry.shared.vault.BouncyCastleSshKeyGenerator
import app.skerry.shared.vault.Credential
import app.skerry.shared.vault.CredentialSecret
import app.skerry.shared.vault.CredentialStore
import app.skerry.shared.vault.FileSecurityLog
import app.skerry.shared.vault.FileVault
import app.skerry.shared.vault.IonspinVaultCrypto
import app.skerry.shared.vault.SshKeyType
import app.skerry.shared.vault.initializeVaultCrypto
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VaultAgentTest {
    @Test fun approvalsAreBoundToKeyAndConnectionAndRevocationIsImmediate() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val fs = FakeFileSystem()
        val vault = FileVault("/vault".toPath(), crypto, "device", fs, now = { "now" })
        vault.createWithDataKey(crypto.newDataKey())
        val host = Host("profile", "server", "localhost", username = "test", agentForwarding = true, agentKeyIds = listOf("key"))
        val hosts = VaultHostStore(vault)
        hosts.put(host)
        val pem = BouncyCastleSshKeyGenerator().generate(SshKeyType.ED25519).privateKeyPem
        CredentialStore(vault).put(Credential("key", "identity", CredentialSecret.PrivateKey(pem)))
        val log = FileSecurityLog("/events".toPath(), fs) { "now" }
        var prompts = 0
        val factory = vaultAgentFactory(vault, log) { _, _ -> prompts++; AgentDecision.Session }
        val target = SshTarget("localhost", 22, "test", agentHostId = host.id)
        assertNull(factory(target.copy(host = "different")))
        val agent = assertNotNull(factory(target))
        val key = agent.identities().single().publicKey
        repeat(2) { assertNotNull(agent.sign(key, byteArrayOf(1), 0)) }
        assertEquals(1, prompts)
        assertNotNull(factory(target)?.sign(key, byteArrayOf(2), 0))
        assertEquals(2, prompts)
        hosts.put(host.copy(agentKeyIds = emptyList()))
        assertNull(agent.sign(key, byteArrayOf(3), 0))
        assertTrue(agent.identities().isEmpty())
        assertEquals(3, log.recent().size)

        hosts.put(host)
        var decision = AgentDecision.Deny
        val interactive = assertNotNull(vaultAgentFactory(vault, log) { _, _ -> decision }(target))
        assertNull(interactive.sign(key, byteArrayOf(4), 0))
        decision = AgentDecision.Once
        assertNotNull(interactive.sign(key, byteArrayOf(5), 0))
        decision = AgentDecision.Deny
        assertNull(interactive.sign(key, byteArrayOf(6), 0))

        val revokedDuringPrompt = assertNotNull(vaultAgentFactory(vault, log) { _, _ ->
            hosts.put(host.copy(agentForwarding = false))
            AgentDecision.Session
        }(target))
        assertNull(revokedDuringPrompt.sign(key, byteArrayOf(7), 0))
        assertEquals(4, log.recent().size)
    }
}
