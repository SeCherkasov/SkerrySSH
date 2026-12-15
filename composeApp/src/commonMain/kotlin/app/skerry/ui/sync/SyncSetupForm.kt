package app.skerry.ui.sync

import app.skerry.shared.io.ServiceTransportPolicy

/**
 * Testable validation for the self-hosted sync setup form: connecting needs a server URL, an account
 * id, and a master password. The password isn't stored in the model (it lives as a CharArray in the
 * composable and is wiped after submit) — only its length. Fields are normalized (trim) the same way
 * [SyncCoordinator] later receives them.
 */
data class SyncSetupForm(
    val serverUrl: String = "",
    val accountId: String = "",
) {
    /**
     * Server URL in the canonical spelling it is saved and compared under ([canonicalServerUrl]) — so the
     * link this device is on doesn't depend on how the user happened to type its host, port or trailing
     * slash (issue #243).
     */
    val normalizedServerUrl: String get() = canonicalServerUrl(serverUrl)

    /** Account id trimmed. */
    val normalizedAccountId: String get() = accountId.trim()

    /** Credentials may only go to TLS endpoints or an explicit loopback development server. */
    fun canSubmit(passwordLength: Int): Boolean =
        passwordLength > 0 && normalizedAccountId.isNotEmpty() &&
            ServiceTransportPolicy.allowsHttp(normalizedServerUrl)

    /** Keeps transport guidance visible for plaintext URLs, including local development. */
    val isInsecureUrl: Boolean get() = normalizedServerUrl.startsWith("http://")
}
