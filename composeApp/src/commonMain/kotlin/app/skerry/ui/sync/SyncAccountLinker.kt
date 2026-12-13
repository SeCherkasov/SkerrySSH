package app.skerry.ui.sync

import app.skerry.shared.sync.DeviceInfo
import app.skerry.shared.sync.SyncClient
import app.skerry.shared.sync.SyncException
import app.skerry.shared.sync.SyncSession
import app.skerry.shared.vault.DataKey
import app.skerry.shared.vault.MasterKey
import app.skerry.shared.vault.Vault
import app.skerry.shared.vault.VaultCrypto
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Account establishment only; the coordinator retains client ownership and session publication. */
internal class SyncAccountLinker(
    private val crypto: VaultCrypto,
    private val vault: Vault,
    private val rememberReactivation: suspend (ServerLink) -> Unit,
    private val onKeyAdopted: () -> Unit,
    private val checkCurrent: () -> Unit,
) {
    data class Request(
        val link: ServerLink,
        val password: CharArray,
        val keys: Keys,
        val device: DeviceInfo,
        val allowPasswordReplace: Boolean,
    )

    data class Keys(val master: MasterKey, val auth: ByteArray, val data: DataKey)

    sealed interface Result {
        data class Ready(val session: SyncSession, val adoptedKey: Boolean) : Result
        data object ConfirmPassword : Result
    }

    class Refused(val status: SyncStatus.Failed) : Exception()

    suspend fun establish(client: SyncClient, request: Request): Result {
        checkCurrent()
        val matches = vault.verifyPassword(request.password.copyOf())
        checkCurrent()
        if (matches) return registerOrLogin(client, request)
        val session = loginForReplace(client, request)
        checkCurrent()
        if (!request.allowPasswordReplace) return Result.ConfirmPassword
        val adopted = adopt(client, session, request)
        checkCurrent()
        if (!adopted && !vault.rewrapUnder(request.password.copyOf())) {
            throw Refused(SyncStatus.Failed(SyncFailureReason.VaultRekeyFailed))
        }
        checkCurrent()
        return Result.Ready(session, adopted)
    }

    private suspend fun loginForReplace(client: SyncClient, request: Request): SyncSession =
        try {
            login(client, request)
        } catch (failure: SyncException) {
            if (!request.allowPasswordReplace && failure.isUnknownAccount()) {
                throw Refused(SyncStatus.Failed(SyncFailureReason.Unauthorized))
            }
            throw failure
        }

    private suspend fun registerOrLogin(client: SyncClient, request: Request): Result.Ready {
        try {
            val session = client.register(
                request.link.accountId, request.keys.auth,
                crypto.wrapDataKey(request.keys.master, request.keys.data), request.device,
            )
            checkCurrent()
            return Result.Ready(session, adoptedKey = false)
        } catch (failure: SyncException) {
            checkCurrent()
            if (failure.kind != SyncException.Kind.CONFLICT && failure.kind != SyncException.Kind.FORBIDDEN) throw failure
            val session = fallbackLogin(client, request, failure)
            checkCurrent()
            return Result.Ready(session, adopt(client, session, request))
        }
    }

    private suspend fun fallbackLogin(client: SyncClient, request: Request, registration: SyncException): SyncSession =
        try {
            login(client, request)
        } catch (failure: SyncException) {
            checkCurrent()
            if (registration.kind == SyncException.Kind.FORBIDDEN && failure.isUnknownAccount()) {
                throw Refused(SyncStatus.Failed(SyncFailureReason.RegistrationRefusedSignInFailed, registration.message))
            }
            throw failure
        }

    private suspend fun login(client: SyncClient, request: Request): SyncSession {
        val session = client.login(request.link.accountId, request.keys.auth, request.device)
        // Login consumes this one-shot server signal even if the caller cancelled during its response.
        if (session.reactivated) withContext(NonCancellable) { rememberReactivation(request.link) }
        checkCurrent()
        return session
    }

    private suspend fun adopt(client: SyncClient, session: SyncSession, request: Request): Boolean {
        val wrapped = client.fetchWrappedDataKey(session)
        checkCurrent()
        val key = crypto.unwrapDataKey(request.keys.master, wrapped)
            ?: throw Refused(SyncStatus.Failed(SyncFailureReason.AccountKeyNotAdopted))
        var consumed = false
        try {
            checkCurrent()
            val adopted = vault.adoptDataKey(key, request.password.copyOf())
            consumed = adopted
            if (adopted) onKeyAdopted()
            checkCurrent()
            return adopted
        } finally {
            if (!consumed) key.zeroize()
        }
    }
}

private fun SyncException.isUnknownAccount(): Boolean =
    kind == SyncException.Kind.UNAUTHORIZED || kind == SyncException.Kind.NOT_FOUND
