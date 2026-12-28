package app.skerry.shared.sync

import app.skerry.shared.host.Host
import app.skerry.shared.host.VaultHostStore
import app.skerry.shared.ssh.AgentDecision
import app.skerry.shared.ssh.SshTarget
import app.skerry.shared.ssh.TrustedCa
import app.skerry.shared.ssh.VaultTrustedCaStore
import app.skerry.shared.ssh.vaultAgentFactory
import app.skerry.shared.vault.BouncyCastleSshKeyGenerator
import app.skerry.shared.vault.Credential
import app.skerry.shared.vault.CredentialSecret
import app.skerry.shared.vault.CredentialStore
import app.skerry.shared.vault.FileSecurityLog
import app.skerry.shared.vault.FileVault
import app.skerry.shared.vault.IonspinVaultCrypto
import app.skerry.shared.vault.SshKeyType
import app.skerry.shared.vault.TrashStore
import app.skerry.shared.vault.UnlockResult
import app.skerry.shared.vault.initializeVaultCrypto
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncCompactedSecretsTest {
    private val session = SyncSession("account", "token", "refresh")

    @Test
    fun propagatedAuthorityDeletionIsNotPushedAgain() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val vault = FileVault("/vault".toPath(), crypto, "local", FakeFileSystem(), now = { "now" })
        vault.createWithDataKey(crypto.newDataKey())
        val ca = TrustedCa("authority", "*.test", "ssh-ed25519", "key", "fingerprint")
        val trust = VaultTrustedCaStore(vault)
        trust.put(ca)
        trust.remove(ca.id)
        val server = object : FakeSyncClient() {
            override suspend fun pull(session: SyncSession, since: Long): RecordPage {
                if (pushed.isEmpty()) return RecordPage(emptyList(), 0L)
                return RecordPage(if (since == 0L) pushed.toList() else emptyList(), 1L, listOf(ca.id))
            }

            override suspend fun push(session: SyncSession, records: List<RemoteRecord>): RecordPage {
                pushed += records
                return RecordPage(records, 1L)
            }
        }
        val engine = SyncEngine(server, vault)
        assertEquals(1, engine.sync(session).pushed)
        repeat(3) { assertEquals(0, engine.sync(session).pushed) }
        assertTrue(server.pushed.single().deleted)
        assertTrue(vault.records().isEmpty())
        vault.lock()
    }

    @Test
    fun manualRecoveryCannotRestoreAnAgentKey() = checkAgentRecovery(manual = true)

    @Test
    fun cursorRollbackCannotRestoreAnAgentKey() = checkAgentRecovery(manual = false)

    private fun checkAgentRecovery(manual: Boolean) = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val fs = FakeFileSystem()
        val vault = FileVault("/vault".toPath(), crypto, "local", fs, now = { "now" })
        vault.createWithDataKey(crypto.newDataKey())
        val host = Host(
            "profile", "server", "localhost", username = "test", agentForwarding = true,
            agentKeyIds = listOf("key"), confirmAgentSignatures = false,
        )
        VaultHostStore(vault).put(host)
        val trash = TrashStore(vault, now = { 1_000L })
        val credentials = CredentialStore(vault, trash)
        val pem = BouncyCastleSshKeyGenerator().generate(SshKeyType.ED25519).privateKeyPem
        credentials.put(Credential("key", "identity", CredentialSecret.PrivateKey(pem)))
        val target = SshTarget(host.address, host.port, host.username, agentHostId = host.id)
        val log = FileSecurityLog("/events".toPath(), fs) { "now" }
        val factory = vaultAgentFactory(vault, log) { _, _ -> error("unexpected approval prompt") }
        val agent = assertNotNull(factory(target))
        val publicKey = agent.identities().single().publicKey
        assertNotNull(agent.sign(publicKey, byteArrayOf(1), 0))
        val oldKey = vault.records().single { it.id == "key" }.toRemote()
        credentials.remove(oldKey.id)
        val snapshot = trash.entries().single().recordId
        val oldTrash = vault.records().single { it.id == snapshot }.toRemote()
        trash.purge(snapshot)
        vault.compact(listOf(oldKey.id, snapshot))
        val key = checkNotNull(vault.exportDataKey())
        vault.lock()
        assertEquals(UnlockResult.Success, vault.unlockWithDataKey(key))
        val reopened = assertNotNull(factory(target))
        assertTrue(reopened.identities().isEmpty())

        val starts = mutableListOf<Long>()
        val server = object : FakeSyncClient() {
            override suspend fun pull(session: SyncSession, since: Long): RecordPage {
                starts += since
                return RecordPage(if (since == 0L) listOf(oldKey, oldTrash) else emptyList(), 1L)
            }
        }
        val state = InMemorySyncStateStore().apply { setCursor(session.accountId, 7L) }
        val engine = SyncEngine(server, vault, state, deviceLocal = DeviceLocalRecords(vault))
        engine.sync(session, recoveryGeneration = if (manual) 1L else 0L)
        assertEquals(if (manual) 0L else 7L, starts.first())
        assertTrue(0L in starts)
        assertNull(reopened.sign(publicKey, byteArrayOf(2), 0))
        assertTrue(reopened.identities().isEmpty())
        assertTrue(credentials.all().isEmpty())
        assertTrue(trash.entries().isEmpty())
        assertTrue(server.pushed.none { it.id == oldKey.id || it.id == snapshot })
        vault.lock()
    }
}
