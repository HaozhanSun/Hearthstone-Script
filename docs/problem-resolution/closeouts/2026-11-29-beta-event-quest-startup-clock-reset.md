# Problem-resolution closeout

Issue: Beta startup Event Quest overlay recovery waits forever before its first click
Date: 2026-11-29
Status: OPEN — source fix and offline regressions pass; secretary-owned deployment and online E2E remain pending

Investigation and cause: PASS — Deployed v4.16.852 repeatedly logged `WAIT_AND_REPROBE reason=first-stage-minute-pending click=0/3` across fresh captures while startup probes reported `stuckForMs=0`. Commit `cf005672` introduced a 60-second first-stage timer derived from `stableForMs`, but `startEventQuestOverlayRecovery()` creates a fresh `recoveryStartedAtMs` on every startup reprobe. Before any click, the policy replaced its original first-seen time with each new capture's time, so the threshold could never mature. The current `origin/main` does not contain this downstream Event Quest recovery implementation; comparison therefore uses local history and the introducing commit, not an asserted upstream equivalent.

Fix: PASS — The production observer now binds the policy clock to the exact PID, HWND, automation run, and semantic screen identity. Repeated probes for that identity preserve the earliest trusted first-seen time; a new PID, HWND, run, or semantic screen resets the incident timer and click sequence. Existing capture, foreground, working/pause, session, game, queue, terminal/result, rank, and dispatch fences are unchanged.

Verification: PARTIAL — Beta focused Maven reactor passed: `EventQuestOverlayRecoveryPolicyTest`, `StartupInputReadinessTest`, `ActionDispatchGateTest`, `ScreenRecoveryCaptureAuthorityTest`, and `BetaStartupFailureRecoveryPolicyTest`; 93 tests, zero failures/errors/skips. `git diff --check` passed. No deployment, process action, or online E2E was performed; the secretary owns release and online acceptance.

Future prevention: PASS — For startup recovery timers, anchor elapsed time to a stable incident identity rather than a per-probe duration that may restart at zero. Identity must include the exact process/window and semantic screen, and each re-probe must still pass the existing fresh-capture and runtime safety fences.

Prevention enforcement: PASS — `EventQuestOverlayRecoveryPolicyTest.startup reprobes keep the first-seen timer only for the same client window and screen` exercises the production observer: same-identity zero-duration probes mature at 60 seconds, while a changed PID, HWND, or semantic screen begins a new wait and click sequence.
