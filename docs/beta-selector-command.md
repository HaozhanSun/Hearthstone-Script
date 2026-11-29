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
   with no Hearthstone process, no current game session, no active game, no
   recent matchmaking evidence, and no active schedule override. It then
prioritizes the requested mode in the loaded strategy's existing run-mode
array (the controller's established strategy listener uses the first entry),
applies the two in-memory properties, persists the ordinary user-default
values, and acknowledges only after an exact readback. This preserves Casual
when a strategy lists Wild before Casual, without changing the controller's
normal manual-selection behavior.

The exact mutation boundary is the single FX-thread apply callback between the
pre-apply safety decision and the readback acknowledgement. No start/restart,
platform command, mouse/keyboard input, pause change, rank-policy change, or
arbitrary config key is reachable from this protocol. If the response times
out before that callback claims its lease, the callback is discarded and the
request is fail-closed.

The command is intentionally Beta-only. Stable and Release Candidate do not
start the watcher and their deployment paths do not install this helper.
