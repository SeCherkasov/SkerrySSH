package app.skerry.ui.known

import app.skerry.shared.ssh.KnownHost
import app.skerry.ui.design.untrustedLabel

/** The trusted key's endpoint, including its port so keys at the same address stay distinguishable. */
internal fun KnownHost.endpointLabel(): String {
    val address = untrustedLabel(host)
    val label = if (':' in address && !address.startsWith('[')) "[$address]" else address
    return "$label:$port"
}
