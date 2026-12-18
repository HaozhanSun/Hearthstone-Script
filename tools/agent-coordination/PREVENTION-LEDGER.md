# Self-improvement prevention ledger (2026-12-18)

Rule (user-set 2026-12-18): every user correction/steer that is correct
and shows prior wrong direction => record here, list actions,
self-improve + future prevention, implement/verify. Acknowledge-only
is a failure. New corrections append rows same turn; automatable
preventions become gates in EXECUTION-MODEL.md, not just notes.

Status key: implemented+verified / implemented / in-progress / standing.
Owner: coordinator = main agent; worker = named sub-agent lane.

| # | Correction (user) | Wrong direction | Root cause | Prevention action | Owner/status | Verification evidence |
|---|---|---|---|---|---|---|
| 1 | GitHub: direct merge, no draft PRs, green-first, fix before merging | Published PR #3 as review step, merge as afterthought | Default PR workflow overrode user velocity rule; no CI gate on public main | Merge queue: rebase latest, green gate AFTER rebase, direct merge by queue holder only, record merge SHA; red = fix on branch, never merge | coordinator / implemented+verified | PR #3 merged 48c8d5e, evidence 705021e, coordination 92e2935; EXECUTION-MODEL merge queue |
| 2 | Evidence JSON required future promotions; no claim/fabricate; one-time override only | Asked claim-vs-evidence; override could normalize skipping proof | Promotion gate treated as paperwork, not proof | collect_evidence.py fail-closed PASS only (hash/games≥3/markers≥3/stable PID/screenshot); override needs explicit user words, recorded, never repeats silently | evidence worker / implemented+verified | tools/hs-debug/collect_evidence.py merged 705021e, 11/11 tests |
| 3 | Heartbeat: whole-Windows screenshot; Battle.net frozen missed | Log/state-only heartbeat declared paused while Battle.net froze launching | No visual ground truth; window-helper 0-byte failure unnoticed | Heartbeat gate: desktop screenshot every run, fetch+view, flag Battle.net frozen >10m/channel mismatch; capture failure = alert + restore helper, never silent | coordinator / implemented | Cron hearthstone-beta-heartbeat updated 2026-12-18, next run screenshot-based; helper restore pending promotion settle |
| 4 | RC identity must match Beta before executing/promoting; RC running was not previous Beta | Launched RC without proving manifest/source/hash = Beta v4.16.971 | Channel launch trusted label, not identity; two javaw PIDs, GetState PID mismatch | Promotion identity gate: before launch/promote verify manifest channel, sourceBranch/Commit, artifactName+SHA256, JAR hash, build.info, PID marker all match source channel; mismatch = stop, screenshot, report; one controller only | promotion worker / in-progress | Steered 12:54 PST verify RC vs 5777902a/b4485afe; no RC→Stable until proven |
| 5 | Sub-agent visibility: user cannot see who works/idle without asking | Background work invisible = reads as inaction | No user-facing status surface; status only in coordinator head | Status board space; coordinator upserts on dispatch/completion/lock/queue/heartbeat; stale >10m flagged; honest last-reported labeling | coordinator / implemented+verified | sub-agent-status-board built, seeded, widget; rows updated per dispatch/completion |
| 6 | Parallel workers need conflict/merge-validation execution model | Parallel dispatch without locks; main advanced mid-merge | No lanes, partitions, merge serialization | EXECUTION-MODEL + locks.py: lanes, single-writer locks, isolated worktree/branch, base SHA, file partitions, coordinator merge queue | coordination worker / implemented+verified | EXECUTION-MODEL.md, locks.py 5/5, merged 92e2935, current tasks retrofitted |
| 7 | CLI blind spots: fix bridge, not bypass/manual intervention | Workarounds (UI click, F2) treated as answers; rejected ops left | Bridge policy gaps: Resume, DebugRun lease, schedule token, deck slot, settings, channels | Root-cause each, fix bridge+CLI, unit test, live drill restore-original, iterate until fixed; workaround only as interim, labeled | bridge worker / in-progress | 8 root causes file/line verified; implementation authorized, running |
| 8 | 艾瑞达蛮兵 priority by current cost ≤4, best value first | Planner ranked cost-2 Brute low vs Renathal | Prior/mandatory only at cost 0; 1–4 generic 0.0 | Current-cost rule in strategy: ≤4 mandatory first, narrow lethal/quest overrides, ≥5 unchanged; test both sides; observe live log GDB_320 | strategy worker / implemented, live observe pending | V3.3/plugin 1.1.14, 54/54 tests, package SUCCESS; Beta deploy in promotion pipeline |
| 9 | Clean up broken/temp laptop artifacts, never leave forever | Cleanup script sent as setup step, run twice, OpenSSH removed; temp files linger | Ambiguous script labeling; no inventory/self-clean | Install blocks self-cleaning, one paste, inventory intentional changes; removal scripts labeled DO NOT RUN NOW, separate from install; verify temp deleted | coordinator / standing | SSH reinstall verified, temp MSI/script deleted; cleanup-windows-ssh.ps1 future-only |
| 10 | Brainless paste blocks for laptop manual steps | Branching instructions user must debug | Assumed interactive shell access user did not grant | One paste-ready block, minimal branching, exact output to paste back, safe re-run | coordinator / standing | MSI install block succeeded after capability failure |
| 11 | GitHub: always prefer passkey | SMS code path offered first | Generic verification preference applied to GitHub | GitHub passkey first always; elsewhere email code, SMS only if no email, never app push, never store raw codes | coordinator / standing | Saved MEMORY.md 2026-12-18; GitHub sign-in via passkey completed |
| 12 | Browser: extension-first, Windows then Mac, cloud last | Started cloud browser while extension available, hit verification stall | Did not check available browsers before task | Pre-browser check mandatory: extension Windows>Mac>cloud; signed-in session first | coordinator / standing | AGENTS.md standing rule 2026-12-12 |
| 13 | Verify-first, no-noise: check live source, never re-ask unanswered | Flagged stale/unverified, re-asked Flex activation | Memory treated as truth; silence treated as prompt | Verify in live source before flag/assert; unanswered = dropped; not-found states sources+coverage | coordinator / standing | AGENTS.md + alignment; heartbeat/board reduce re-asks |
| 14 | Message ≤30 words/paragraph, technical/objective | Long dumps unreadable | Completeness over readability | ≤30 words/paragraph, new paragraph if more; tables as widget/artifact, bullets ≤10 words in tables | coordinator / standing | User-set 2026-12-05/13, applied in chat |
| 15 | Frontier on laptop, GitHub verified only | Initial GitHub-as-source-of-truth framing | Assumed repo = latest work | Laptop frontier, GitHub verified; check worktree branch/commit/dirty via SSH before acting; beta branch exception documented | coordinator / standing | PROJECT.md; SHARED-PROGRESS on public beta branch verified |
| 16 | Everything tested working promoted to GitHub | Tested CLI/drills lived only in workspace/laptop | No promotion path for utilities/evidence | Tested utility/evidence/docs direct-merge main when green; inventory unpromoted tested work at handoff | coordinator / implemented | CLI PR #3, evidence, coordination merged; V3.3 path via promotion gate |

