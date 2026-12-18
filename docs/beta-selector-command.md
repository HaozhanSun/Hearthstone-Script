# Beta selector command

The deployed Beta runtime includes `set-beta-selector.ps1`. It changes the
actual in-memory mode/strategy selection and persists the same two user-default
fields that the JavaFX selectors persist. It never starts, resumes, launches,
or clicks the game.

Example from the deployed Beta runtime:

```powershell
& .\set-beta-selector.ps1 -Mode CASUAL -Strategy ElementalMageMcts
& .\set-beta-selector.ps1 -Mode CASUAL -Strategy PirateWarriorMcts
& .\set-beta-selector.ps1 -Mode CASUAL -Strategy PirateDemonHunterMcts
```

For the paused manual Casual test, make the schedule bypass explicit and
bounded. This does not edit the work-time preset or resume the app:

```powershell
& .\set-beta-selector.ps1 -Mode CASUAL -Strategy ElementalMageMcts -ManualTestLease -ManualTestLeaseMinutes 15
& .\set-beta-selector.ps1 -Mode CASUAL -Strategy PirateWarriorMcts -ManualTestLease -ManualTestLeaseMinutes 15
& .\set-beta-selector.ps1 -Mode CASUAL -Strategy PirateDemonHunterMcts -ManualTestLease -ManualTestLeaseMinutes 15
& .\set-beta-selector.ps1 -CancelManualTestLease
```

Selection still never starts the app. After an accepted manual lease, the
one-shot resume action may explicitly reuse the normal MainController Start
toggle path:

```powershell
& .\set-beta-selector.ps1 -Mode CASUAL -Strategy ElementalMageMcts -ResumeManualTestLease
```

The resume request is accepted only once for that lease, while the matching
lease is unexpired and the app is still paused, idle, game-free, and outside
any current session or matchmaking evidence. It does not set `PauseStatus`
directly or call a parallel launcher; it enters the same FX-thread Start
request used by the main-window toggle, including schedule/start-window,
startup, and rank/surrender safeguards.

After authoritative terminal proof, the same lease can issue the normal pause
toggle path. `-Pause` is an alias for `-PauseManualTestLease` and is
idempotent:

```powershell
& .\set-beta-selector.ps1 -Mode CASUAL -Strategy ElementalMageMcts -Pause
```

Pause is the only action in this protocol that may be accepted while a live
game is present, because it reuses the ordinary user Pause behavior. It does
not change selection, consume the one-shot resume, or bypass rank policy.

Only an explicit `-ManualTestLease` request may override an active schedule. The
lease is capped at 30 minutes, is held in memory, and is acknowledged with its
expiry. Schedule refreshes continue normally but cannot replace the selected
manual strategy while the lease is held. Cancellation restores the prior
user-default mode, strategy, run-mode ordering, and persisted user-default
values, then republishes the active schedule snapshot. If the lease expires
while a game is active, restoration is deferred until the same paused,
game-free, no-matchmaking safety boundary is reached; it never changes an
active game. A normal selector request without `-ManualTestLease` remains
blocked by an active schedule.

The three strategy names are a closed allowlist. The command reads the current
Beta deployment manifest and the embedded `build.info` from the installed JAR,
writes a same-directory atomic `beta-selector.request`, and waits for the
running app's `beta-selector.response`. A successful response includes the
matching deployment identity and the app's effective readback.

## Three approaches and the exact boundary

1. The JavaFX mode/strategy controls remain the ordinary manual path, but are
   not suitable for a repeatable external command in an elevated window.
2. `strategy-refresh.request` remains the existing plugin-refresh path. It is
   intentionally deferred to a turn boundary and does not select a mode or
   strategy, so it is not reused for this command.
3. `beta-selector.request` is the implemented local IPC path. The app accepts
   it only for an exact Beta identity, `CASUAL`, and one of the three
allowlisted strategy IDs. It requires the app to be paused, not working,
with no Hearthstone process, no current game session, no active game, and no
recent matchmaking evidence. An active schedule override remains a hard
veto unless the request explicitly carries the bounded manual-test lease
described above. It then
prioritizes the requested mode in the loaded strategy's existing run-mode
array (the controller's established strategy listener uses the first entry),
applies the two in-memory properties, persists the ordinary user-default
values, and acknowledges only after an exact readback. This preserves Casual
when a strategy lists Wild before Casual, without changing the controller's
normal manual-selection behavior.

The exact mutation boundary is the single FX-thread apply callback between the
pre-apply safety decision and the readback acknowledgement. Selection has no
start side effect. The explicit resume operation is a separate one-shot
boundary: it must match the active lease's CASUAL/strategy readback, reserve
that lease once, and then invoke the existing MainController Start request;
duplicate, expired, missing-lease, identity-mismatch, active-game, queue, and
session requests fail closed. The explicit pause operation similarly invokes
the existing MainController Pause request and is idempotent. No platform
command, mouse/keyboard input, rank-policy change, or arbitrary config key is
reachable from this protocol. If the response times out before the FX
callback claims its lease, the callback is discarded and the request is fail
closed.

The watcher runs on stable, beta, and release-candidate; channel identity
(root leaf, manifest, `build.info`, pid marker) is asserted at every layer
and a cross-channel request is rejected (`channel-identity-mismatch`).

## Change a scheduled rule's mode

The selector command does not edit schedules. Use the existing schedule editor
when a preset itself must change:

1. Open **设置 → 排班日程表** and select the preset by its displayed name.
2. In the rule table, identify the intended row using its start/end time,
   current mode, strategy, and enabled state. Do not rely on the row number
   alone if the preset has changed since it was inspected.
3. Change only that row's **模式** cell to **休闲模式 (CASUAL)**, then click
   **保存**. The editor saves the complete preset list, so other presets and
   rows retain their existing values.
4. Re-open the preset and confirm the target row reads CASUAL and adjacent rows
   still match their recorded values. The app resolves the active weekday
   schedule through the saved preset ID; confirm the selected weekday maps to
   this preset before expecting the change to affect runtime selection.

Changing the mode cell updates the in-memory schedule model; **保存** persists
it through the normal `WorkTimeStatus.storeWorkTimeSchedule` and
`ConfigExUtil.storeWorkTimeRuleSet` path. When the elevated UI cannot be used,
the selector helper also supports a single guarded WILD-to-CASUAL
update for the currently active scheduled row. It requires the preset ID,
zero-based row index, expected start/end, and the allowlisted strategy ID; the
running app confirms the preset/day mapping, current active row, expected
values, paused/game-free/no-matchmaking state, and terminal-cleanup state
before changing only that row's mode. Example (replace the ID and times with
the exact observed row values):

```powershell
& .\set-beta-selector.ps1 -Mode CASUAL -Strategy PirateWarriorMcts `
  -SetActiveScheduleRuleCasual -SchedulePresetId 'preset-id' `
  -ScheduleRuleIndex 1 -ExpectedStartTime '00:00' -ExpectedEndTime '00:00'
```

The helper requires a matching persisted readback of preset, row, mode, times,
and strategy. A stale identity, a non-active row, or any active game/queue/
session/terminal cleanup fails closed. It never starts or resumes the app.
