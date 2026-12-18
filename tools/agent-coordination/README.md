# Sub-agent execution model (2026-12-18)

Parallel agents, no stepping on toes. Coordinator (main agent) owns
dispatch, locks, merge queue, status board. Workers own one task each.

## Lanes

| Lane | Scope | Parallelism |
|---|---|---|
| live-channel | Beta/RC/Stable runtimes, game, laptop UI | 1 writer per runtime; UI single |
| source-code | App/strategy/bridge source in worktrees | Many, file-partitioned |
| docs/tools | tools/, docs/, CLI utilities | Many, path-partitioned |
| read-only research | Logs, GitHub reads, analysis | Unlimited, no locks needed* |

*Read-only still registers on status board; claim a lock only if it
reads a resource another task is mutating and needs a stable snapshot.

## Single-writer locks

Registry: `locks.py` (atomic O_EXCL files in `locks/`, owner/task/
lane/expiry, stale takeover, renew on re-claim). Claim before first
mutation, release at handoff, TTL default 4h, renew on heartbeat.

Resource names:
- `beta-runtime`, `rc-runtime`, `stable-runtime` — deploy/start/pause
- `laptop-ui` — clicks, focus, capture-driven interaction, window close
- `git-main-merge` — merge queue head only (see below)
- `branch:<name>`, `worktree:<name>` — one writer per branch/worktree
- `files:<path-prefix>` — source partition, e.g. `files:hs-script-app/bridge`
- `shared-progress` — docs/SHARED-PROGRESS.md updates
- `status-board` — board writes (coordinator only, no claim needed)

Conflict on claim = do not proceed on that resource. Either pick
non-overlapping work, wait, or escalate to coordinator. Never force-
release another owner's unexpired lock; stale takeover only via
`locks.py` expiry path, and report it.

## Isolation per task

- Own worktree + own branch `codex/<task>-<yyyymmdd>`; never edit
  another task's worktree, never the dirty main checkout.
- Record base SHA at dispatch (main or beta branch head).
- File ownership partition declared at dispatch; touching files
  outside partition requires coordinator re-partition + new lock.
- Temp files task-scoped, cleaned at handoff.

## Merge queue (coordinator-only)

Direct merge to main, no draft PRs (user rule 2026-12-18), but only
through the queue, one at a time:

1. Worker finishes: tests + package green on its branch, reports
   branch, base SHA, files changed, evidence.
2. Coordinator enqueues; order = readiness, then smallest blast
   radius first (docs/tools → small source → large/schema source).
3. Queue head claims `git-main-merge`, rebases branch onto latest
   main (or beta, for beta-lineage work), resolves conflicts in its
   own worktree.
4. Green gate AFTER rebase: focused tests + package build. Red =
   fix on branch, re-run; never merge red, never merge on pre-rebase
   green alone.
5. Direct merge, verify main contains change, record merge SHA,
   release lock, next in queue rebases onto new main.
6. Beta-lineage changes merge to beta branch first; main only via
   promotion gate below. Strategy/version bumps ride with their fix.

## Promotion gates (channels)

Beta → RC → Stable, evidence JSON required (one-time override used
2026-12-18, never again): PASS status, exact source branch/commit,
artifact name+SHA256, gamesCompleted ≥3, terminalMarkers ≥3,
scriptProcessStable, final screenshot, PREFLIGHT_OK. No fabricated
evidence; insufficient evidence = stay in channel, keep observing.
RC→Stable = merge verified commit into main via merge queue, never
hand-copy JAR. One controller drives the game at a time: pause
current channel before launching next, claim its runtime lock.

## Heartbeat + status board

- Coordinator updates status board on every dispatch, completion,
  lock claim/release, queue change.
- Workers report at milestones, not only at end; stale >10 min
  flagged on board.
- Heartbeat cron stays read-only; it never claims live locks.

## Conflict escalation

1. Lock conflict / file overlap / rebase conflict touching another
   task's partition → stop that part, report exact resource + holder.
2. Coordinator re-partitions, reorders queue, or sequences tasks.
3. Live-channel conflict (two controllers, deploy while running) →
   coordinator decides; default: promotion pipeline wins, source
   tasks wait for live drill window.
4. User decision only for: evidence override, destructive ops,
   killing live run, force anything. Everything else coordinator.

## Current retrofit (2026-12-18 ~12:46 PST)

| Task | Lane | Locks | Partition |
|---|---|---|---|
| Beta→RC promotion + Beta V3.3 | live-channel | beta-runtime, rc-runtime, laptop-ui | runtimes only; V3.3 commit on its branch |
| CLI bridge blind-spot fixes | source-code | files:bridge-control, files:tools/hs-debug | bridge/control Kotlin+ps1, hs_debug; NOT the two Kotlin-cleanup files |
| Evidence JSON automation | docs/tools+source | files:tools/evidence, files:promote-script | new collector + promote script only |
| Kotlin Instant cleanup | source-code | files:kotlin-instant | DebugRunHardCapSupervisor.kt, LiveMissingGameRecoveryPolicy.kt only |
| GitHub inventory | read-only | none | — |
| Response-time profiling | read-only | none | logs read-only |
| Agent coordination (this) | docs/tools | files:tools/agent-coordination, git-main-merge (queue head) | EXECUTION-MODEL + locks.py |

Known overlap resolved: bridge DebugRun fix vs Kotlin cleanup both
near DebugRunHardCapSupervisor.kt → Kotlin owns that file; bridge
queues after Kotlin merges and rebases over it. Evidence vs bridge:
disjoint paths. Promotion vs all source: disjoint (runtime vs
worktree); live drills by source tasks wait for promotion settle.

Merge queue order: 1 agent-coordination, 2 kotlin-instant,
3 evidence-automation, 4 bridge-fixes (largest, schema change, last).
V3.3 strategy: beta lineage, promotion gate, not main queue yet.

## Prevention gates (from PREVENTION-LEDGER.md, 2026-12-18)

Every correct user correction/steer appends a ledger row same turn:
correction, wrong direction, root cause, prevention action, owner/
status, verification evidence. Automatable prevention becomes a gate
below, never a note only. Tick only with evidence.

- [ ] Correction intake: ledger row + action + owner same turn.
- [ ] Dispatch gate: lane, locks claimed, file partition, base SHA,
      status-board row before first mutation.
- [ ] Merge gate: queue holder only; rebase latest main/beta; green
      tests+package AFTER rebase; direct merge, no draft PR; verify
      main, record merge SHA, release lock. Red = fix, never merge.
- [ ] Promotion identity+evidence gate: before launch/promote verify
      manifest channel, sourceBranch/Commit, artifactName+SHA256,
      installed JAR hash, build.info, PID marker match source
      channel; evidence JSON PASS (games≥3, markers≥3, stable PID,
      screenshot) + PREFLIGHT_OK; one controller; final screenshot.
      Mismatch/insufficient = stop, screenshot, report. Override only
      on explicit user words, recorded, never silent repeat.
- [ ] Heartbeat screenshot gate: state + log tail + whole-Windows
      desktop screenshot fetched and viewed every run; check
      Battle.net frozen, channel/version identity, stuck dialogs;
      capture failure = alert + restore helper, never silent pass.
- [ ] Board gate: upsert on dispatch, milestone, lock/queue change,
      completion; stale >10m flagged; honest last-reported status.
- [ ] Completion gate: locks released, temp cleaned, tested work
      promoted to GitHub or promotion path stated, ledger updated.
