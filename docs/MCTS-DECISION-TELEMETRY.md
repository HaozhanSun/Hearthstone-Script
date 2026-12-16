# MCTS root decision telemetry

## Collect operator warnings

Run `./tools/collect-mcts-operator-warnings.ps1 -LogRoot <log-directory> -OutputFile <report.jsonl>` from the source checkout. The command scans `hs_script*.log` recursively and groups emitted warnings by card identity, name, kind and individual reason. It reports unparsed lines and preserves first and last timestamps when present. A warning with multiple reasons contributes once to each reason group. Counts reflect emitted warnings, which the application may deduplicate, and do not count every search scan. Run `./tests/Collect-MctsOperatorWarnings.Tests.ps1` for the synthetic regression.

Each MCTS search writes a bounded `root_decision_summary` JSONL record
to that game's `log/mcts-replay/game-*/decisions.jsonl` file. The record
correlates with `search_started`, `search_selected`, and live outcome records
through `decisionId`.

The summary keeps the parser's live own hand separate from the cloned search
root hand, including card ID, display name, entity ID, uncertainty, and
recognition classification. It records uncertainty changes between those
snapshots as `inputStateDiscrepancies`, so clone/parser drift is visible rather
than silently attributed to card recognition. Per-card root scan data records the generated
route (`PARSED`, `OPAQUE_FALLBACK`, `BLOCKED`, or `NO_ACTION_ROUTE`), candidate
action identifiers, and the filter reason. Candidate rows are drawn from the
actual root action set and include selection state, visits, value, state score,
prior, prior reason, and UCB when expanded. Hand and candidate details are
capped at 64; filter decisions are capped at 128.

Engine-generated non-common play actions rejected during generation also emit
one bounded `ACTION_FILTER` row per rejected action. These rows keep timing
policy legality separate from decision-model legality and include the model's
machine-readable filter reason plus action/creator identity for diagnosis.
They are diagnostic only: the existing legality predicates still determine
which actions enter the search tree, and the same 128-row filter cap applies.

Dispatch, callback-returned, confirmed, and unconfirmed records carry the same
decision ID plus creator card/entity identity. The live strategy also records
before/after state fingerprints where it waits for confirmation. A dispatch
record means the script attempted an action; only the separate confirmed
record means an observable game-state transition was seen. The summary does
not serialize the opponent's hidden hand.

## Deterministic selection explanation

`search_decision_explanation` records candidate 1 (the selected root action),
candidate 2 (the best distinct root action under the exact active selector),
the selector reason code, numerical policy evidence, the selected plan's next
action, and the runner-up plan's next action. `filteredAlternatives` remain a
separate list and are never described as lower-ranked legal candidates. If a
second candidate cannot be proven, the record distinguishes
`NO_SECOND_LEGAL_CANDIDATE` from `NO_RUNNER_UP_EVIDENCE`. The record explicitly
sets `llmUsed=false`; no explanatory text is inferred from an unrelated score.

The concise `MCTS_DECISION_EXPLANATION` line is admitted to the Beta log pane.
For the receding-horizon executor it is emitted only after state confirmation;
for the legacy path the line says “dispatched” and does not claim the client
accepted the action. Dispatch, unconfirmed, and recovery records retain the
same decision ID in JSONL. `selectedPlanPath` and `currentPlanActionIndex`
separate later actions in a chosen plan from the runner-up alternative.
