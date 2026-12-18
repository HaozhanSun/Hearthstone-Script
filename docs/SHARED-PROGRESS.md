# Shared progress

This is the shared, GitHub-synced handoff log for the Beta branch. Keep the ten
most recent task entries here, newest first. Link detailed closeouts or evidence
by repository path or commit. Keep raw logs, screenshots, credentials and
machine-specific private data out of the repository.

Each contributing session should update its entry with the date, owner, status,
evidence, blocker and next action. Commit and push to
`beta/mcts-root-decision-telemetry-20261129`, then verify the remote SHA. If
another session has advanced the branch, fetch and reconcile first. Never
force-push or overwrite another contributor's entry. Record a failed sync as
pending until the remote is verified. Runtime and online verification remain
separate from source publication.

## Recent tasks

| Task | Status | Evidence and next action |
| --- | --- | --- |
| 2026-12-17 · Documentation organization | Reviewed | Grouped 18 documents by purpose and added a documentation index. Executable module paths and independently used build wrappers remain unchanged. |
| 2026-12-17 · Shared progress | Published with this change | This file replaces scattered handoff summaries as the repository's shared task index. Update and sync it at each meaningful handoff. |
| 2026-12-17 · Stuck ranked defeat screen | Deployed, online gate pending | Recognition fix 3631e1ff and release regression 5777902a. Beta v4.16.971 manifest matches source 5777902a; release build and three shortcuts verified. The app was paused by F2 at 19:12. Resume online verification only when authorized and capture fresh result-to-Start evidence. |
| 2026-12-17 · 50% response-time target | Unmet | 41dbb54d reduced redundant startup waiting, d2621106 improved lossless encoding, 61df9646 measured capture phases. 26 probes had median total 3086.5 ms and capture 2159 ms; about 1041.5 ms of capture was unattributed. Profile the residual and verify end-to-end before claiming 50%. |
| 2026-12-16 · Card warning identities | Source published; live verification pending | 9d3fb85b and e61c2f4c preserve available identities in warnings; 3e67a321 adds the grouped warning collector. Review fresh collected warnings for remaining unidentified cards. The requested card-specific strategy change has separate unresolved review. |
| 2026-12-08 · Daily statistics layout | Deployed; layout checked | 94a63813 clarified daily scope and 90fe85af fixed narrow layout. v4.16.971 app-window capture shows the six daily labels. Continue current-build online verification separately. |
| 2026-12-16 · Cancellation diagnostics | Source published | 62047004 and 294adc59 correlate cancellation and isolate diagnostic snapshots. Focused offline tests passed; fresh deployed trace verification remains separate. |
| 2026-12-16 · Result capture measurement | Source published | 61df9646 records per-probe capture phases. The measured residual needs attribution before selecting another optimization. |
| 2026-12-08 · Late action confirmation | Source published | b351b937 adds bounded, entity-specific late confirmation. Beta and RC focused tests passed; online evidence remains a separate gate. |
| 2026-12-07 · Portable transfer | Source published; rehearsal only | 47523d03 includes runtime scripts and synthetic restore checks. A rehearsal is not a final new-computer online validation. |
| 2026-12-07 · Saved-progress recovery | Source published | fbaa8829 adds guarded recovery for the exact saved-progress screen. Focused Beta tests passed; deployment and fresh runtime evidence must be checked by the release owner. |

## Current release checkpoint

- Beta v4.16.971, source 5777902a, deployment ID
  `hs-script_v4.16.971-local-20261217-185907PST.jar|b4485afe27876627`.
- The release build passed. The installed JAR hash, Desktop, Start Menu and
  Taskbar links, and visible build footer were checked. Beta PID 24568 was
  observed at launch. The subsequent run was paused at 19:12.
- Online verification remains open. The startup handoff was confirmed, but the
  observed run was paused before the required consecutive-game and win evidence.
- The legacy local mailbox remains separate for its original diagnostics task.
  Use this repository log for cross-session summaries and GitHub synchronization.
