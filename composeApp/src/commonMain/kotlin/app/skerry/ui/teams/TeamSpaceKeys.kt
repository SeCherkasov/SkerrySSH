package app.skerry.ui.teams

import app.skerry.shared.sync.SyncSession
import app.skerry.shared.team.AccountIdentity
import app.skerry.shared.team.PeerKeys
import app.skerry.shared.team.TeamClient
import app.skerry.shared.team.TeamIdentityStore
import app.skerry.shared.team.TeamInviteCodec
import app.skerry.shared.team.TeamKeyStore
import app.skerry.shared.team.TeamScopeRef
import app.skerry.shared.team.TeamSummary

/** Key adoption and rotation belong to share spaces, independently of membership operations. */
internal class TeamSpaceKeys(
    private val spaces: TeamSpaces,
    private val keyStore: TeamKeyStore,
    private val identityStore: TeamIdentityStore,
    private val inviteCodec: TeamInviteCodec,
    private val adoptingKeys: PeerKeyLookup,
    private val sealingKeys: PeerKeyLookup,
) {
    /**
     * Adopt a rotated teamKey delivered by the server ([TeamSummary.keyEnvelope]): open+verify the
     * signed rekey envelope and, if its epoch is newer than the locally stored key, replace the key.
     * The local team-vault file is either re-sealed under the new key (our own rotation, see
     * [TeamSpaces.adoptKey]) or dropped so the next sync re-pulls the re-encrypted records. A
     * forged/unverifiable envelope is ignored (the old key is kept).
     */
    suspend fun adoptRotatedKeys(s: SyncSession, c: TeamClient, remote: List<TeamSummary>, identity: AccountIdentity) {
        val current = spaces.operationGuard(s, c)
        for (summary in remote) {
            if (adoptTeamKey(s, c, summary, SealingIdentity(identity, adoptingKeys), current)) {
                current()
                spaces.syncSpace(TeamScopeRef(summary.id))
            }
        }
    }

    private suspend fun adoptTeamKey(
        s: SyncSession,
        c: TeamClient,
        summary: TeamSummary,
        sealing: SealingIdentity,
        current: () -> Unit,
    ): Boolean {
        val envelope = summary.keyEnvelope ?: return false
        val local = keyStore.get(summary.id) ?: return false
        val payload = inviteCodec.open(sealing.own.sharing, envelope) ?: return false
        if (payload.teamId != summary.id || payload.inviteeAccountId != s.accountId) return false
        if (payload.epoch <= local.epoch) return false
        val own = payload.inviterAccountId == s.accountId
        val signing = if (own) sealing.own.signing.publicKey else {
            when (val fetched = sealing.peerKeys(s, c, payload.inviterAccountId)) {
                is PeerKeys.Pinned -> fetched.keys.signing
                PeerKeys.Unpublished -> return false
                is PeerKeys.Unconfirmed -> return false // reported by the pinned lookup
            }
        }
        if (!inviteCodec.verify(payload, signing)) return false
        spaces.adoptKey(TeamScopeRef(summary.id), payload.teamKey, payload.epoch, ownRotation = own, current = current)
        return true
    }

    /** Rotate the team key (member removal). See [TeamSpaces.rotate] for the fail-closed contract. */
    suspend fun rotateTeamKey(s: SyncSession, c: TeamClient, teamId: String): TeamsFailure? {
        val identity = identityStore.ensure()
        return spaces.rotate(
            s, c,
            RotationTarget(
                ref = TeamScopeRef(teamId),
                sealing = SealingIdentity(identity, sealingKeys),
                serverEpoch = { sess, cl -> cl.listTeams(sess).firstOrNull { it.id == teamId }?.keyEpoch },
                recipients = { sess, cl -> cl.members(sess, teamId).map { it.accountId } },
                commit = { sess, cl, epoch, envelopes -> cl.rekey(sess, teamId, epoch, envelopes) },
            ),
        )
    }

    /** Rotate one scope's key (grant revoked, or its holder removed from the team). */
    suspend fun rotateScopeKey(s: SyncSession, c: TeamClient, ref: TeamScopeRef): TeamsFailure? {
        val identity = identityStore.ensure()
        return spaces.rotate(
            s, c,
            RotationTarget(
                ref = ref,
                sealing = SealingIdentity(identity, sealingKeys),
                serverEpoch = { sess, cl -> cl.listScopes(sess, ref.teamId).firstOrNull { it.scopeId == ref.scopeId }?.keyEpoch },
                recipients = { sess, cl -> cl.scopeGrants(sess, ref.teamId, ref.scopeId).map { it.accountId } },
                commit = { sess, cl, epoch, envelopes -> cl.rekeyScope(sess, ref.teamId, ref.scopeId, epoch, envelopes) },
            ),
        )
    }

}
