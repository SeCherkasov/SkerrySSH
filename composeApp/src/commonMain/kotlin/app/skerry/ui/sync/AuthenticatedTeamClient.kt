package app.skerry.ui.sync

import app.skerry.shared.sync.RecordPage
import app.skerry.shared.sync.RemoteRecord
import app.skerry.shared.sync.SyncSession
import app.skerry.shared.team.AccountKeys
import app.skerry.shared.team.TeamActivityEntry
import app.skerry.shared.team.TeamClient
import app.skerry.shared.team.TeamMember
import app.skerry.shared.team.TeamRole
import app.skerry.shared.team.TeamScopeGrantEntry
import app.skerry.shared.team.TeamScopeRef
import app.skerry.shared.team.TeamScopeSummary
import app.skerry.shared.team.TeamSessionKind
import app.skerry.shared.team.TeamSummary

/** Each retry covers one rejected request, never a multi-step Teams operation. */
internal interface TeamRequests {
    suspend fun <T> run(operation: suspend (SyncSession) -> T): T
}

/** Stable for one live session generation; the request runner supplies its current access token. */
internal class AuthenticatedTeamClient(
    private val delegate: TeamClient,
    private val requests: TeamRequests,
) : TeamClient {
    override suspend fun publishKey(session: SyncSession, publicKey: ByteArray, signPublicKey: ByteArray) =
        requests.run { delegate.publishKey(it, publicKey, signPublicKey) }

    override suspend fun fetchPublicKey(session: SyncSession, accountId: String): AccountKeys? =
        requests.run { delegate.fetchPublicKey(it, accountId) }

    override suspend fun createTeam(session: SyncSession, teamId: String) =
        requests.run { delegate.createTeam(it, teamId) }

    override suspend fun listTeams(session: SyncSession): List<TeamSummary> =
        requests.run { delegate.listTeams(it) }

    override suspend fun members(session: SyncSession, teamId: String): List<TeamMember> =
        requests.run { delegate.members(it, teamId) }

    override suspend fun invite(session: SyncSession, teamId: String, accountId: String, role: TeamRole, envelope: ByteArray) =
        requests.run { delegate.invite(it, teamId, accountId, role, envelope) }

    override suspend fun accept(session: SyncSession, teamId: String) =
        requests.run { delegate.accept(it, teamId) }

    override suspend fun changeRole(session: SyncSession, teamId: String, accountId: String, role: TeamRole) =
        requests.run { delegate.changeRole(it, teamId, accountId, role) }

    override suspend fun rekey(session: SyncSession, teamId: String, newEpoch: Long, envelopes: Map<String, ByteArray>) =
        requests.run { delegate.rekey(it, teamId, newEpoch, envelopes) }

    override suspend fun teamActivity(session: SyncSession, teamId: String): List<TeamActivityEntry> =
        requests.run { delegate.teamActivity(it, teamId) }

    override suspend fun reportSessionEvent(
        session: SyncSession, teamId: String, recordId: String, kind: TeamSessionKind, durationSec: Long?,
    ) =
        requests.run { delegate.reportSessionEvent(it, teamId, recordId, kind, durationSec) }

    override suspend fun removeMember(session: SyncSession, teamId: String, accountId: String) =
        requests.run { delegate.removeMember(it, teamId, accountId) }

    override suspend fun deleteTeam(session: SyncSession, teamId: String) =
        requests.run { delegate.deleteTeam(it, teamId) }

    override suspend fun pullTeam(session: SyncSession, ref: TeamScopeRef, since: Long): RecordPage =
        requests.run { delegate.pullTeam(it, ref, since) }

    override suspend fun pushTeam(session: SyncSession, ref: TeamScopeRef, records: List<RemoteRecord>): RecordPage =
        requests.run { delegate.pushTeam(it, ref, records) }

    override suspend fun listScopes(session: SyncSession, teamId: String): List<TeamScopeSummary> =
        requests.run { delegate.listScopes(it, teamId) }

    override suspend fun createScope(session: SyncSession, teamId: String, scopeId: String, envelope: ByteArray) =
        requests.run { delegate.createScope(it, teamId, scopeId, envelope) }

    override suspend fun deleteScope(session: SyncSession, teamId: String, scopeId: String) =
        requests.run { delegate.deleteScope(it, teamId, scopeId) }

    override suspend fun scopeGrants(session: SyncSession, teamId: String, scopeId: String): List<TeamScopeGrantEntry> =
        requests.run { delegate.scopeGrants(it, teamId, scopeId) }

    override suspend fun grantScope(session: SyncSession, teamId: String, scopeId: String, accountId: String, envelope: ByteArray) =
        requests.run { delegate.grantScope(it, teamId, scopeId, accountId, envelope) }

    override suspend fun revokeScope(session: SyncSession, teamId: String, scopeId: String, accountId: String) =
        requests.run { delegate.revokeScope(it, teamId, scopeId, accountId) }

    override suspend fun rekeyScope(
        session: SyncSession, teamId: String, scopeId: String, newEpoch: Long, envelopes: Map<String, ByteArray>,
    ) =
        requests.run { delegate.rekeyScope(it, teamId, scopeId, newEpoch, envelopes) }
}
