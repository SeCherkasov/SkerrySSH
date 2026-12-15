package app.skerry.ui.ai

import androidx.compose.runtime.Composable
import app.skerry.shared.io.ServiceTransportPolicy
import app.skerry.shared.ai.AiPolicy
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.conn_policy_balanced_desc
import app.skerry.ui.generated.resources.conn_policy_balanced_short
import app.skerry.ui.generated.resources.conn_policy_balanced_title
import app.skerry.ui.generated.resources.conn_policy_off_desc
import app.skerry.ui.generated.resources.conn_policy_off_short
import app.skerry.ui.generated.resources.conn_policy_off_title
import app.skerry.ui.generated.resources.conn_policy_permissive_desc
import app.skerry.ui.generated.resources.conn_policy_permissive_short
import app.skerry.ui.generated.resources.conn_policy_permissive_title
import app.skerry.ui.generated.resources.conn_policy_strict_desc
import app.skerry.ui.generated.resources.conn_policy_strict_short
import app.skerry.ui.generated.resources.conn_policy_strict_title
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/**
 * A per-host AI policy option for pickers (connection form, settings). [title]/[desc]/[shortLabel]
 * are localized string resources, resolved with `stringResource` at the call site, so pickers follow
 * the selected UI language ([app.skerry.ui.i18n.UiLanguage]).
 */
data class PolicyOption(
    val policy: AiPolicy,
    val icon: String,
    val title: StringResource,
    val desc: StringResource,
    val shortLabel: StringResource,
)

/**
 * Whether an AI provider endpoint uses plain http:// (excluding the loopback host) — the key and
 * prompt (with secrets, under Permissive) would travel in plaintext, and the settings screen has a
 * button that sends the key to this address on one click.
 *
 * Scheme and host are compared as parsed values, not as prefixes: `HTTP://` is the same scheme to
 * every client, and `localhost.attacker.com` is not the loopback host — either would otherwise slip
 * past the warning while the request still goes out in the clear.
 */
fun isInsecureAiEndpoint(url: String): Boolean =
    url.isNotBlank() && (':' in url || url.trim().startsWith("//")) &&
        !ServiceTransportPolicy.allowsHttp(url.trim())

val POLICY_OPTIONS = listOf(
    PolicyOption(AiPolicy.Strict, "shield_lock", Res.string.conn_policy_strict_title, Res.string.conn_policy_strict_desc, Res.string.conn_policy_strict_short),
    PolicyOption(AiPolicy.Balanced, "tune", Res.string.conn_policy_balanced_title, Res.string.conn_policy_balanced_desc, Res.string.conn_policy_balanced_short),
    PolicyOption(AiPolicy.Permissive, "science", Res.string.conn_policy_permissive_title, Res.string.conn_policy_permissive_desc, Res.string.conn_policy_permissive_short),
    PolicyOption(AiPolicy.Off, "block", Res.string.conn_policy_off_title, Res.string.conn_policy_off_desc, Res.string.conn_policy_off_short),
)

/** Localized short label for [AiPolicy] (mobile policy pills). */
@Composable
fun AiPolicy.shortLabel(): String {
    val policy = this
    return stringResource(POLICY_OPTIONS.first { it.policy == policy }.shortLabel)
}