## Automatizable gates (implemented in EXECUTION-MODEL.md)

- [ ] Correction intake: same turn append ledger row + prevention
      action + owner; automatable => gate/checklist, not note only.
- [ ] Dispatch gate: lane + locks claimed + partition + base SHA +
      board row before worker starts mutating.
- [ ] Merge gate: queue holder only, rebase latest, green after
      rebase, direct merge, verify main, record SHA, release lock.
- [ ] Promotion gate: identity match (manifest/source/artifact/hash/
      build.info/PID) + evidence JSON PASS + PREFLIGHT_OK before
      launch/promote; one controller; screenshot final state.
- [ ] Heartbeat gate: state + log + whole-desktop screenshot viewed;
      Battle.net/channel/stuck check; capture failure alerts.
- [ ] Completion gate: board done + locks released + temp cleaned +
      tested work promoted or promotion path stated.

## Open preventions

- Window-helper restore + desktop capture re-verify after promotion
  settles (owner: promotion/coordinator).
- RC identity proof + Battle.net frozen root cause (owner: promotion).
- Bridge fixes live drill all 8 ops (owner: bridge worker).
- GDB_320 live-log evidence on Beta V3.3 (owner: promotion).
- Submodule write/App selection unproven; no CI on public main, green
  is local/laptop evidence until CI added (owner: coordinator).
