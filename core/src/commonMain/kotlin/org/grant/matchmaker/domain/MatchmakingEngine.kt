package org.grant.matchmaker.domain

import kotlin.math.abs
import kotlin.random.Random

object MatchmakingEngine {

    private fun makePair(p1: Player, p2: Player): Pair<String, String> {
        return if (p1.id < p2.id) Pair(p1.id, p2.id) else Pair(p2.id, p1.id)
    }

    /**
     * Evaluates how well [config] groups players into [doublesCourts] (4 players each)
     * and [singlesCourts] (2 players each) to equalize total court-sharing interactions
     * (counting playing WITH and playing AGAINST equally).
     */
    internal fun calculateCourtGroupingScore(
        config: List<Player>,
        doublesCourts: Int,
        singlesCourts: Int,
        sharedCounts: Map<Pair<String, String>, Int>
    ): Long {
        var score = 0L
        var pIdx = 0

        repeat(doublesCourts) {
            for (i in 0 until 4) {
                for (j in i + 1 until 4) {
                    val count = (sharedCounts[makePair(config[pIdx + i], config[pIdx + j])] ?: 0).toLong()
                    score += count * count
                }
            }
            pIdx += 4
        }

        repeat(singlesCourts) {
            val count = (sharedCounts[makePair(config[pIdx], config[pIdx + 1])] ?: 0).toLong()
            score += count * count
            pIdx += 2
        }

        return score
    }

    /**
     * Stage 3: Given a court group of 2 (singles) or 4 (doubles) players, builds a [Match].
     * For doubles, evaluates all 3 unique 2v2 team splits and selects the one that:
     * 1. Minimizes |team1.totalSkill - team2.totalSkill|
     * 2. Breaks equal-skill ties by minimizing repeat partnerships (partnerCount^2)
     * 3. Breaks any remaining exact ties randomly
     */
    internal fun buildBalancedMatch(
        group: List<Player>,
        courtNumber: Int,
        partnerCounts: Map<Pair<String, String>, Int>
    ): Match {
        if (group.size == 2) {
            return Match(Team(group[0]), Team(group[1]), courtNumber)
        }
        require(group.size == 4) { "Court group must have 2 or 4 players, got ${group.size}" }

        val (p1, p2, p3, p4) = group
        val candidateSplits = listOf(
            Pair(Team(p1, p2), Team(p3, p4)),
            Pair(Team(p1, p3), Team(p2, p4)),
            Pair(Team(p1, p4), Team(p2, p3))
        ).shuffled()

        val bestSplit = candidateSplits.minWith(
            compareBy<Pair<Team, Team>> { (t1, t2) ->
                abs(t1.totalSkill - t2.totalSkill)
            }.thenBy { (t1, t2) ->
                val c1 = (partnerCounts[makePair(t1.player1, t1.player2!!)] ?: 0).toLong()
                val c2 = (partnerCounts[makePair(t2.player1, t2.player2!!)] ?: 0).toLong()
                c1 * c1 + c2 * c2
            }
        )

        return Match(bestSplit.first, bestSplit.second, courtNumber)
    }

