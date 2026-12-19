package club.xiaojiawei.hsscript.status

import java.nio.file.Files
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LiveMissingGameRecoveryPolicyTest {
    private val now = 1_000_000L

    private fun evidence(
        identityMatches: Boolean = true,
        heartbeatAgeMs: Long = 1_000L,
        runningIntent: Boolean = true,
        working: Boolean = true,
        paused: Boolean = false,
        gameAlive: Boolean = false,
        activeGame: Boolean = false,
        activeMatchmaking: Boolean = false,
        terminalState: Boolean = false,
        startupChainActive: Boolean = false,
        nowMs: Long = now,
    ) = LiveMissingGameRecoveryPolicy.Evidence(
        identityMatches, heartbeatAgeMs, runningIntent, working, paused, gameAlive,
        activeGame, activeMatchmaking, terminalState, startupChainActive, nowMs,
    )

    @Test
    fun `terminal cleanup fence is released only for a proven missing client with no active game or matchmaking`() {
        fun shouldRelease(
            gameAlive: Boolean = false,
            activeGame: Boolean = false,
            activeMatchmaking: Boolean = false,
            terminalProof: Boolean = true,
        ) = LiveMissingGameRecoveryPolicy.shouldReleaseTerminalCleanupFence(
            terminalCleanupPending = true,
            gameAlive = gameAlive,
            activeGame = activeGame,
            activeMatchmaking = activeMatchmaking,
            authoritativeTerminalProof = terminalProof,
        )

        assertTrue(shouldRelease(), "complete FINAL_GAMEOVER proof and no client/queue must release stale result cleanup")
        assertFalse(shouldRelease(gameAlive = true))
        assertFalse(shouldRelease(activeGame = true))
        assertFalse(shouldRelease(activeMatchmaking = true), "a live queue remains protected")
        assertFalse(shouldRelease(terminalProof = false))
        assertFalse(
            LiveMissingGameRecoveryPolicy.shouldReleaseTerminalCleanupFence(
                terminalCleanupPending = false,
                gameAlive = false,
                activeGame = false,
                activeMatchmaking = false,
                authoritativeTerminalProof = true,
            ),
        )
        assertFalse(LiveMissingGameRecoveryPolicy.mayRecoverPastReplaceCard(phaseIsReplaceCard = true, authoritativeTerminalProof = false))
        assertTrue(LiveMissingGameRecoveryPolicy.mayRecoverPastReplaceCard(phaseIsReplaceCard = true, authoritativeTerminalProof = true))
        assertTrue(LiveMissingGameRecoveryPolicy.mayRecoverPastReplaceCard(phaseIsReplaceCard = false, authoritativeTerminalProof = false))
    }

    @Test
    fun `accepted terminal capability ends stale missing-client phase and screen waits`() {
        val fixture = requireNotNull(
            javaClass.getResourceAsStream("/offline-ocr/result-flow/rc-v705-terminal-recovery/incident-evidence.txt"),
        ).bufferedReader().use { it.readText() }
        assertTrue(fixture.contains("incidentA.powerLogCurrentSession=false"))
        assertTrue(fixture.contains("incidentA.terminalCleanupPending=true"))
        assertTrue(LiveMissingGameRecoveryPolicy.shouldWaitForMissingGameEvidence(
            gameAlive = false,
            activeGame = true,
            activeMatchmaking = true,
            terminalState = true,
            recentMatchmakingIntent = true,
            authoritativeTerminalProof = true,
        ).not(), "already accepted same-game terminal cleanup is durable after its process/log binding disappears")
        assertTrue(LiveMissingGameRecoveryPolicy.shouldWaitForMissingGameEvidence(
            gameAlive = false,
            activeGame = true,
            activeMatchmaking = true,
            terminalState = true,
            recentMatchmakingIntent = true,
            authoritativeTerminalProof = false,
        ), "unproven missing-process and queue evidence remains fail-closed")
        val recovered = LiveMissingGameRecoveryPolicy.evaluate(
            LiveMissingGameRecoveryPolicy.State(
                missingSinceMs = now - LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS,
            ),
            evidence(
                activeGame = true,
                activeMatchmaking = true,
                terminalState = true,
                nowMs = now,
            ).copy(authoritativeTerminalProof = true, recentMatchmakingIntent = true),
        )
        assertEquals(
            LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN,
            recovered.decision,
            "after grace, durable same-game terminal proof lets the configured starter chain restore the client",
        )
        assertFalse(LiveMissingGameRecoveryPolicy.shouldWaitForMissingGameEvidence(
            gameAlive = true,
            activeGame = true,
            activeMatchmaking = true,
            terminalState = false,
            recentMatchmakingIntent = false,
            authoritativeTerminalProof = true,
        ), "this defer policy applies only after the exact process has exited")
    }

    @Test
    fun `matching fresh running session starts configured chain only after missing grace`() {
        val first = LiveMissingGameRecoveryPolicy.evaluate(LiveMissingGameRecoveryPolicy.State(), evidence())
        assertEquals(LiveMissingGameRecoveryPolicy.Decision.WAIT_MISSING_GAME_GRACE, first.decision)

        val oneMillisecondEarly = LiveMissingGameRecoveryPolicy.evaluate(
            first.state,
            evidence(nowMs = now + LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS - 1L),
        )
        assertEquals(
            LiveMissingGameRecoveryPolicy.Decision.WAIT_MISSING_GAME_GRACE,
            oneMillisecondEarly.decision,
            "the missing-game fallback must not fire at 119999ms",
        )

        val afterGrace = LiveMissingGameRecoveryPolicy.evaluate(
            first.state,
            evidence(nowMs = now + LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS),
        )
        assertEquals(
            LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN,
            afterGrace.decision,
            "the fallback becomes eligible exactly at 120000ms",
        )
    }

    @Test
    fun `fresh matchmaking visual vetoes missing-client restart but no-queue startup stays bounded`() {
        val first = LiveMissingGameRecoveryPolicy.evaluate(LiveMissingGameRecoveryPolicy.State(), evidence())
        val atGraceWithFreshSearch = LiveMissingGameRecoveryPolicy.evaluate(
            first.state,
            evidence(
                activeMatchmaking = true,
                nowMs = now + LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS,
            ).copy(recentMatchmakingIntent = true, freshMatchmakingVisual = true),
        )
        assertEquals(LiveMissingGameRecoveryPolicy.Decision.WAIT_ACTIVE_OR_TERMINAL, atGraceWithFreshSearch.decision)
        assertEquals(first.state.missingSinceMs, atGraceWithFreshSearch.state.missingSinceMs)

        val afterVisualEvidenceExpires = LiveMissingGameRecoveryPolicy.evaluate(
            atGraceWithFreshSearch.state,
            evidence(
                nowMs = now + LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS + 1L,
            ).copy(recentMatchmakingIntent = true),
        )
        assertEquals(
            LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN,
            afterVisualEvidenceExpires.decision,
            "without a fresh queue visual, absent-client startup recovery remains bounded",
        )
    }

    @Test
    fun `production restart seam is inert at 119999 and runs at 120000`() {
        val first = LiveMissingGameRecoveryPolicy.evaluate(
            LiveMissingGameRecoveryPolicy.State(),
            evidence(),
        )
        val events = mutableListOf<String>()
        val beforeThreshold = LiveMissingGameRecoveryPolicy.evaluate(
            first.state,
            evidence(nowMs = now + LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS - 1L),
        )
        assertEquals(
            LiveMissingGameRecoveryPolicy.Decision.WAIT_MISSING_GAME_GRACE,
            beforeThreshold.decision,
        )
        assertEquals(
            LiveMissingGameRecoveryDispatch.Result.NO_ACTION,
            LiveMissingGameRecoveryDispatch.restartToStartup(
                decision = beforeThreshold.decision,
                stillAuthorized = { true },
                recoverModeToStartup = { events += "mode-startup" },
                startConfiguredStarterChain = { events += "starter-chain" },
            ),
        )
        assertTrue(events.isEmpty(), "the production restart seam must not run before the exact threshold")

        val atThreshold = LiveMissingGameRecoveryPolicy.evaluate(
            first.state,
            evidence(nowMs = now + LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS),
        )
        assertEquals(
            LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN,
            atThreshold.decision,
        )
        assertEquals(
            LiveMissingGameRecoveryDispatch.Result.STARTER_CHAIN_DISPATCHED,
            LiveMissingGameRecoveryDispatch.restartToStartup(
                decision = atThreshold.decision,
                stillAuthorized = { true },
                recoverModeToStartup = { events += "mode-startup" },
                startConfiguredStarterChain = { events += "starter-chain" },
            ),
        )
        assertEquals(listOf("mode-startup", "starter-chain"), events)

        val recorded = LiveMissingGameRecoveryPolicy.recordDispatch(atThreshold.state, now)
        assertEquals(
            LiveMissingGameRecoveryPolicy.Decision.WAIT_MISSING_GAME_GRACE,
            LiveMissingGameRecoveryPolicy.evaluate(
                recorded,
                evidence(nowMs = now + LiveMissingGameRecoveryPolicy.RETRY_COOLDOWN_MS),
            ).decision,
            "the current generation remains quiet while the starter outcome is observed",
        )

        val newGenerationStart = now + 1L
        val newGeneration = LiveMissingGameRecoveryPolicy.evaluate(
            LiveMissingGameRecoveryPolicy.State(),
            evidence(nowMs = newGenerationStart),
        )
        assertEquals(
            LiveMissingGameRecoveryPolicy.Decision.WAIT_MISSING_GAME_GRACE,
            LiveMissingGameRecoveryPolicy.evaluate(
                newGeneration.state,
                evidence(nowMs = newGenerationStart +
                    LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS - 1L),
            ).decision,
        )
        assertEquals(
            LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN,
            LiveMissingGameRecoveryPolicy.evaluate(
                newGeneration.state,
                evidence(nowMs = newGenerationStart +
                    LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS),
            ).decision,
            "the restart completion callback must create a fresh 120s generation",
        )
    }

    @Test
    fun `Beta gets one attempt while the legacy Release Candidate budget remains three`() {
        val state = LiveMissingGameRecoveryPolicy.State(
            missingSinceMs = now - LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS,
        )
        val betaDecision = LiveMissingGameRecoveryPolicy.evaluate(
            state,
            evidence(),
            maxStarterChainAttempts = LiveMissingGameRecoveryPolicy.BETA_MAX_STARTER_CHAIN_ATTEMPTS,
        )
        assertEquals(
            LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN,
            betaDecision.decision,
        )
        val betaRecorded = LiveMissingGameRecoveryPolicy.recordDispatch(betaDecision.state, now)
        assertEquals(
            LiveMissingGameRecoveryPolicy.Decision.EXHAUSTED,
            LiveMissingGameRecoveryPolicy.evaluate(
                betaRecorded,
                evidence(nowMs = now + LiveMissingGameRecoveryPolicy.RETRY_COOLDOWN_MS),
                maxStarterChainAttempts = LiveMissingGameRecoveryPolicy.BETA_MAX_STARTER_CHAIN_ATTEMPTS,
            ).decision,
        )

        var releaseCandidateState = state
        repeat(LiveMissingGameRecoveryPolicy.MAX_STARTER_CHAIN_ATTEMPTS) {
            val decision = LiveMissingGameRecoveryPolicy.evaluate(
                releaseCandidateState,
                evidence(nowMs = now + it * LiveMissingGameRecoveryPolicy.RETRY_COOLDOWN_MS),
            )
            assertEquals(
                LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN,
                decision.decision,
            )
            releaseCandidateState = LiveMissingGameRecoveryPolicy.recordDispatch(decision.state, now)
        }
    }

    @Test
    fun `two failed Beta no-client generations each reach a fresh 120 second restart`() {
        var state = BetaMissingGameGenerationAccounting.markStartupRequested(exactBetaChannel = true)
        var restartRequests = 0

        fun failGeneration(startMs: Long) {
            state = BetaMissingGameGenerationAccounting.acceptHandoff(state, startMs)
            assertEquals(0, state.attempts, "the initial handoff must not consume the forced-restart budget")
            val thresholdMs = startMs + LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS
            val decision = LiveMissingGameRecoveryPolicy.evaluate(
                state,
                evidence(nowMs = thresholdMs),
                maxStarterChainAttempts = LiveMissingGameRecoveryPolicy.BETA_MAX_STARTER_CHAIN_ATTEMPTS,
            )
            assertEquals(
                LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN,
                decision.decision,
            )
            state = LiveMissingGameRecoveryPolicy.recordDispatch(decision.state, thresholdMs)
            assertEquals(1, state.attempts)

            val restart = MissingGameRestartDispatch.dispatch(
                channel = "beta",
                stillAuthorized = { true },
                gameAlive = { false },
                requestRestart = { _, completion ->
                    restartRequests++
                    completion()
                    true
                },
                onRestartCompleted = {
                    state = BetaMissingGameGenerationAccounting.markStartupRequested(exactBetaChannel = true)
                },
            )
            assertEquals(MissingGameRestartDispatch.Result.RESTART_REQUESTED, restart)
        }

        failGeneration(1L)
        assertEquals(1, restartRequests)
        failGeneration(1L + LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS + 1L)
        assertEquals(2, restartRequests, "a failed first launch must re-arm one fresh Beta 120-second cycle")

        var suppressedState = BetaMissingGameGenerationAccounting.markStartupRequested(exactBetaChannel = true)
        suppressedState = BetaMissingGameGenerationAccounting.acceptHandoff(suppressedState, 500_000L)
        val suppressedThreshold = 500_000L + LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS
        val suppressedDecision = LiveMissingGameRecoveryPolicy.evaluate(
            suppressedState,
            evidence(nowMs = suppressedThreshold),
            maxStarterChainAttempts = LiveMissingGameRecoveryPolicy.BETA_MAX_STARTER_CHAIN_ATTEMPTS,
        )
        suppressedState = LiveMissingGameRecoveryPolicy.recordDispatch(
            suppressedDecision.state,
            suppressedThreshold,
        )
        var suppressedRearm = 0
        val suppressedRestart = MissingGameRestartDispatch.dispatch(
            channel = "beta",
            stillAuthorized = { true },
            gameAlive = { false },
            requestRestart = { _, _ -> false },
            onRestartCompleted = {
                suppressedRearm++
                suppressedState = BetaMissingGameGenerationAccounting.markStartupRequested(exactBetaChannel = true)
            },
        )
        assertEquals(MissingGameRestartDispatch.Result.BLOCKED, suppressedRestart)
        assertEquals(0, suppressedRearm, "Core suppression must not create a fresh generation")
        assertEquals(
            LiveMissingGameRecoveryPolicy.Decision.EXHAUSTED,
            LiveMissingGameRecoveryPolicy.evaluate(
                suppressedState,
                evidence(nowMs = suppressedThreshold + LiveMissingGameRecoveryPolicy.RETRY_COOLDOWN_MS),
                maxStarterChainAttempts = LiveMissingGameRecoveryPolicy.BETA_MAX_STARTER_CHAIN_ATTEMPTS,
            ).decision,
            "a suppressed Core restart must fail closed instead of issuing a duplicate request",
        )
    }

    @Test
    fun `first Beta handoff replaces an earlier monitor baseline but later handoffs retain it`() {
        val handoffAtMs = 2_000_000L
        val monitorBaseline = handoffAtMs - 30_000L
        val freshGeneration = LiveMissingGameRecoveryPolicy.State(
            missingSinceMs = monitorBaseline,
            initialHandoffPending = true,
        )

        val accepted = BetaMissingGameGenerationAccounting.acceptHandoff(
            freshGeneration,
            handoffAtMs,
        )
        assertEquals(
            handoffAtMs,
            accepted.missingSinceMs,
            "the first authoritative startup transport must own the deadline baseline",
        )
        assertFalse(accepted.initialHandoffPending)

        val laterHandoffAtMs = handoffAtMs + 30_000L
        val later = BetaMissingGameGenerationAccounting.acceptHandoff(
            accepted,
            laterHandoffAtMs,
        )
        assertEquals(
            handoffAtMs,
            later.missingSinceMs,
            "a retry in the same generation must not move the no-client deadline",
        )
    }

    @Test
    fun `armed Beta pre-session deadline survives live process before first Power log bytes but not active fences`() {
        val state = LiveMissingGameRecoveryPolicy.State(missingSinceMs = now)
        fun retain(
            currentSessionPowerLog: Boolean = true,
            powerLogLength: Long = 0L,
            activeGame: Boolean = false,
            activeMatchmaking: Boolean = false,
            terminalState: Boolean = false,
            terminalProof: Boolean = false,
        ) = LiveMissingGameRecoveryPolicy.shouldRetainArmedPreSessionDeadline(
            exactBetaChannel = true,
            state = state,
            gameProcessAlive = true,
            currentSessionPowerLog = currentSessionPowerLog,
            powerLogLength = powerLogLength,
            activeGame = activeGame,
            activeMatchmaking = activeMatchmaking,
            terminalState = terminalState,
            authoritativeTerminalProof = terminalProof,
        )

        assertTrue(retain(), "the exact Beta process may be alive before its first Power.log bytes")
        assertTrue(retain(currentSessionPowerLog = false, powerLogLength = 0L))
        assertFalse(retain(powerLogLength = 1L), "non-empty current-session evidence supersedes startup deadline")
        assertFalse(retain(activeGame = true))
        assertFalse(retain(activeMatchmaking = true))
        assertFalse(retain(terminalState = true))
        assertFalse(retain(terminalProof = true))
        assertFalse(
            LiveMissingGameRecoveryPolicy.shouldRetainArmedPreSessionDeadline(
                exactBetaChannel = false,
                state = state,
                gameProcessAlive = true,
                currentSessionPowerLog = true,
                powerLogLength = 0L,
                activeGame = false,
                activeMatchmaking = false,
                terminalState = false,
                authoritativeTerminalProof = false,
            ),
            "RC must retain its legacy state semantics",
        )
    }

    @Test
    fun `stale matchmaking latch cannot hold recovery after absent client grace`() {
        val first = LiveMissingGameRecoveryPolicy.evaluate(
            LiveMissingGameRecoveryPolicy.State(),
            evidence(activeMatchmaking = true).copy(recentMatchmakingIntent = true),
        )
        assertEquals(LiveMissingGameRecoveryPolicy.Decision.WAIT_MISSING_GAME_GRACE, first.decision)
        val afterGrace = LiveMissingGameRecoveryPolicy.evaluate(
            first.state,
            evidence(
                activeMatchmaking = true,
                activeGame = true,
                terminalState = true,
                nowMs = now + LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS,
            ).copy(recentMatchmakingIntent = true),
        )
        assertEquals(LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN, afterGrace.decision)
        assertEquals(
            LiveMissingGameRecoveryPolicy.Decision.WAIT_ACTIVE_OR_TERMINAL,
            LiveMissingGameRecoveryPolicy.evaluate(
                first.state,
                evidence(gameAlive = true, activeMatchmaking = true,
                    nowMs = now + LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS),
            ).decision,
            "a live queued Hearthstone process remains protected",
        )
    }

    @Test
    fun `active game queue terminal F2 and untrusted heartbeat suppress recovery`() {
        val suppressions = listOf(
            evidence(gameAlive = true, activeGame = true),
            evidence(gameAlive = true, activeMatchmaking = true),
            evidence(gameAlive = true, terminalState = true),
            evidence(paused = true),
            evidence(working = false),
            evidence(identityMatches = false),
            evidence(heartbeatAgeMs = GuardianRunStateReader.MAX_HEARTBEAT_AGE_MS + 1),
        )
        suppressions.forEach { input ->
            val result = LiveMissingGameRecoveryPolicy.evaluate(LiveMissingGameRecoveryPolicy.State(), input)
            assertFalse(result.decision == LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN)
            assertEquals(LiveMissingGameRecoveryPolicy.State(), result.state)
        }
        assertEquals(
            LiveMissingGameRecoveryPolicy.Decision.WAIT_ACTIVE_OR_TERMINAL,
            LiveMissingGameRecoveryPolicy.evaluate(LiveMissingGameRecoveryPolicy.State(), evidence(gameAlive = true)).decision,
        )
    }

    @Test
    fun `complete current game terminal proof releases stale queue and terminal latches for restart`() {
        val state = LiveMissingGameRecoveryPolicy.State(
            missingSinceMs = now - LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS,
        )
        val result = LiveMissingGameRecoveryPolicy.evaluate(
            state,
            evidence(terminalState = true).copy(
                authoritativeTerminalProof = true,
                recentMatchmakingIntent = true,
            ),
        )
        assertEquals(LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN, result.decision)
        assertEquals(state.missingSinceMs, result.state.missingSinceMs)

        var modeRecoveryCalls = 0
        var starterCalls = 0
        var mode = "GAMEPLAY"
        val workingIntent = true
        val dispatched = LiveMissingGameRecoveryDispatch.dispatch(
            decision = result.decision,
            stillAuthorized = { true },
            recoverModeToStartup = {
                modeRecoveryCalls++
                mode = "STARTUP"
            },
            startConfiguredStarterChain = {
                starterCalls++
                assertTrue(workingIntent, "recovery preserves the running schedule intent")
            },
        )
        assertEquals(LiveMissingGameRecoveryDispatch.Result.STARTER_CHAIN_DISPATCHED, dispatched)
        assertEquals(1, modeRecoveryCalls)
        assertEquals(1, starterCalls)
        assertEquals("STARTUP", mode, "the stale GAMEPLAY mode is reconciled before relaunch")

        val liveClientStillBlocks = LiveMissingGameRecoveryPolicy.evaluate(
            state,
            evidence(gameAlive = true, activeGame = true, terminalState = true)
                .copy(authoritativeTerminalProof = true),
        )
        assertEquals(LiveMissingGameRecoveryPolicy.Decision.WAIT_ACTIVE_OR_TERMINAL, liveClientStillBlocks.decision)

        val liveQueueStillBlocks = LiveMissingGameRecoveryPolicy.evaluate(
            state,
            evidence(gameAlive = true, activeMatchmaking = true, terminalState = true).copy(
                authoritativeTerminalProof = true,
                recentMatchmakingIntent = true,
            ),
        )
        assertEquals(LiveMissingGameRecoveryPolicy.Decision.WAIT_ACTIVE_OR_TERMINAL, liveQueueStillBlocks.decision)

        val unknownWithoutTerminalProof = LiveMissingGameRecoveryPolicy.evaluate(
            state,
            evidence(terminalState = true).copy(recentMatchmakingIntent = true),
        )
        assertEquals(LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN, unknownWithoutTerminalProof.decision)
    }

    @Test
    fun `startup chain activity postpones only before missing-game grace`() {
        val beforeGrace = LiveMissingGameRecoveryPolicy.evaluate(
            LiveMissingGameRecoveryPolicy.State(
                missingSinceMs = now - LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS + 1L,
            ),
            evidence(startupChainActive = true),
            allowStartupChainRecoveryAfterMissingGrace = true,
        )
        assertEquals(LiveMissingGameRecoveryPolicy.Decision.WAIT_STARTUP_CHAIN, beforeGrace.decision)

        val atGrace = LiveMissingGameRecoveryPolicy.evaluate(
            LiveMissingGameRecoveryPolicy.State(
                missingSinceMs = now - LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS,
            ),
            evidence(startupChainActive = true),
            allowStartupChainRecoveryAfterMissingGrace = true,
        )
        assertEquals(
            LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN,
            atGrace.decision,
            "repeated starter attempts must not defer the authorized no-client recovery beyond 120000ms",
        )
    }

    @Test
    fun `legacy callers still defer active startup chain after missing grace`() {
        val result = LiveMissingGameRecoveryPolicy.evaluate(
            LiveMissingGameRecoveryPolicy.State(missingSinceMs = now - 300_000L),
            evidence(startupChainActive = true),
        )
        assertEquals(LiveMissingGameRecoveryPolicy.Decision.WAIT_STARTUP_CHAIN, result.decision)
    }

    @Test
    fun `retry cooldown and attempt budget are bounded`() {
        var state = LiveMissingGameRecoveryPolicy.State(missingSinceMs = now - 300_000L)
        repeat(LiveMissingGameRecoveryPolicy.MAX_STARTER_CHAIN_ATTEMPTS) { index ->
            val dispatchAt = now + index * LiveMissingGameRecoveryPolicy.RETRY_COOLDOWN_MS
            val decision = LiveMissingGameRecoveryPolicy.evaluate(state, evidence(nowMs = dispatchAt))
            assertEquals(LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN, decision.decision)
            state = LiveMissingGameRecoveryPolicy.recordDispatch(decision.state, dispatchAt)
            if (index == 0) {
                assertEquals(
                    LiveMissingGameRecoveryPolicy.Decision.WAIT_RETRY_COOLDOWN,
                    LiveMissingGameRecoveryPolicy.evaluate(
                        state,
                        evidence(nowMs = dispatchAt + LiveMissingGameRecoveryPolicy.RETRY_COOLDOWN_MS - 1),
                    ).decision,
                )
            }
        }
        assertEquals(
            LiveMissingGameRecoveryPolicy.Decision.EXHAUSTED,
            LiveMissingGameRecoveryPolicy.evaluate(
                state,
                evidence(nowMs = state.lastAttemptAtMs + LiveMissingGameRecoveryPolicy.RETRY_COOLDOWN_MS),
            ).decision,
        )
        repeat(4) { index ->
            assertEquals(
                LiveMissingGameRecoveryPolicy.Decision.EXHAUSTED,
                LiveMissingGameRecoveryPolicy.evaluate(
                    state,
                    evidence(nowMs = state.lastAttemptAtMs +
                        (index + 2L) * LiveMissingGameRecoveryPolicy.RETRY_COOLDOWN_MS),
                ).decision,
                "an exhausted missing-game budget must not re-arm on later monitor ticks",
            )
        }
    }

    @Test
    fun `authorized missing-game decision advances retry state only after starter dispatch`() {
        val state = LiveMissingGameRecoveryPolicy.State(
            missingSinceMs = now - LiveMissingGameRecoveryPolicy.MISSING_GAME_GRACE_MS,
        )
        val evaluation = LiveMissingGameRecoveryPolicy.evaluate(state, evidence())
        assertEquals(
            LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN,
            evaluation.decision,
        )
        var modeRecoveryCalls = 0
        var starterCalls = 0
        val result = LiveMissingGameRecoveryDispatch.dispatch(
            decision = evaluation.decision,
            stillAuthorized = { true },
            recoverModeToStartup = { modeRecoveryCalls++ },
            startConfiguredStarterChain = {
                starterCalls++
            },
        )
        assertEquals(LiveMissingGameRecoveryDispatch.Result.STARTER_CHAIN_DISPATCHED, result)
        assertEquals(1, modeRecoveryCalls)
        assertEquals(1, starterCalls)
        val recorded = LiveMissingGameRecoveryPolicy.recordDispatch(evaluation.state, now)
        assertEquals(1, recorded.attempts)
        assertEquals(
            LiveMissingGameRecoveryPolicy.Decision.WAIT_RETRY_COOLDOWN,
            LiveMissingGameRecoveryPolicy.evaluate(
                recorded,
                evidence(nowMs = now + LiveMissingGameRecoveryPolicy.RETRY_COOLDOWN_MS - 1),
            ).decision,
            "a dispatched retry must advance cooldown; a log-only intent must not reset the budget",
        )
    }

    @Test
    fun `starter chain dispatch requires a still-authorized decision and invokes configured path`() {
        var modeRecoveryCalls = 0
        var starterChainCalls = 0
        val started = LiveMissingGameRecoveryDispatch.dispatch(
            decision = LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN,
            stillAuthorized = { true },
            recoverModeToStartup = { modeRecoveryCalls++ },
            startConfiguredStarterChain = { starterChainCalls++ },
        )
        assertEquals(LiveMissingGameRecoveryDispatch.Result.STARTER_CHAIN_DISPATCHED, started)
        assertEquals(1, modeRecoveryCalls)
        assertEquals(1, starterChainCalls)

        var authorizationChecks = 0
        val pausedBeforeActualDispatch = LiveMissingGameRecoveryDispatch.dispatch(
            decision = LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN,
            stillAuthorized = { ++authorizationChecks == 1 },
            recoverModeToStartup = { modeRecoveryCalls++ },
            startConfiguredStarterChain = { starterChainCalls++ },
        )
        assertEquals(LiveMissingGameRecoveryDispatch.Result.BLOCKED, pausedBeforeActualDispatch)
        assertEquals(1, starterChainCalls)
        assertEquals(2, authorizationChecks)

        val denied = LiveMissingGameRecoveryDispatch.dispatch(
            decision = LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN,
            stillAuthorized = { false },
            recoverModeToStartup = { modeRecoveryCalls++ },
            startConfiguredStarterChain = { starterChainCalls++ },
        )
        assertEquals(LiveMissingGameRecoveryDispatch.Result.BLOCKED, denied)
        assertEquals(1, starterChainCalls)
    }

    @Test
    fun `authorization loss after mode recovery prevents duplicate starter dispatch`() {
        var modeRecoveryCalls = 0
        var starterChainCalls = 0
        var authorized = true
        val result = LiveMissingGameRecoveryDispatch.dispatch(
            decision = LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN,
            stillAuthorized = {
                if (modeRecoveryCalls == 0) authorized else false
            },
            recoverModeToStartup = {
                modeRecoveryCalls++
                authorized = false
            },
            startConfiguredStarterChain = { starterChainCalls++ },
        )
        assertEquals(LiveMissingGameRecoveryDispatch.Result.BLOCKED, result)
        assertEquals(1, modeRecoveryCalls)
        assertEquals(0, starterChainCalls, "a changed pause/guardian/queue state must not start a second path")
    }

    @Test
    fun `Beta forced restart skips preflight mode mutation and reaches serialized starter boundary`() {
        var modeRecoveryCalls = 0
        var starterChainCalls = 0
        var authorized = true
        val result = LiveMissingGameRecoveryDispatch.restartToStartup(
            decision = LiveMissingGameRecoveryPolicy.Decision.START_CONFIGURED_STARTER_CHAIN,
            stillAuthorized = { authorized },
            recoverModeToStartup = {
                modeRecoveryCalls++
                authorized = false
            },
            recoverModeBeforeStarterChain = false,
            startConfiguredStarterChain = { starterChainCalls++ },
        )
        assertEquals(LiveMissingGameRecoveryDispatch.Result.STARTER_CHAIN_DISPATCHED, result)
        assertEquals(0, modeRecoveryCalls, "Beta Core restart owns the serialized mode reset")
        assertEquals(1, starterChainCalls, "the forced Beta path must reach the Core restart boundary once")
    }

    @Test
    fun `guardian state reader requires matching identity and fresh heartbeat`() {
        val path = Files.createTempFile("guardian-state-test", ".json")
        try {
            val start = Instant.parse("2026-10-26T10:00:00Z")
            val heartbeat = Instant.parse("2026-10-26T10:00:20Z")
            val now = Instant.parse("2026-10-26T10:00:25Z")
            Files.writeString(
                path,
                """{"pid":42,"processStartTimeUtc":"$start","deploymentId":"beta-1","intent":"RUNNING","working":true,"paused":false,"heartbeatAtUtc":"$heartbeat"}""",
            )
            val snapshot = GuardianRunStateReader.read(path, 42, start, "beta-1", now)
            assertNotNull(snapshot)
            assertTrue(snapshot!!.identityMatches)
            assertEquals(5_000L, snapshot.heartbeatAgeMs)
            assertEquals("RUNNING", snapshot.intent)

            val foreign = GuardianRunStateReader.read(path, 43, start, "beta-1", now)
            assertFalse(foreign!!.identityMatches)

            // Separator reconciliation: manifest/marker use "jar|hash16",
            // older app builds wrote "jar_hash16" in guardian-state.json.
            Files.writeString(
                path,
                """{"pid":42,"processStartTimeUtc":"$start","deploymentId":"hs-script_v4.16.985.jar_0123456789abcdef","intent":"RUNNING","working":true,"paused":false,"heartbeatAtUtc":"$heartbeat"}""",
            )
            assertTrue(
                GuardianRunStateReader.read(
                    path, 42, start, "hs-script_v4.16.985.jar|0123456789abcdef", now,
                )!!.identityMatches,
                "underscore guardian state must match pipe manifest deployment ID",
            )
            assertFalse(
                GuardianRunStateReader.read(
                    path, 42, start, "hs-script_v4.16.985.jar|fedcba9876543210", now,
                )!!.identityMatches,
                "different hash must still mismatch",
            )
            assertTrue(DeploymentIdentity.matches("a.jar|0123", "a.jar_0123"))
            assertTrue(DeploymentIdentity.matches("a.jar_0123", "a.jar|0123"))
            assertFalse(DeploymentIdentity.matches("", "a.jar|0123"))
            assertFalse(DeploymentIdentity.matches("a.jar|0123", "b.jar|0123"))
            val stale = GuardianRunStateReader.read(
                path, 42, start, "beta-1", now.plusMillis(GuardianRunStateReader.MAX_HEARTBEAT_AGE_MS + 1),
            )
            assertTrue(stale!!.heartbeatAgeMs > GuardianRunStateReader.MAX_HEARTBEAT_AGE_MS)
        } finally {
            Files.deleteIfExists(path)
        }
    }
}
