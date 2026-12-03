package org.grant.matchmaker.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MatchmakingTest {

    @Test
    fun equalCourtTimeInvariantAcrossRoundsAndLateArrivals() {
        for (mode in MatchmakingMode.entries) {
            val initialPlayers = (1..6).map { i ->
                Player(id = "p$i", name = "Player $i", skill = (i % 5) + 1)
            }
            var state = SessionState(players = initialPlayers, courts = 1, matchmakingMode = mode)

            // Simulate 4 rounds with 6 active players on 1 court (4 play, 2 sit out each round)
            repeat(4) {
                val round = MatchmakingEngine.generateNextRound(state)
                state = state.copy(history = state.history + round)

                val effective = state.effectivePlayCounts()
                val maxPlayed = effective.values.maxOrNull() ?: 0
                val minPlayed = effective.values.minOrNull() ?: 0
                assertTrue(
                    maxPlayed - minPlayed <= 1,
                    "[$mode] Effective play count spread exceeded 1: max=$maxPlayed, min=$minPlayed"
                )
            }

            // Now add a late arrival mid-session after 4 rounds
            state = state.addPlayerMidSession(name = "Late Arrival", skill = 3, id = "p_late")
            val latePlayer = state.players.first { it.id == "p_late" }

            assertEquals(0, state.timesPlayed(latePlayer))
            assertTrue((state.playCountOffsets["p_late"] ?: 0) >= 2)

            repeat(4) {
                val round = MatchmakingEngine.generateNextRound(state)
                state = state.copy(history = state.history + round)

                val effective = state.effectivePlayCounts()
                val maxPlayed = effective.values.maxOrNull() ?: 0
                val minPlayed = effective.values.minOrNull() ?: 0
                assertTrue(
                    maxPlayed - minPlayed <= 1,
                    "[$mode] Effective play count spread after late arrival exceeded 1: max=$maxPlayed, min=$minPlayed"
                )
            }
        }
    }

    @Test
    fun noBackToBackSitOutsInvariantInBothModes() {
        for (mode in MatchmakingMode.entries) {
            // 7 players with skewed skills on 1 court (4 play, 3 sit out each round)
            val players = listOf(
                Player(id = "p1", name = "P1", skill = 5),
                Player(id = "p2", name = "P2", skill = 5),
                Player(id = "p3", name = "P3", skill = 4),
                Player(id = "p4", name = "P4", skill = 3),
                Player(id = "p5", name = "P5", skill = 2),
                Player(id = "p6", name = "P6", skill = 1),
                Player(id = "p7", name = "P7", skill = 1)
            )
            var state = SessionState(players = players, courts = 1, matchmakingMode = mode)

            repeat(12) { roundIdx ->
                val round = MatchmakingEngine.generateNextRound(state)
                val prevSittingIds = state.history.lastOrNull()?.sittingOut?.map { it.id }?.toSet() ?: emptySet()
                val currentSittingIds = round.sittingOut.map { it.id }.toSet()

                val repeatedSitOuts = prevSittingIds.intersect(currentSittingIds)
                assertTrue(
                    repeatedSitOuts.isEmpty(),
                    "[$mode] Players sat out twice in a row on round ${roundIdx + 1}: $repeatedSitOuts"
                )

                state = state.copy(history = state.history + round)
            }
        }
    }

    @Test
    fun balancedModeEqualizesSharedCourtVarietyAcrossMultipleCourts() {
        // 8 players with skewed skills on 2 courts across 7 rounds
        val players = listOf(
            Player(id = "p1", name = "P1", skill = 5),
            Player(id = "p2", name = "P2", skill = 5),
            Player(id = "p3", name = "P3", skill = 5),
            Player(id = "p4", name = "P4", skill = 5),
            Player(id = "p5", name = "P5", skill = 1),
            Player(id = "p6", name = "P6", skill = 1),
            Player(id = "p7", name = "P7", skill = 1),
            Player(id = "p8", name = "P8", skill = 1)
        )
        var state = SessionState(players = players, courts = 2, matchmakingMode = MatchmakingMode.BALANCED)

        repeat(7) {
            val round = MatchmakingEngine.generateNextRound(state)
            state = state.copy(history = state.history + round)
        }

        // Every pair of players must have shared a court at least once (proving skill doesn't segregate players)
        val shared = state.sharedCourtCountsById()
        for (i in players.indices) {
            for (j in i + 1 until players.size) {
                val id1 = players[i].id
                val id2 = players[j].id
                val pair = if (id1 < id2) Pair(id1, id2) else Pair(id2, id1)
                val count = shared[pair] ?: 0
                assertTrue(
                    count >= 1,
                    "Expected ${players[i].name} and ${players[j].name} to share a court at least once in 7 rounds"
                )
            }
        }
    }

    @Test
    fun minMaxModeCreatesSkillTieredCourtsWithBalancedTeams() {
        val players = listOf(
            Player(id = "p1", name = "Top1", skill = 5),
            Player(id = "p2", name = "Top2", skill = 5),
            Player(id = "p3", name = "High1", skill = 4),
            Player(id = "p4", name = "High2", skill = 4),
            Player(id = "p5", name = "Low1", skill = 2),
            Player(id = "p6", name = "Low2", skill = 2),
            Player(id = "p7", name = "Bot1", skill = 1),
            Player(id = "p8", name = "Bot2", skill = 1)
        )
        val state = SessionState(players = players, courts = 2, matchmakingMode = MatchmakingMode.MIN_MAX)

        val round = MatchmakingEngine.generateNextRound(state)
        assertEquals(2, round.matches.size)

        val court1 = round.matches.first { it.courtNumber == 1 }
        val court2 = round.matches.first { it.courtNumber == 2 }

        // Court 1 must have the 4 highest-skill players {5, 5, 4, 4}, split into balanced teams (5+4 = 9 vs 5+4 = 9)
        assertEquals(listOf(4, 4, 5, 5), court1.players.map { it.skill }.sorted())
        assertEquals(9, court1.team1.totalSkill)
        assertEquals(9, court1.team2.totalSkill)

        // Court 2 must have the 4 lowest-skill players {2, 2, 1, 1}, split into balanced teams (2+1 = 3 vs 2+1 = 3)
        assertEquals(listOf(1, 1, 2, 2), court2.players.map { it.skill }.sorted())
        assertEquals(3, court2.team1.totalSkill)
        assertEquals(3, court2.team2.totalSkill)
    }

    @Test
    fun teamSplitBreaksSkillTiesUsingPartnerHistory() {
        val h1 = Player(id = "h1", name = "High 1", skill = 5)
        val h2 = Player(id = "h2", name = "High 2", skill = 5)
        val l1 = Player(id = "l1", name = "Low 1", skill = 1)
        val l2 = Player(id = "l2", name = "Low 2", skill = 1)

        // Round 1: (h1, l1) vs (h2, l2) — skill 6 vs 6
        val round1 = Round(
            matches = listOf(Match(Team(h1, l1), Team(h2, l2), courtNumber = 1)),
            sittingOut = emptyList()
        )
        val state = SessionState(
            players = listOf(h1, h2, l1, l2),
            courts = 1,
            history = listOf(round1),
            matchmakingMode = MatchmakingMode.BALANCED
        )

        // Round 2: must still be 6 vs 6, but swap partners to (h1, l2) vs (h2, l1) to avoid repeat partners
        val round2 = MatchmakingEngine.generateNextRound(state)
        val match2 = round2.matches.first()
        assertEquals(6, match2.team1.totalSkill)
        assertEquals(6, match2.team2.totalSkill)

        val t1Ids = match2.team1.players.map { it.id }.toSet()
        val t2Ids = match2.team2.players.map { it.id }.toSet()
        val expectedSplit = setOf(setOf("h1", "l2"), setOf("h2", "l1"))
        assertEquals(expectedSplit, setOf(t1Ids, t2Ids))
    }

    @Test
    fun pausedPlayerIsolationInvariant() {
        val players = (1..6).map { i -> Player(id = "p$i", name = "Player $i", skill = 3) }
        val pausedIds = setOf("p2", "p5")
        for (mode in MatchmakingMode.entries) {
            val state = SessionState(
                players = players,
                courts = 1,
                pausedPlayers = pausedIds,
                matchmakingMode = mode
            )

            repeat(5) {
                val round = MatchmakingEngine.generateNextRound(state)
                val playingIds = round.matches.flatMap { it.players }.map { it.id }.toSet()
                val sittingIds = round.sittingOut.map { it.id }.toSet()

                for (pausedId in pausedIds) {
                    assertFalse(pausedId in playingIds, "[$mode] Paused player $pausedId was scheduled into a match")
                    assertTrue(pausedId in sittingIds, "[$mode] Paused player $pausedId was missing from sittingOut")
                }
            }
        }
    }

    @Test
    fun persistenceRoundTripInvariant() {
        val p1 = Player(id = "id-1", name = "Alice: The Great, Jr.", skill = 5)
        val p2 = Player(id = "id-2", name = "Bob | Builder ~ 100%", skill = 2)
        val p3 = Player(id = "id-3", name = "Charlie", skill = 4)
        val p4 = Player(id = "id-4", name = "Dana", skill = 1)
        val p5 = Player(id = "id-5", name = "Eve (Late)", skill = 3)

        val round1 = Round(
            matches = listOf(
                Match(
                    team1 = Team(p1, p4),
                    team2 = Team(p2, p3),
                    courtNumber = 1
                )
            ),
            sittingOut = listOf(p5)
        )

        val original = SessionState(
            players = listOf(p1, p2, p3, p4, p5),
            courts = 2,
            history = listOf(round1),
            pausedPlayers = setOf("id-5"),
            playCountOffsets = mapOf("id-5" to 2),
            activeSlots = mapOf("1_t1_p1" to "id-1", "1_t2_p1" to "id-2"),
            isInMatchMode = true,
            matchmakingMode = MatchmakingMode.MIN_MAX
        )

        val encoded = SessionSerializer.serialize(original)
        val restored = SessionSerializer.deserialize(encoded)

        assertNotNull(restored)
        assertEquals(original, restored)
    }
}
