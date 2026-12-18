# Beta control command

`beta-control.ps1` is a Beta-only local diagnostic bridge. It writes one
short-lived, one-use request to the app's authenticated runtime directory; the
Beta watcher verifies the manifest-selected JAR, SHA-256, embedded `build.info`,
deployment id, process id, and a bounded expiry before dispatching an
allowlisted controller action on the JavaFX thread. It is caller-identity and
artifact bound, not a remote cryptographic authentication mechanism; keep the
runtime directory ACL private to the user.

Supported operations are `GetState`, `Start`, `Pause`, `Select`,
`SaveDefaultDeck`, `SetAutoStart`, `SetDebugRun`, `SetScheduleRule`,
`SetSchedulePriority`, `ShowLog`, `HideLog`, `OpenSettings`, and
`OpenStatistics`, and `OpenTimeSettings`. `Pause` and read-only state/window operations remain
available at the UI boundary. Mutations require a fresh state token and are
rejected while working, in a game/session/queue, or during terminal cleanup.
`Start` calls the existing MainController Start path, so schedule, rank,
mode, surrender, and startup-window gates remain authoritative. Debug Run
requires an explicit 1–30 minute lease and remains subject to the existing
hard-cap/rank policy. Schedule changes use an expected-rule token (CAS).

The bridge does not expose arbitrary shell, code, Hearthstone input, force
close, restart, or direct unvalidated configuration writes. It cannot safely
surface controls that do not have an existing controller/policy path; those
must remain UI-only rather than being emulated.

`Start` acknowledgement means `queued`; query `GetState` for the subsequent
working/session transition. A UI-thread timeout is reported as
`operation-outcome-unknown`, and the caller must query state before retrying.

`GetState` also returns `scheduleSnapshot`, a standard Base64-encoded JSON
array. Decode it to obtain preset id, index, mode, strategy, times, enabled
state, and the exact `expectedRuleToken` needed by `SetScheduleRule`; JSON
avoids delimiter ambiguity because the token itself contains `|`.
`schedulePriority` is returned separately.

Typical use is:

```powershell
.\beta-control.ps1 -Operation GetState -ProcessId 15712 -DeploymentId $deploymentId
.\beta-control.ps1 -Operation Pause -ProcessId 15712 -DeploymentId $deploymentId
.\beta-control.ps1 -Operation Select -ProcessId 15712 -DeploymentId $deploymentId `
  -ExpectedStateToken $stateToken -RunMode CASUAL `
  -StrategyId e71234fa-8-pirate-warrior-mcts-9b1f-4d29-8f4f
.\beta-control.ps1 -Operation Start -ProcessId 15712 -DeploymentId $deploymentId `
  -ExpectedStateToken $stateToken
```

The wrapper reads the real manifest identity and callers must use the returned
PID, deployment id, and state token; the numbers above are illustrative only.
There is intentionally no arbitrary click, key, process, force-close, restart,
direct config-file, or unsupported UI-control operation.