    fun generateNextRound(session: SessionState): Round {
        val activePlayers = session.players.filter { it.id !in session.pausedPlayers }
        val pausedPlayersList = session.players.filter { it.id in session.pausedPlayers }

        if (activePlayers.isEmpty() || session.courts <= 0) {
            return Round(emptyList(), session.players)
        }

        var remaining = activePlayers.size
        var courtsLeft = session.courts
        var doublesCourts = 0
        var singlesCourts = 0
        while (remaining >= 4 && courtsLeft > 0) {
            doublesCourts++
            remaining -= 4
            courtsLeft--
        }
        while (remaining >= 2 && courtsLeft > 0) {
            singlesCourts++
            remaining -= 2
            courtsLeft--
        }

        val playersPlaying = doublesCourts * 4 + singlesCourts * 2
        if (playersPlaying == 0) {
            return Round(emptyList(), session.players)
        }

        // =========================================================================
        // STAGE 1: Hard Roster Selection (Equal Play Time & Anti-Consecutive Sit-Out)
        // =========================================================================
        val effectivePlayCounts = session.effectivePlayCounts()
        val consecutiveSitOuts = session.consecutiveSitOutsById()
        val totalSitOuts = session.sitOutCountsById()

        val priorityComparator = compareBy<Player> { effectivePlayCounts[it] ?: 0 }
            .thenByDescending { consecutiveSitOuts[it.id] ?: 0 }
            .thenByDescending { totalSitOuts[it.id] ?: 0 }

        val prioritized = activePlayers.shuffled().sortedWith(priorityComparator)
        val playingPlayers = prioritized.take(playersPlaying)
        val sittingOut = pausedPlayersList + prioritized.drop(playersPlaying)

        // =========================================================================
        // STAGE 2: Group Playing Players into Courts (BALANCED vs. MIN_MAX)
        // =========================================================================
        val groupedConfig: List<Player> = when (session.matchmakingMode) {
            MatchmakingMode.MIN_MAX -> {
                // Skill-tiered courts: highest-skill players on Court 1 down to lowest-skill on the last court
                playingPlayers.shuffled().sortedByDescending { it.skill }
            }
            MatchmakingMode.BALANCED -> {
                val totalCourtsUsed = doublesCourts + singlesCourts
                if (totalCourtsUsed <= 1) {
                    playingPlayers
                } else {
                    val sharedCounts = session.sharedCourtCountsById()
                    var bestConfig = playingPlayers.toMutableList()
                    var bestScore = calculateCourtGroupingScore(bestConfig, doublesCourts, singlesCourts, sharedCounts)

                    val numRestarts = maxOf(60, playingPlayers.size * 4)
                    val iterationsPerRestart = maxOf(1000, playingPlayers.size * 100)

                    // Precompute court index for each position so we only swap across different courts
                    val courtOfIndex = IntArray(playersPlaying)
                    var idx = 0
                    var cIdx = 0
                    repeat(doublesCourts) {
                        repeat(4) { courtOfIndex[idx++] = cIdx }
                        cIdx++
                    }
                    repeat(singlesCourts) {
                        repeat(2) { courtOfIndex[idx++] = cIdx }
                        cIdx++
                    }

                    for (r in 0 until numRestarts) {
                        val currentConfig = playingPlayers.shuffled().toMutableList()
                        var currentScore = calculateCourtGroupingScore(currentConfig, doublesCourts, singlesCourts, sharedCounts)

                        if (currentScore < bestScore) {
                            bestScore = currentScore
                            bestConfig = currentConfig.toMutableList()
                        }

                        if (bestScore == 0L) break

                        for (i in 0 until iterationsPerRestart) {
                            val idx1 = Random.nextInt(playersPlaying)
                            val idx2 = Random.nextInt(playersPlaying)
                            if (courtOfIndex[idx1] != courtOfIndex[idx2]) {
                                val temp = currentConfig[idx1]
                                currentConfig[idx1] = currentConfig[idx2]
                                currentConfig[idx2] = temp

                                val newScore = calculateCourtGroupingScore(currentConfig, doublesCourts, singlesCourts, sharedCounts)
                                if (newScore <= currentScore) {
                                    currentScore = newScore
                                    if (newScore < bestScore) {
                                        bestScore = newScore
                                        bestConfig = currentConfig.toMutableList()
                                    }
                                    if (bestScore == 0L) break
                                } else {
                                    currentConfig[idx2] = currentConfig[idx1]
                                    currentConfig[idx1] = temp
                                }
                            }
                        }
                    }
                    bestConfig
                }
            }
        }

        // =========================================================================
        // STAGE 3: Assign Skill-Balanced Teams Within Each Court
        // =========================================================================
        val partnerCounts = session.partnerCountsById()
        val matches = mutableListOf<Match>()
        var courtNum = 1
        var pIdx = 0

        repeat(doublesCourts) {
            val group = groupedConfig.subList(pIdx, pIdx + 4)
            matches.add(buildBalancedMatch(group, courtNum, partnerCounts))
            pIdx += 4
            courtNum++
        }

        repeat(singlesCourts) {
            val group = groupedConfig.subList(pIdx, pIdx + 2)
            matches.add(buildBalancedMatch(group, courtNum, partnerCounts))
            pIdx += 2
            courtNum++
        }

        return Round(matches, sittingOut)
    }
}
