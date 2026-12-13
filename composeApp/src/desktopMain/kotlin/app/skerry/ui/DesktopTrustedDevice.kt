package app.skerry.ui

import app.skerry.shared.io.PrivateConfig
import app.skerry.shared.vault.FileSecurityLog
import app.skerry.shared.vault.FileVault
import kotlinx.coroutines.launch
import app.skerry.ui.vault.keyring.TrustedDeviceUpkeep
import app.skerry.ui.vault.keyring.desktopDeviceSecretStore
import app.skerry.shared.vault.VaultBiometrics
import app.skerry.shared.vault.FileBiometricSupportStore
import app.skerry.shared.vault.FileBioArtifactStore
import app.skerry.shared.vault.DeviceKeyringKeyStore
import app.skerry.shared.vault.IonspinVaultCrypto
import kotlinx.coroutines.CoroutineScope
import okio.FileSystem
import okio.Path.Companion.toPath
import java.nio.file.Path

/**
 * The trusted-device unlock of issue #398: the shared biometrics machinery over the OS keyring, gated by
 * the experimental flag on every unlock. `null` where the OS has no keyring Skerry can talk to.
 */
internal fun buildTrustedDevice(dir: Path, prefs: FilePrefs, vault: FileVault, securityLog: FileSecurityLog, trustScope: CoroutineScope): TrustedDevice? {
    val store = desktopDeviceSecretStore(dir) ?: return null
    val allowed = { prefs.bool(TRUSTED_DEVICE_PREF, false) }
    val biometrics = VaultBiometrics(
        vault = vault,
        keyStore = DeviceKeyringKeyStore(store, IonspinVaultCrypto(), allowed = allowed),
        artifacts = FileBioArtifactStore(
            dir.resolve("vault.bio").toString().toPath(),
            FileSystem.SYSTEM,
            harden = { PrivateConfig.harden(Path.of(it.toString())) },
        ),
        deviceId = deviceId(dir),
        support = FileBiometricSupportStore(dir.resolve("vault.bio.unsupported").toString().toPath(), FileSystem.SYSTEM, deviceId(dir)),
    )
    val upkeep = TrustedDeviceUpkeep(biometrics, allowed, securityLog, trustScope)
    upkeep.dropIfDisallowed()
    // The availability probe is a D-Bus round trip on Linux; take it here, not in the first frame.
    trustScope.launch { store.isAvailable() }
    return TrustedDevice(biometrics, upkeep)
}

internal class TrustedDevice(val biometrics: VaultBiometrics, val upkeep: TrustedDeviceUpkeep)
