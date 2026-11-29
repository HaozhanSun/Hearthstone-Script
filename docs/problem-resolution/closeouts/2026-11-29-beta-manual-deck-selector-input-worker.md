# Problem-resolution closeout

Issue: Beta manual Casual selector refuses the configured Pirate Warrior deck
Date: 2026-11-29
Status: OPEN — source fix and offline integration regression pass; secretary-owned deployment and Casual game gates remain pending

Investigation and cause: PASS — Deployed v4.16.854 accepted the reserved CASUAL/Pirate Warrior lease and fresh deck-selection proof, then logged `DECK_SELECTION_RECOVERY_BLOCKED reason=deck-selection-input-not-accepted` without dispatching queue input. The permit was stored in `ThreadLocal`, while `MouseUtil.clickWithE2ERobot()` performs repeated final `ActionDispatchGate.allow()` checks on a long-lived E2E input worker. The worker therefore could not see the permit and failed closed before sending the page/slot click. The screenshot remaining on the Elemental Mage selection and the absence of gameplay Power.log bytes match a rejected selector click, not a matchmaking failure.

Fix: PASS — The short synchronous PAGE→SLOT permit now uses a single process-wide `AtomicReference` so the existing input worker can read the active transaction. The phase is volatile and remains single-use; the permit is removed in `finally`. Every worker-side action gate still rebuilds and validates the live Beta lease, configured strategy/slot, PID/HWND, fresh foreground deck proof, pause/work, session/game, queue, terminal, and rank fences. `matchmaking.start` remains behind its independent start proof.

Verification: PARTIAL — Beta reactor command `mvnw.cmd --% -pl hs-script-app -am -Pjvm -Djava.version=24 -Dbuild-channel=beta -Dtest=BetaManualTestDeckSelectionPermitTest,StartupInputReadinessTest,ActionDispatchGateTest,StartupDeckModeNavigationIntegrationTest,ResultDeckSelectionStartProofPolicyTest -Dsurefire.failIfNoSpecifiedTests=false test` passed: 73 tests, zero failures/errors/skips. `BetaManualTestDeckSelectionPermitTest` uses the retained live Casual deck fixture and runs the PAGE/SLOT production consumer seam on separate input-worker threads. `BuildAndDeployVersion.Tests.ps1` and `git diff --check` passed. No deployment, runtime, or UI operation was performed; secretary owns release and online acceptance.

Future prevention: PASS — Do not put a scoped authorization needed by a long-lived executor exclusively in `ThreadLocal`. Keep transaction authority single-instance, time-limited, action-phased, and bound to current runtime identity; validate all safety fences again on the actual input worker immediately before dispatch.

Prevention enforcement: PASS — `BetaManualTestDeckSelectionPermitTest` verifies fixture-backed Casual proof followed by exactly PAGE then SLOT from a separate input worker, rejects Start and every stale/fenced context on that worker, and ensures the permit is cleared after the transaction.
