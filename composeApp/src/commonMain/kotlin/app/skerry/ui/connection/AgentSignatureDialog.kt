package app.skerry.ui.connection

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.skerry.shared.ssh.AgentDecision
import app.skerry.ui.design.CancelButton
import app.skerry.ui.design.GhostButton
import app.skerry.ui.design.Txt
import app.skerry.ui.design.rememberPromptFocus
import app.skerry.ui.design.sanitizeServerHost
import app.skerry.ui.design.untrustedLabel
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.agent_signature_title
import app.skerry.ui.generated.resources.agent_signature_body
import app.skerry.ui.generated.resources.agent_allow_once
import app.skerry.ui.generated.resources.agent_allow_session
import app.skerry.ui.generated.resources.agent_deny
import app.skerry.ui.theme.Skerry
import app.skerry.ui.vault.VaultDialogScaffold
import org.jetbrains.compose.resources.stringResource

@Composable
fun AgentSignatureDialog(controller: AgentSignaturePromptController) {
    val pending by controller.pending.collectAsState()
    val question = pending ?: return
    key(question.id) {
        val focus = remember { FocusRequester() }
        val prompt = rememberPromptFocus(focus, question.id)
        val title = stringResource(Res.string.agent_signature_title)
        val host = sanitizeServerHost(question.host)
        VaultDialogScaffold(
            title,
            stringResource(Res.string.agent_signature_body),
            onDismiss = { controller.answer(question.id, AgentDecision.Deny) },
            modifier = prompt.semantics { paneTitle = "$title: $host" }.onPreviewKeyEvent {
                if (it.type == KeyEventType.KeyDown && it.key == Key.Escape) {
                    controller.answer(question.id, AgentDecision.Deny)
                    true
                } else false
            },
        ) {
            Txt(host, color = Skerry.colors.text, size = 12.sp, textDirection = TextDirection.Ltr)
            Txt(untrustedLabel(question.key), color = Skerry.colors.dim, size = 12.sp, textDirection = TextDirection.Ltr)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CancelButton(stringResource(Res.string.agent_deny),
                    onClick = { controller.answer(question.id, AgentDecision.Deny) },
                    modifier = Modifier.fillMaxWidth().focusRequester(focus))
                GhostButton(stringResource(Res.string.agent_allow_once),
                    onClick = { controller.answer(question.id, AgentDecision.Once) }, modifier = Modifier.fillMaxWidth())
                GhostButton(stringResource(Res.string.agent_allow_session),
                    onClick = { controller.answer(question.id, AgentDecision.Session) }, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}
