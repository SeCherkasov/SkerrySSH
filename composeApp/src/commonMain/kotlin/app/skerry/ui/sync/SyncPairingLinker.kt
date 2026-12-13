package app.skerry.ui.sync

import app.skerry.shared.sync.DeviceInfo
import app.skerry.shared.sync.MAX_ACCOUNT_ID_CHARS
import app.skerry.shared.sync.SyncClient
import app.skerry.shared.sync.SyncSession
import app.skerry.shared.vault.DataKey
import app.skerry.shared.vault.UnlockResult
import app.skerry.shared.vault.Vault
import app.skerry.shared.vault.VaultCrypto

/** Pairing validates the server envelope before allowing the local vault to adopt its key. */
internal class SyncPairingLinker(
    private val crypto: VaultCrypto,
    private val vault: Vault,
    private val onKeyAdopted: () -> Unit,
    private val checkCurrent: () -> Unit,
) {
    data class Result(val accountId: String, val session: SyncSession)

    suspend fun claim(client: SyncClient, payload: PairingPayload, device: DeviceInfo, password: CharArray): Result {
        val result = client.claimPairing(payload.code, device)
        checkCurrent()
        if (result.accountId.isEmpty() || result.accountId.length > MAX_ACCOUNT_ID_CHARS) {
            refuse(SyncFailureReason.PairingCodeInvalid)
        }
        val key = crypto.openTransferredDataKey(payload.transferKey, result.encryptedDataKey)
            ?: refuse(SyncFailureReason.PairingCodeInvalid)
        adopt(key, password)
        checkCurrent()
        return Result(result.accountId, result.session)
    }

    private fun adopt(key: DataKey, password: CharArray) {
        var consumed = false
        try {
            checkCurrent()
            unlock(password)
            checkCurrent()
            val adopted = vault.adoptDataKey(key, password.copyOf())
            consumed = adopted
            if (adopted) onKeyAdopted()
            checkCurrent()
        } finally {
            if (!consumed) key.zeroize()
        }
    }

    private fun unlock(password: CharArray) {
        if (!vault.exists()) {
            vault.create(password.copyOf())
        } else if (!vault.isUnlocked) {
            when (vault.unlock(password.copyOf())) {
                UnlockResult.Success -> Unit
                UnlockResult.WrongPassword -> refuse(SyncFailureReason.WrongDevicePassword)
                UnlockResult.Corrupted -> refuse(SyncFailureReason.LocalVaultCorrupted)
            }
        }
    }

    private fun refuse(reason: SyncFailureReason): Nothing =
        throw SyncAccountLinker.Refused(SyncStatus.Failed(reason))
}
