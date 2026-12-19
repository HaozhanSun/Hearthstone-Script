# tools/hs-debug — Hearthstone Script debug/control CLI

`hs_debug.py [--channel stable|beta|release-candidate] <command>` (default beta, `rc` alias).
Per-command `--channel` overrides the global one. PID always comes from the
channel runtime's `hs-script.pid.json` marker (never first-javaw);
deploymentId from its manifest; log/artifact roots from the computed
runtimeKey. Bridges assert `-Channel` against root leaf,
`release-channel.json`, manifest, JAR hash, `build.info`, pid marker.
Capability preflight: before invoking a bridge, the CLI reads the target
ps1's AST param block (cached per channel/script/deploymentId) and emits
`-Channel`/`-AsJson` only when declared -- older stable/RC deployments
without those params still work. A channel root with no bridge ps1 is a
clear `missing bridge` error (channel/script/expected path), never a
fallback to another channel.

Commands: status | state | log | shots | fetch | capture | bundle |
readiness | control <op> | selector <action> | window <action>

- control ops: getstate start pause select save-default auto-start
  debug-run (Beta-only) schedule-priority schedule-rule show/hide-log
  open-settings/statistics/time, plus generic resume, check-update,
  reset-stats, open-version, clear-log, open-settings-tab, get-config,
  set-config, statistics, time-preset-{list,create,update,delete},
  time-rule-{list,create,update,delete} (`--params '{...}'`, `--tab/--key/
  --value/--name/--preset/--rule`). Generic ops forward operation +
  paramsJsonB64 (schema=2); app-side handlers for all ops above are
  implemented (groups A/B/C integrated). SetDebugRun is Beta-only;
  control/selector/UI bridges run on stable, beta, and release-candidate
  with channel identity asserted at every layer. Window titles: stable
  `hs-script`, beta `hs-script-beta`, RC `HS Script Release Candidate`.
- schedule-rule: one GetState snapshot supplies stateToken + full current
  rule; overrides (`--mode/--strategy/--start/--end/--enabled`) merge onto
  it. Partial/stale sends are rejected by CLI and bridge.
- selector: select | lease | cancel-lease | resume-lease | pause-lease |
  schedule-casual (`--mode/--strategy/--minutes/--preset/--rule/--start/--end`),
  wraps set-beta-selector.ps1 -AsJson with marker-PID identity.

Tests: `python3 -m unittest test_hs_debug` (offline; SSH mocked).

Configuration (environment overrides; defaults are the frontier laptop):
`HS_DEBUG_SSH`, `HS_DEBUG_OUT`, `HS_DEBUG_OUTPUTS_PARENT` (parent of the
per-channel runtime dirs), `HS_DEBUG_PWSH`. No credentials belong in this
tool or its config.

Coverage: resume, bounded debug-run (1-30 min hard cap), schedule-rule
full-rule CAS edit, deck-slot select/save-default, settings tabs,
get/set config (every ConfigEnum key classified: writable with ranges,
read-only paths/update switches, or excluded credentials/fences;
confirm-required keys need --confirm), statistics summary/filter, time
preset/rule CRUD, selector lease/cancel, check-update (check-only),
update-status, download-update (--confirm, download only, never
executes), open-version, clear-log, stats-snapshot, reset-stats
(--confirm, returns pre-reset backup; --backup-file writes it),
restore-stats (--confirm --backup-file), launch-game/launch-platform/
inject-game (--confirm), inject-status, card-group
list/get/create/update/delete/copy/import/export (--group/--new-group/
--cards-json/--cards-file/--import-file/--export-file/--overwrite;
update/delete/import need --confirm; delete returns the export payload
for restore), plugin-list, plugin-set-enabled (--confirm),
plugin-control-list, plugin-control-invoke (--confirm --control-index;
toggles report previous state) are implemented app-side (schema=2,
paramsJsonB64) and bridged for stable/beta/release-candidate.
`readiness [--channel stable|beta|rc|all]` reports manifest, bridge
scripts/params, and pid-marker liveness per channel without sending a
control op (live-drill readiness while live locks are held elsewhere).
Remaining gaps by design: surrender/queue-cancel/in-game actions,
force-close/restart, PLATFORM_PASSWORD and other credentials, update
sources, hotkey JSON, PREVENT_AC, uninstall-injection, arbitrary
plugin text/combo controls (list-only).

Safety: read-only commands never launch, pause, resume, or kill anything.
Control mutations require explicit operator authorization; restore original
state after reversible drills. Never deploy or kill a live run from this
tool; channel promotion follows the evidence gate (see
`collect_evidence.py`, which builds the Beta->RC evidence JSON).

## Beta→RC evidence collector

`collect_evidence.py` builds the evidence JSON required by
`promote-beta-to-release-candidate.ps1 -VerificationEvidencePath`
(future promotions must submit it; the 2026-12-18 one-time override does
not repeat). Fail-closed: `status: PASS` only when manifest is beta with
exact sourceBranch/sourceCommit, deployed JAR name+SHA256 match manifest,
`gamesCompleted>=3` (Power.log `PLAYSTATE=WON` count, one per game),
`terminalMarkers>=3` (terminal PLAYSTATE lines), script PID stable across
app-log `LIFECYCLE_STATE` samples, and final screenshot is an existing
non-empty PNG. Otherwise `status: FAIL` + `reasons`, exit 2.

Feed it log slices from deploy time onward so counts describe this build:

```bash
python3 collect_evidence.py \
  --manifest deployment-manifest.json --jar hs-script_vX.jar \
  --app-log app-slice.log --power-log Power-slice.log \
  --screenshot final.png --since 2026-12-18T12:00:00 \
  --out evidence/beta-online-e2e.json
pwsh -File .\promote-beta-to-release-candidate.ps1 \
  -VerificationEvidencePath .\evidence\beta-online-e2e.json -PreflightOnly
```

Tests: `python3 -m unittest test_collect_evidence test_hs_debug`.

## User evidence override (explicit, fail-closed)

`promote.py --user-override-evidence "<reason>"` /
`promote-beta-to-release-candidate.ps1 -UserOverrideEvidenceReason "<reason>"`
waives ONLY the `gamesCompleted>=3`/`terminalMarkers>=3` threshold
(floor: >=1 game, markers >= games). Identity binding
(branch/commit/artifact/hash/channel/status/stable-process/screenshot)
still exact-matches; blank reason or `--no-evidence` combination
blocks. The override reason/counts/applied flag are recorded in the
promote report (`evidenceOverride`) and promote-script output
(`USER_OVERRIDE_EVIDENCE ...`).

Debug Run is DISABLED at process start on every channel unless
explicitly enabled (UI toggle, `SetDebugRun`, or opt-in prearm);
process start alone never arms the lease or its hard cap. Only the
unexpired remainder of an explicitly enabled lease may be restored
after a restart, preserving the original deadline.
