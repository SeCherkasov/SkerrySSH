package app.skerry.android

import android.content.Context
import androidx.fragment.app.FragmentActivity
import app.skerry.shared.securitykey.SecurityKeyAssertion
import app.skerry.shared.securitykey.SecurityKeyException
import app.skerry.shared.securitykey.SecurityKeyFailure
import app.skerry.shared.securitykey.SecurityKeyGenerationOptions
import app.skerry.shared.securitykey.SecurityKeyPrompter
import app.skerry.shared.securitykey.SecurityKeyService
import app.skerry.shared.securitykey.SecurityKeySignRequest
import app.skerry.shared.vault.GeneratedSshKey
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineScope

/** Only the Activity owns its FIDO service. Long-lived transports access it through a weak handle. */
internal class ActivitySecurityKeys(service: SecurityKeyService) : SecurityKeyService {
    private val reference = WeakReference(service)

    override suspend fun generate(options: SecurityKeyGenerationOptions, prompter: SecurityKeyPrompter): GeneratedSshKey =
        service().generate(options, prompter)

    override suspend fun sign(request: SecurityKeySignRequest, prompter: SecurityKeyPrompter): SecurityKeyAssertion =
        service().sign(request, prompter)

    private fun service(): SecurityKeyService =
        reference.get() ?: throw SecurityKeyException(SecurityKeyFailure.Unavailable)
}

internal class AndroidGraphPlatform(
    val context: Context,
    val activity: WeakReference<FragmentActivity>,
    val lifecycleScope: CoroutineScope,
    val securityKeys: SecurityKeyService,
    val securityKeysEnabled: () -> Boolean,
    val jumpShellEnabled: () -> Boolean,
)
