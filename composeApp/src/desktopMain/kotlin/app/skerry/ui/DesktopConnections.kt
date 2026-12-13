package app.skerry.ui

import app.skerry.shared.ssh.FileHostKeyMismatchStore
import app.skerry.shared.ssh.VaultKnownHostsStore
import app.skerry.shared.ssh.ReadOnlyHostKeyVerifier
import app.skerry.shared.ssh.UnknownHost
import app.skerry.shared.ssh.RoutingTransport
import app.skerry.shared.ssh.SshjTransport
import app.skerry.shared.ssh.KeyFileResolver
import app.skerry.shared.vault.OkioSecretFileReader
import app.skerry.ui.connection.KeyboardInteractivePromptController
import app.skerry.shared.ssh.HostCertificateVerifier
import app.skerry.shared.ssh.SshjCaKeyParser
import app.skerry.shared.ssh.TofuHostKeyVerifier
import app.skerry.shared.trust.asDecider
import app.skerry.shared.ssh.VaultTrustedCaStore
import app.skerry.shared.vault.FileSecurityLog
import app.skerry.shared.vault.FileVault
import app.skerry.shared.vault.SshjCertificateInspector
import app.skerry.ui.known.KnownHostsController
import app.skerry.ui.known.TrustedCaController
import kotlinx.coroutines.CoroutineScope
import okio.FileSystem
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

internal class DesktopConnections(
    dir: Path,
    private val prefs: FilePrefs,
    private val vault: FileVault,
    securityLog: FileSecurityLog,
    scope: CoroutineScope,
) {
    // TOFU: a host's first key is remembered in the vault (RecordType.KNOWN_HOST, synced across
    // devices); on key change, the connection is refused and an event is recorded to the local
    // (non-synced) known_hosts_mismatches store so the manager can warn and offer accept/reject.
    // The clock stamps firstSeen/observedAt.
    val knownHostsStore = VaultKnownHostsStore(vault)
    // Certificate authorities trusted to vouch for host keys (@cert-authority). Wrapped around the
    // TOFU verifier below: a certificate from a trusted CA is accepted outright, anything else
    // falls through to trust-on-first-use exactly as before.
    val trustedCaStore = VaultTrustedCaStore(vault)
    val mismatchStore = FileHostKeyMismatchStore(dir.resolve("known_hosts_mismatches"))
    // Live session transport: routes by connection type (SSH/Telnet/Serial). SSH carries the TOFU
    // verifier/known-hosts; Telnet/Serial are stateless (created internally with defaults).
    // Keyboard-interactive challenges (2FA codes) travel from the transport to a dialog through this
    // controller; it is shared by every transport that authenticates, so a code asked for while
    // dialing a tunnel or probing a container prompts the same way a session does.
    val agentPrompts = app.skerry.ui.connection.AgentSignaturePromptController()
    val keyboardInteractive = KeyboardInteractivePromptController()
    val securityKeyPrompts = app.skerry.ui.securitykey.SecurityKeyPromptController()
    val securityKeys = app.skerry.shared.securitykey.DesktopSecurityKeyService()
    // Host identity the user has to vouch for: an SSH key or an RDP certificate nobody has recorded
    // yet, or one that changed. Asked from inside the handshake, which is why the verifiers get the
    // blocking view of it (`asDecider`) while the dialog answers from the UI.
    val hostTrust = app.skerry.ui.trust.HostTrustPromptController()
    val hostTrustDecider = hostTrust.asDecider()
    // File-backed credentials (key/certificate kept outside the vault) are read at connect time, so
    // every transport that authenticates gets the same resolver. `~` expands against the user's home
    // the way an OpenSSH config would; the inspector lets an expired certificate be refused here,
    // with its date, instead of turning into "server rejected the credentials".
    val certificateInspector = SshjCertificateInspector()
    val secretFiles = OkioSecretFileReader(FileSystem.SYSTEM, homeDir = System.getProperty("user.home"))
    val keyFileResolver = KeyFileResolver(files = secretFiles, inspector = certificateInspector)
    val sshTransport = SshjTransport(
        HostCertificateVerifier(
            trustedCaStore,
            TofuHostKeyVerifier(
                knownHostsStore,
                mismatchStore,
                now = { Instant.now().toString() },
                trust = hostTrustDecider,
            ),
        ) { Instant.now().epochSecond },
        keyFiles = keyFileResolver,
        agentFactory = app.skerry.shared.ssh.vaultAgentFactory(vault, securityLog, agentPrompts::confirm),
        keyboardInteractiveResponder = keyboardInteractive.responder,
        securityKeys = securityKeys,
        securityKeyPrompt = securityKeyPrompts,
        securityKeysEnabled = { prefs.bool(SECURITY_KEYS_PREF, false) && vault.isUnlocked },
    )
    // One login per jump host for every session typed through its shell; the lock closes idle ones.
    val jumpHosts = app.skerry.shared.ssh.SharedConnectionPool(sshTransport, scope = scope)
    val transport = RoutingTransport(
        ssh = sshTransport,
        // Read per connect: the setting is this device's consent to a mode a synced profile can carry.
        jumpShell = app.skerry.shared.jumpshell.JumpShellTransport(jumpHosts) { prefs.bool(JUMP_SHELL_PREF, false) },
    )
    // "Test connection" and the container listing in the form: read-only verifier, so neither can
    // establish trust — only a real connection (TOFU above) does. A host with no entry is accepted,
    // because the form names a host that is usually not saved yet and the user is reading the answer.
    val probeTransport = SshjTransport(
        HostCertificateVerifier(
            trustedCaStore,
            ReadOnlyHostKeyVerifier(knownHostsStore, UnknownHost.Accept),
        ) { Instant.now().epochSecond },
        keyFiles = keyFileResolver,
        keyboardInteractiveResponder = keyboardInteractive.responder,
        securityKeys = securityKeys,
        securityKeyPrompt = securityKeyPrompts,
        securityKeysEnabled = { prefs.bool(SECURITY_KEYS_PREF, false) && vault.isUnlocked },
    )
    val knownHosts = KnownHostsController(knownHostsStore, mismatchStore) { Instant.now().toString() }
    val trustedCas = TrustedCaController(
        trustedCaStore,
        SshjCaKeyParser(),
        newId = { UUID.randomUUID().toString() },
        now = { Instant.now().toString() },
    )
    val tunnelTransport = SshjTransport(
        HostCertificateVerifier(
            trustedCaStore,
            ReadOnlyHostKeyVerifier(knownHostsStore, UnknownHost.Refuse),
        ) { Instant.now().epochSecond },
        keyFiles = keyFileResolver,
        keyboardInteractiveResponder = keyboardInteractive.responder,
        securityKeys = securityKeys,
        securityKeyPrompt = securityKeyPrompts,
        securityKeysEnabled = { prefs.bool(SECURITY_KEYS_PREF, false) && vault.isUnlocked },
    )
}
