package app.skerry.shared.ssh

import app.skerry.shared.host.Host
import app.skerry.shared.host.reachedThroughJumpShell
import app.skerry.shared.vault.Credential
import kotlin.coroutines.cancellation.CancellationException
import app.skerry.shared.vault.CredentialSecret
import app.skerry.shared.vault.CredentialStore
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.SecurityEventType
import app.skerry.shared.vault.SecurityLog
import app.skerry.shared.vault.Vault
import app.skerry.shared.vault.VaultRecordCodec
import com.hierynomus.sshj.signature.SignatureEdDSA
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.KeyType
import net.schmizz.sshj.signature.SignatureECDSA
import net.schmizz.sshj.signature.SignatureRSA
import net.schmizz.sshj.userauth.keyprovider.KeyProvider

fun vaultAgentFactory(
    vault: Vault,
    log: SecurityLog,
    confirm: suspend (host: String, key: String) -> AgentDecision,
): (SshTarget) -> SshAgent? {
    val hosts = VaultRecordCodec(vault, RecordType.HOST, Host.serializer())
    val credentials = CredentialStore(vault)
    return factory@{ target ->
        val id = target.agentHostId ?: return@factory null
        fun policy(): Host? = if (!vault.isUnlocked) null else hosts.get(id)?.takeIf {
            it.id == id && it.agentForwarding && it.connectionType == ConnectionType.SSH &&
                !it.reachedThroughJumpShell && it.address == target.host && it.port == target.port && it.username == target.username
        }
        val original = vault.transaction { policy() } ?: return@factory null
        VaultAgent(vault, credentials, original, ::policy, log, confirm)
    }
}

private class VaultAgent(
    private val vault: Vault,
    private val credentials: CredentialStore,
    private val original: Host,
    private val policy: () -> Host?,
    private val log: SecurityLog,
    private val confirm: suspend (String, String) -> AgentDecision,
) : SshAgent {
    private val mutex = Mutex()
    private val grants = mutableSetOf<Pair<String, List<Byte>>>()

    // Snapshot only the permitted credentials. Expensive encrypted-key parsing runs outside the
    // vault lock. A fresh policy and credential comparison guards each signature before release.
    private fun candidates(): List<Credential> = vault.transaction {
        val current = policy() ?: return@transaction emptyList()
        original.agentKeyIds.distinct().filter { it in current.agentKeyIds }.mapNotNull { id ->
            credentials.get(id)?.takeIf { it.id == id && it.secret is CredentialSecret.PrivateKey }
        }
    }

    override suspend fun identities(): List<AgentIdentity> = candidates().mapNotNull { credential ->
        parseKey(credential)?.let { AgentIdentity(it.blob, "") }
    }

    private fun permitted(key: Credential): Host? =
        policy()?.takeIf { key.id in it.agentKeyIds && credentials.get(key.id) == key }

    private fun findKey(publicKey: ByteArray): Pair<String, String>? =
        candidates().asSequence().mapNotNull(::parseKey).firstOrNull { it.blob.contentEquals(publicKey) }
            ?.credential?.let { it.id to it.label }

    private fun reloadKey(id: String, publicKey: ByteArray): ForwardedKey? {
        val credential = vault.transaction {
            policy()?.takeIf { id in it.agentKeyIds }?.let { credentials.get(id) }
        } ?: return null
        if (credential.id != id) return null
        return parseKey(credential)?.takeIf { it.blob.contentEquals(publicKey) }
    }

    override suspend fun sign(publicKey: ByteArray, data: ByteArray, flags: Int): AgentSignature? = mutex.withLock {
        // Only public metadata survives suspension in the confirmation UI.
        val (id, label) = findKey(publicKey) ?: return@withLock null
        val host = vault.transaction { policy() } ?: return@withLock null
        val grant = id to publicKey.toList()
        val requiresApproval = original.confirmAgentSignatures || host.confirmAgentSignatures
        val approval = if (requiresApproval && grant !in grants) {
            confirm("${host.username}@${host.address}:${host.port}", label)
        } else null
        if (approval == AgentDecision.Deny) return@withLock null
        val key = reloadKey(id, publicKey) ?: return@withLock null
        val signer = key.signer(flags) ?: return@withLock null
        vault.transaction {
            val current = permitted(key.credential) ?: return@transaction null
            if (approval == null && current.confirmAgentSignatures && grant !in grants) return@transaction null
            signer.initSign(key.provider.private)
            signer.update(data)
            val signature = AgentSignature(signer.signatureName, signer.encode(signer.sign()))
            log.record(SecurityEventType.AgentSignature, key.credential.id)
            if (approval == AgentDecision.Session) grants += grant
            signature
        }
    }
}

private fun parseKey(credential: Credential): ForwardedKey? {
    val secret = credential.secret as? CredentialSecret.PrivateKey ?: return null
    return try {
        ensureCryptoProvider()
        val provider = SSHClient().use { it.loadBoundedKeys(secret.privateKeyPem, secret.passphrase) }
        val type = KeyType.fromKey(provider.public)
        if (type !in SOFTWARE_KEYS) return null
        ForwardedKey(credential, provider, Buffer.PlainBuffer().putPublicKey(provider.public).compactData)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null // A stale or unreadable credential does not hide the rest of the allowlist.
    }
}

private val SOFTWARE_KEYS = setOf(KeyType.RSA, KeyType.ED25519, KeyType.ECDSA256, KeyType.ECDSA384, KeyType.ECDSA521)

private class ForwardedKey(val credential: Credential, val provider: KeyProvider, val blob: ByteArray) {
    fun signer(flags: Int) = when (KeyType.fromKey(provider.public)) {
        KeyType.RSA -> when (flags) {
            2 -> SignatureRSA.FactoryRSASHA256().create()
            4 -> SignatureRSA.FactoryRSASHA512().create()
            else -> null
        }
        KeyType.ED25519 -> SignatureEdDSA.Factory().create().takeIf { flags == 0 }
        KeyType.ECDSA256 -> SignatureECDSA.Factory256().create().takeIf { flags == 0 }
        KeyType.ECDSA384 -> SignatureECDSA.Factory384().create().takeIf { flags == 0 }
        KeyType.ECDSA521 -> SignatureECDSA.Factory521().create().takeIf { flags == 0 }
        else -> null
    }
}
