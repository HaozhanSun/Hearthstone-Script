# Problem-resolution closeout

Issue: MCTS telemetry for engine-generated action rejection (2026-12-04)
Date: 2026-12-04
Status: OPEN — canonical deployment and online E2E are secretary-owned and explicitly excluded from this source-only worker task

Investigation and cause: PASS — replay `game-laz_12793-1796413805476`, root summary sequence 39, turn 2, showed the identified OG_312 action with one raw generated play action but no candidate action; `MonteCarloTreeNode` removed non-common generated actions at the engine legality boundary before the later `ACTION_FILTER` telemetry pass.

Fix: PASS — `MonteCarloTreeNode` now records one root-scan rejection row per generated non-common play action rejected by timing or decision-model legality, with separate legality booleans, reason fields, and diagnostic action/creator identity. Action inclusion still follows the same two legality predicates.

Verification: PARTIAL — focused Beta and Release Candidate Maven reactors each passed `MctsCardDiagnosticsTest` and `MctsRootDecisionTelemetryTest` (24 tests, zero failures/errors); `BuildAndDeployVersion.Tests.ps1`, `PromoteBetaToReleaseCandidate.Tests.ps1`, and the Beta release-channel verifier passed. No deployment, process restart, or online E2E was run because the delegation explicitly limits this worker to source and prohibits runtime/gameplay actions; the secretary must complete its independent release and online gate.

Future prevention: PASS — retain a deterministic regression where one engine-generated action is model-rejected and a second remains available; retain the focused test in the checked-in release selector.

Prevention enforcement: PASS — test: `MctsCardDiagnosticsTest` asserts separate timing/model status, the model reason, rejected action/creator identity, and preservation of an accepted generated action.
