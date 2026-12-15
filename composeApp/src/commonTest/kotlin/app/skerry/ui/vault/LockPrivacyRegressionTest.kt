package app.skerry.ui.vault

import app.skerry.shared.vault.BiometricPrompt
import app.skerry.shared.vault.BiometricResult
import app.skerry.shared.vault.UnlockFactor
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LockPrivacyRegressionTest {
    @Test
    fun `locking a trusted session must not immediately open it again`() = runTest {
        val gate = VaultGateController(
            vault = FakeVault(exists = true),
            biometrics = biometricsForUnlock(BiometricResult.Success(ByteArray(32)), factor = UnlockFactor.DeviceKeyring),
            scope = this,
        )
        assertTrue(gate.unlocksAutomatically())
        gate.unlockWithBiometric(BiometricPrompt(title = "Unlock", cancelLabel = "Cancel"))
        assertEquals(VaultGateState.Unlocked, gate.state)
        gate.lock()
        assertFalse(gate.unlocksAutomatically())
        assertEquals(VaultGateState.NeedsUnlock, gate.state)
    }
}
