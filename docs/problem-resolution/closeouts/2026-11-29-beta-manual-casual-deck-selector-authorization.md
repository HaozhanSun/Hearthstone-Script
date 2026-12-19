# Problem-resolution closeout

Issue: Beta manual-test Casual start cannot select its configured deck before a session exists
Date: 2026-11-29
Status: OPEN — source fix and offline regressions pass; secretary-owned deployment and online E2E remain pending

Investigation and cause: PASS — `TournamentModeStrategy.selectDeck()` dispatches deck-page and deck-slot clicks as `matchmaking.select-deck`, while `StartupInputAuthorizationPolicy` intentionally does not authorize generic matchmaking input before session/menu readiness. The exact reserved Beta manual-test lease was consumed to request a run but did not authorize those two pre-session selection clicks. Existing `matchmaking.start` remains separately authorized only by the fresh enabled Start proof.

Fix: PASS — Added the exact action `matchmaking.manual-test.select-deck`, authorized only inside the synchronous deck-selection transaction after a current Beta manual-test lease is reserved for the configured Casual strategy. The permit binds request, strategy, expected slot, PID/HWND, fresh foreground-verified deck-page proof, and an eight-second lifetime. Dispatch rechecks pause/work, session/game, queue/recovery, terminal, and rank barriers. The selector exception does not authorize `matchmaking.start`; the existing deck-selection start permit remains required.

Verification: PARTIAL — `mvnw.cmd --% -pl hs-script-app -am -Dtest=BetaManualTestDeckSelectionPermitTest,StartupInputReadinessTest -Dsurefire.failIfNoSpecifiedTests=false test` passed: 16 tests, zero failures. `git diff --check` passed. No deployment, process restart, or online E2E was performed because the task scope explicitly limits this worker to source changes; the secretary owns release and online acceptance, so the task remains open.

Future prevention: PASS — Keep this pre-session exception as a dedicated exact action whose authority is issued only by the reserved manual-test transaction; do not broaden generic `matchmaking.*` startup authorization. Revalidate fresh exact-window foreground selector evidence and all runtime fences at each click, and leave Start behind its independent proof.

Prevention enforcement: PASS — test: `BetaManualTestDeckSelectionPermitTest` rejects wrong action/channel/mode/strategy/slot/window, stale or unverified selector proof, pause/session/queue/terminal/rank fences, and confirms manual selection proof cannot authorize `matchmaking.start`; `StartupInputReadinessTest.manual selector authorization requires a fresh foreground verified deck capture` rejects missing, mismatched, and stale foreground evidence.
