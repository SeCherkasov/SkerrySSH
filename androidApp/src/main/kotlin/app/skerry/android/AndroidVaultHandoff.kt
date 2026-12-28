package app.skerry.android

import app.skerry.shared.vault.DataKey
import app.skerry.shared.vault.UnlockResult
import app.skerry.shared.vault.Vault
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Replaces the personal vault under Android's serialized startup IO. */
internal class AndroidVaultHandoff {
    private var current: ActivityVault? = null

    suspend fun replace(create: () -> Vault): Vault {
        currentCoroutineContext().ensureActive()
        current?.retire()
        current = null
        currentCoroutineContext().ensureActive()
        return ActivityVault(create()).also { current = it }
    }

    companion object {
        /** Optional work for a process-owned session can skip an Activity that lost its vault. */
        fun <T> withCurrentOwner(vault: Vault, unavailable: T, block: () -> T): T =
            if (vault is ActivityVault) vault.withCurrentOwner(unavailable, block) else vault.transaction(block)
    }

    private class ActivityVault(private val backing: Vault) : Vault by backing {
        // Guarded by FileVault's reentrant transaction lock.
        private var retired = false

        fun retire() = backing.transaction {
            // An entered write still owns this lock after its Activity or coroutine is cancelled.
            retired = true
            backing.lock()
        }

        override fun <T> transaction(block: () -> T): T = backing.transaction {
            if (retired) ownerReplaced()
            block()
        }

        fun <T> withCurrentOwner(unavailable: T, block: () -> T): T = backing.transaction {
            if (retired) unavailable else block()
        }

        // Ordinary mutations on the backing FileVault require an unlocked key. These entry points
        // can open or delete a locked file, so fence them under the same lock as retirement.
        override fun create(password: CharArray) = withPassword(password) { backing.create(password) }
        override fun unlock(password: CharArray): UnlockResult =
            withPassword(password) { backing.unlock(password) }

        override fun createWithDataKey(dataKey: DataKey) = withDataKey(dataKey) { backing.createWithDataKey(dataKey) }
        override fun unlockWithDataKey(dataKey: DataKey): UnlockResult =
            withDataKey(dataKey) { backing.unlockWithDataKey(dataKey) }

        override fun adoptDataKey(newDataKey: DataKey, password: CharArray): Boolean = try {
            withDataKey(newDataKey) { backing.adoptDataKey(newDataKey, password) }
        } finally {
            password.fill(' ')
        }

        override fun reset() = transaction { backing.reset() }

        private fun <T> withPassword(password: CharArray, block: () -> T): T = try {
            transaction(block)
        } finally {
            password.fill(' ')
        }

        private fun <T> withDataKey(dataKey: DataKey, block: () -> T): T = backing.transaction {
            if (retired) {
                dataKey.zeroize()
                ownerReplaced()
            }
            block()
        }

        private fun ownerReplaced(): Nothing = throw CancellationException("Android vault owner replaced")
    }
}
