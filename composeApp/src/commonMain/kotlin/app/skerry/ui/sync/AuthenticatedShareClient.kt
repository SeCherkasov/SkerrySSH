package app.skerry.ui.sync

import app.skerry.shared.share.SessionShareClient
import app.skerry.shared.share.SharedSessionInfo
import app.skerry.shared.sync.SyncSession

/**
 * The directory shares Teams' session renewal. Socket calls stay delegated: retrying a socket
 * after its application block has run would repeat the host or viewer's effects.
 */
internal class AuthenticatedShareClient(
    private val delegate: SessionShareClient,
    private val requests: TeamRequests,
) : SessionShareClient by delegate {
    override suspend fun listShares(session: SyncSession, teamId: String): List<SharedSessionInfo> =
        requests.run { delegate.listShares(it, teamId) }
}
