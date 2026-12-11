package app.skerry.ui.host

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.skerry.shared.vault.Credential
import app.skerry.shared.vault.CredentialSecret
import app.skerry.ui.design.ToggleRow
import app.skerry.ui.design.Txt
import app.skerry.ui.design.untrustedLabel
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.agent_forwarding
import app.skerry.ui.generated.resources.agent_forwarding_warning
import app.skerry.ui.generated.resources.agent_confirm_signatures
import app.skerry.ui.generated.resources.agent_keys_empty
import app.skerry.ui.generated.resources.agent_keys_allowlist
import app.skerry.ui.theme.Skerry
import org.jetbrains.compose.resources.stringResource

/** Shared controls keep desktop and mobile forwarding permissions identical. */
@Composable
internal fun AgentForwardingSection(form: NewConnectionFormState, credentials: List<Credential>) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ToggleRow(stringResource(Res.string.agent_forwarding), form.agentForwarding,
            { form.agentForwarding = !form.agentForwarding })
        if (form.agentForwarding) {
            Txt(stringResource(Res.string.agent_forwarding_warning), color = Skerry.colors.sunset, size = 11.sp)
            ToggleRow(stringResource(Res.string.agent_confirm_signatures), form.confirmAgentSignatures,
                { form.confirmAgentSignatures = !form.confirmAgentSignatures })
            Txt(stringResource(Res.string.agent_keys_allowlist), color = Skerry.colors.dim, size = 12.sp)
            val keys = credentials.filter { it.secret is CredentialSecret.PrivateKey }
            if (keys.isEmpty()) Txt(stringResource(Res.string.agent_keys_empty), color = Skerry.colors.faint, size = 11.sp)
            keys.forEach { credential ->
                ToggleRow(untrustedLabel(credential.label), credential.id in form.agentKeyIds,
                    { form.toggleAgentKey(credential.id) })
            }
        }
    }
}
