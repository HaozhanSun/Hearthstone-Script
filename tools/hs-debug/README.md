# hs-debug — Hearthstone Script debug/control CLI

Utility for reading Beta logs/screenshots and driving the identity-bound
Beta control bridges (`beta-control.ps1`, `beta-ui-command.ps1`) over SSH.
Drill-tested 2026-12-18 against Beta v4.16.971; evidence in
[DRILL-20261218.md](DRILL-20261218.md).

## Configuration (environment, no baked-in machine paths)

| Variable | Meaning |
|---|---|
| `HS_DEBUG_SSH` | SSH wrapper/command reaching the Windows host (default `ssh`) |
| `HS_DEBUG_BETA_ROOT` | Beta runtime root containing `deployment-manifest.json` + bridges |
| `HS_DEBUG_LOG_ROOT` | Beta log root (`...\app\hs_script*.log`, `guardian-state.json`) |
| `HS_DEBUG_ARTIFACT_ROOT` | Beta artifact root (screenshot categories) |
| `HS_DEBUG_ARTIFACTS_DIR` | Request/result + capture PNG dir (default `D:\HearthstoneScriptArtifacts`) |
| `HS_DEBUG_PWSH` | Portable PowerShell 7 path on the host |
| `HS_DEBUG_OUT` | Local output dir for fetched files/bundles (default `out`) |

Example values are machine-specific; set them per host. No credentials or
private data belong in this tool or its config.

## Commands

- `status` — manifest, PIDs, latest logs/screenshots, guardian heartbeat.
- `state` / `control getstate` — beta-control GetState (auto PID/deploymentId).
- `log [-n N] [--grep PAT]` — tail/grep newest non-empty Beta app log.
- `shots [--category C] [-n N]`, `fetch [--category C|--path P]` — list/download PNGs
  (debug-screenshots, unknown-states, game-results, mulligan, ...).
- `capture` — fresh app-window PNG via interactive task `HsDebugCapture`.
- `bundle` — status + 500 log lines + latest screenshot into `out/bundle-<ts>/`.
- `control {start,pause,select,save-default,auto-start,debug-run,schedule-priority,schedule-rule,show-log,hide-log,open-settings,open-statistics,open-time}`
  — mutations fetch a fresh state token automatically.
- `window {list,desktop,close,focus,click,key,close-nonmain}` — session-1
  window helper via interactive task `HsDebugWindow` (elevated principal).

Helpers live in `helpers/`; register them as interactive scheduled tasks
with `RunLevel Highest` (see file headers). SSH is session 0, the app is
session 1, and UIPI blocks input from a non-elevated helper.

## Coverage (drill-tested working)

| Area | Status |
|---|---|
| Log tail/grep, screenshot list/fetch, status, GetState | ✅ |
| Show/hide log, auto-start, schedule priority, save-default | ✅ restored |
| Mode/strategy dropdowns via `select` (priority off) | ✅ restored |
| Open settings/statistics/time windows + desktop capture | ✅ |
| Window list/desktop/click/close-nonmain (elevated) | ✅ |
| Start (cold, game not alive) → Pause | ✅ |
| Resume via elevated UI Start-button click | ✅ workaround |

## Known gaps (honest list)

- `control start` rejected `game-alive` when game already running; resume
  needs the UI-click workaround above. F2 hotkey injection did not resume.
- `control debug-run` enable rejected `controller-action-rejected`.
- `control schedule-rule` edit rejected `state-token-mismatch`.
- Deck-slot `select` accepted but state stays strategy-bound.
- Settings internals (~263 controls: tabs, switches, fields, card-group
  CRUD, plugin refresh) have no CLI; tab clicks untested since elevated fix.
- Time/statistics internals (preset/rule CRUD, filters) have no CLI.
- No bridges for Stable/RC channels, surrender/queue-cancel/in-game
  actions, force-close/restart/launch, or config-file writes (by design).
- Selector manual-test lease commands exist upstream, not wrapped yet.

## Safety rules

- Read-only commands never launch, pause, resume, or kill anything.
- Control mutations require explicit operator authorization; restore
  original state after reversible drills; Start drill → immediate Pause.
- Never deploy, kill a live run, or run two channel controllers at once
  from this tool. Channel promotion follows `docs/RELEASE-CHANNELS.md`
  (evidence JSON gate; no hand-copied JARs).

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
