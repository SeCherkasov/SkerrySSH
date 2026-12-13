package app.skerry.server.db

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScopeReadTest {
    @Test
    fun onlyTheCallersEnvelopeIsReadForALargeScope() = withReadProbe { db, probe ->
        val scopes = TeamScopeRepository(db)
        seedAccount(db, "owner")
        TeamRepository(db).create("team", "owner", 1)
        scopes.create("team", "prod", "owner", byteArrayOf(9), 2)
        repeat(128) { i ->
            seedAccount(db, "member$i")
            scopes.grant("team", "prod", "member$i", ByteArray(128), 3)
        }
        probe.reset()
        val row = scopes.scopesFor("team", "owner", all = true).single()
        assertContentEquals(byteArrayOf(9), row.envelope)
        assertEquals(129, row.memberCount)
        assertEquals(1, probe.envelopes)
    }

    @Test
    fun revokedGrantsAndOtherTeamsCannotResurfaceInAnEmptyScope() = withTestDb { db ->
        seedAccount(db, "alice")
        val scopes = TeamScopeRepository(db)
        for (team in listOf("t1", "t2")) {
            TeamRepository(db).create(team, "alice", 1)
            scopes.create(team, "prod", "alice", byteArrayOf(1), 2)
        }
        scopes.revoke("t1", "prod", "alice")
        assertTrue(scopes.scopesFor("t1", "alice", all = false).isEmpty())
        val empty = scopes.scopesFor("t1", "alice", all = true).single()
        assertEquals(0, empty.memberCount)
        assertNull(empty.envelope)
        assertEquals(1, scopes.scopesFor("t2", "alice", all = false).single().memberCount)
    }
}
