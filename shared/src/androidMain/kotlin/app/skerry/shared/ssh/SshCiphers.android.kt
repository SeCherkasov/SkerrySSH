package app.skerry.shared.ssh

import net.schmizz.sshj.DefaultConfig

// Android uses sshj's normal provider and algorithm selection.
internal actual fun DefaultConfig.tuneCiphers() = Unit
