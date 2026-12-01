# Screen recovery evidence and gotchas

- The HUB mode chooser's four stacked parchment buttons are a structural visual signature. Its real parchment faces can be brown and dim, so calibrate the pixel threshold against captured client frames instead of requiring bright-neutral pixels. Classify that signature before interpreting global OCR for deck or pack text, because text from unrelated regions can be noisy or stale. During the first 60 seconds after a matchmaking Start dispatch, recovery may accept positive matchmaking/game progress but must not change modes from menu OCR; this prevents a slow startup probe from overwriting the in-flight mode-entry sequence. Preserve the one authorized Traditional Battle entry action, allow queue start without rank preflight, and keep rank enforcement post-mulligan.
- On a fresh startup probe with no current Power.log session, recognize the Battle.net launcher home as named handoff progress and defer without OCR, input, readiness, or unresolved-UNKNOWN escalation. When the Hearthstone four-button HUB chooser appears, classify it from the exact visual signature without broad OCR; only its fresh same-PID/HWND chooser proof may authorize the one Traditional Battle entry action. Keep the platform-close deadline longer than the bounded startup visual probe so the normal launcher-to-client handoff does not emit a false readiness timeout; retain a finite deadline and fail-closed input gate.

## Required evidence

- Capture authority is stronger than a matching Hearthstone PID/HWND. When a
  target client fills a display, enumerate visible top-level surfaces before
  classification and input. A visible foreign full-screen surface covering the
  target is a hard veto for pre-session or empty/unbound-Power.log captures;
  `WindowFromPoint` ownership and target metadata alone cannot authorize the
  pixels. If enumeration fails, fail closed and keep the frame UNKNOWN. During
  an authoritative current-session Power.log capture, a foreign process that is
  genuinely behind the target is allowed, but a foreign surface above the
  target remains a veto. Never treat a compositor/foreground mismatch as a
  Hearthstone observation or send input from that frame. Regression coverage
  must retain the v833 Delta Force fixture
  `foreign-fullscreen-delta-force-20261127-235457.png`, plus the background-
  process/current-session allow case and the enumeration-failure veto.

- The Beta upstream stale-screen probe must populate its visual signature with
  `StartupQuestOverlayVisualClassifier` and let that exact event-quest match
  outrank OCR and background deck/menu labels. Regression-test both the captured
  live event-quest frame and the shared recovery dispatch callsite; if the
  classifier is false, `SCREEN_RECOVERY_UNRESOLVED` must include the probe
  purpose, classifier result, and frame dimensions. Never send top-left clicks
  or restart unless a fresh same-window capture confirms the exact modal and a
  safe HUB or current-session Tournament `FILL_DECK` context. Keep the three
  click attempts, 60-second re-probe stage, and active-game/queue/result/pause
  fences covered by deterministic tests. For current-session Tournament
  `FILL_DECK`, the 15-minute matchmaking input-intent history alone is not
  active queue evidence; only a recently observed matchmaking screen, the
  60-second input race guard, or current `matchmakingSearchVisual` blocks.
- After a top-left Event Quest dismissal, release the startup-action fence only
  from a fresh, foreground-authorized same-PID/HWND frame that confirms the
  overlay is gone and structurally identifies the HUB mode chooser (or an
  independently verified safe deck/empty-login transition). UNKNOWN or
  ambiguous screens, active game/queue, reconnect, terminal/rank cleanup,
  pause, or non-working state must retain the fence. Log the detected evidence
  and each release/block reason so a visible chooser cannot remain hidden
  behind stale internal LOGIN state.
- The one-use Event Quest dismissal scope is action-specific: it may authorize
  only `recovery.startup-quest-overlay.top-left` through the permit-bound
  `MouseUtil` consumer. It must never open generic `mouse.left`, Hub promo/ad,
  mode-selection, queue, or gameplay input while the startup quest fence is
  active. Emit a structured block reason for stale permit, PID/HWND/focus
  drift, pause, queue/game contradiction, or a second use of the permit; a
  successful `SendInput` must remain distinct from a fresh overlay-gone proof.
- Beta v4.16.752 live evidence (2026-11-08): Event Quest recovery's accepted
  `(0,0)` top-left click was followed by a fresh capture with the overlay gone
  and `hub-mode-chooser-visual`; the modal dismissal itself worked. Earlier
  Tournament/FILL_DECK probes were correctly blocked because neither a verified
  terminal outcome nor a verified empty current Power.log existed. After a
  clean LOGIN/empty-log restart, the bounded first-stage minute elapsed before
  dismissal. The final deck-selection frame visibly showed `狂野对战`, but its
  Wild title-template mean RGB delta was 1.28 against a 1.0 exact-match limit
  (Standard delta 12.84); OCR returned only five characters and UNKNOWN. Mode
  confirmation must try a clearly separated nearest title-template match
  before OCR. Regress the exact saved frame, confirm WILD and fresh same-window
  Start readiness, and keep `SendInput accepted=true` distinct from a confirmed
  game start. Do not attribute this incident to HIDE_TASK_RECT geometry: the
  accepted Beta top-left click was followed by the observed safe transition.
- Keep deck Start authority tied to a fresh exact deck capture and configured
  mode; do not relax its expiry to cover the automatic-deck-completion click
  sequence. A rejected final Start click is not evidence that queue entry
  failed: a later fresh authorized `MATCHMAKING` screen is authoritative and
  must reconcile lifecycle queue intent and the terminal queue-input fence.
  Log physical click acceptance separately from screen-confirmed queue entry.
  Unknown OCR cannot reconcile queue intent, and a long OCR probe must not
  silently renew Start proof.
- The normal Tournament Start consumer must mint a fresh exact deck/Start proof
  immediately before every physical Start click, including the final click
  after the automatic-deck-completion modal. A modal, UNKNOWN frame, stale proof,
  or active queue must remain no-input. When the fresh candidate capture already
  proves a current Power.log/session or `WarEx.inWar`, the Beta watchdog skips
  candidate OCR and defers to the active-game fence. A fresh visual search
  frame, a recently authorized search screen, or the bounded 60-second
  queue-entry guard must likewise skip candidate OCR and defer to the active-
  queue fence. The long 15-minute input-intent history alone must not trigger
  this shortcut. This prevents a progressing game or queue from producing
  repeated 12-second OCR timeouts without weakening queue safety.
- For the Beta previous-ranked-win startup confirmation, let an authorized
  `IDLE_CLIENT_PROBE` in LOGIN recognize the exact win sentence from the
  dedicated bounded ROI, but treat that frame as classification evidence only.
  The acknowledgement must recapture the same verified PID/HWND as a fresh
  `STARTUP_CLIENT_PROBE`, confirm no current session/game/queue, and match the
  centered modal plus stable confirm-button visual before issuing the one-shot
  button permit. Generic or UNKNOWN modals remain no-input. Keep the saved live
  2026-10-30 modal screenshot as a regression fixture so ROI and OCR changes
  cannot send this known terminal confirmation back through the slow generic
  multi-ROI scan.
- Terminal result recovery must never send Escape to advance or clear a result:
  Hearthstone uses Escape to open the in-game menu over the victory panel. When
  a fresh authorized same-game frame verifies that menu, permit the existing
  bounded center Continue click only if the Continue band is visible in that
  same frame. Unknown menus, missing button evidence, stale captures, pause,
  changed game, or invalid terminal capability remain no-input. Preserve a
  screenshot-backed regression for the victory-under-menu state and verify the
  subsequent destination from a fresh capture.

Every `ScreenStateRecovery` trigger attempts a screenshot before safety gates
and records one structured log trail containing `runId`, `sessionId`, trigger,
elapsed time, observed/target state, provider, action or block reason, and the
exact screenshot path. `STARTUP_PROBE` is observation-only; it must never send
input. `TIMEOUT_RECOVERY` may dispatch a mode recovery only after the state is
still current and the detector confidence gate passes.

The important log events are:

- `SCREEN_RECOVERY_CAPTURE`
- `SCREEN_RECOVERY_TRIGGER`
- `SCREEN_RECOVERY_OBSERVATION`
- `SCREEN_RECOVERY_ACTION_GATE`
- `SCREEN_RECOVERY_ACTION`
- `SCREEN_STATE_CORRECTED`
- `SCREEN_RECOVERY_FAILED` or `SCREEN_RECOVERY_UNRESOLVED`

When a screen is recognized as `HOME` while the mode is already `HUB`,
`Mode.recover(..., enterStrategy=true)` explicitly re-enters the HUB strategy.
Without that branch, canceling stale work while leaving the mode unchanged can
produce a visible HOME screen with no follow-up action.

## Retention and safety

The compact ring is `debug-screenshots` under Beta's selected artifact root;
non-Beta channels retain `log/debug-screenshots`. It is the only directory
managed by the retention policy. Defaults are 60 files, 256 MiB total, and a
1.5 second write cooldown. The persistent keys are:

- `SCREEN_RECOVERY_SCREENSHOT_MAX_FILES`
- `SCREEN_RECOVERY_SCREENSHOT_MAX_BYTES`
- `SCREEN_RECOVERY_SCREENSHOT_COOLDOWN_MS`

Oldest files are evicted first and each eviction emits
`DEBUG_SCREENSHOT_EVICTED` with size, limits, and path. Writes are serialized
so concurrent recovery/watchdog captures cannot corrupt the retention pass.
Unknown-state archives, run ledgers, final-victory evidence, user `config`,
`data`, `log` history outside this directory, `plugin`, and backups are outside
this deletion boundary.

## Beta result and storage recovery

- For Beta `script.ini`, configure ini4j escaping before loading the file, then
  keep its backing file attached for the normal store cycle. Windows path
  separators and spaces must survive read/store/reload unchanged. If either
  startup path is invalid, recover only `GAME_PATH` and `PLATFORM_PATH` from a
  single unambiguous legacy backup pair whose game directory and platform
  executable both exist. Never infer separators from damaged values. Invalid
  Beta startup paths must stop the bounded platform retry stage without
  pausing; show the repair action and wait for an explicit Start retry. Keep
  path validation, backup recovery, and retry stopping Beta-only.
- After complete current-game terminal proof, a fresh authorized
  `DECK_SELECTION` or `MATCHMAKING` observation may clear the Beta queue-input
  fence only after the mandatory surrender and terminal-cleanup guards are
  clear and no game is active. Keep the Power.log terminal-tail fence until a
  new `CREATE_GAME`; clearing queue-input recovery must not release stale-tail
  parsing or add a pre-mulligan rank gate.
- In terminal result cleanup, classify the centered game-menu overlay before
  destination detection or Continue-band dispatch. Support both the current
  three-button menu and the older two-button Options/Exit layout. With fresh
  authorized pixels and valid same-game terminal proof, permit one Escape
  dismissal attempt, then require a new authorized capture before any result
  Continue action. Never click Concede, Options, or Exit as recovery controls.

- A callback that first sees `FINAL_GAMEOVER` without a terminal `PLAYSTATE`
  starts the bounded result wait. Every later `GAME_OVER` callback must reread
  the current Power.log terminal marker; never return early solely because the
  wait has started. A later current-player `WON`, `LOST`, or `CONCEDED` releases
  the wait immediately. Regress the initial-UNKNOWN then final-WON callback
  sequence and retain the timeout case.
- A complete current-game Power.log tail may reconcile Beta from stale
  `FILL_DECK` only when it contains current-session `PLAYSTATE`,
  `FINAL_GAMEOVER`, and `STATE=COMPLETE`, local ownership is verified, and no
  active war remains. This is one bounded result cleanup attempt. Unknown OCR
  or screenshot I/O failure cannot erase that proof. A fresh positive
  `MATCHMAKING` screen still blocks duplicate queue input; terminal proof
  supersedes only uncertain stale search evidence. Clear previous queue
  evidence at the terminal boundary, and allow a new queue intent to replace
  the prior terminal input fence.
- Canonical Beta launch selects a non-runtime fixed volume with at least 5 GiB
  free for the main Logback file, launcher selection log, and guardian state.
  The launcher passes the selected paths into the JVM and refuses to start if
  no such volume exists. JVM temp and diagnostic artifacts also stay on a
  non-runtime volume. If artifact reserve is unavailable, screenshot and OCR
  image saves fail closed with a reason; they never fall back to C:. Existing
  C: log and screenshot history is retained. Test the selected paths and the
  low-space refusal with fixed-volume fixtures.
- Artifact-producing tests use `BetaArtifactStorage.usableSpaceOverrideForTest`
  to provide deterministic reserve evidence while still writing and checking
  real PNGs in isolated temporary directories. The override defaults to null,
  so production always checks the real FileStore. Restore it after each test;
  never lower the production 5 GiB threshold or rely on incidental free space
  in `java.io.tmpdir`.

## Gotchas

- After authoritative same-game terminal proof, a fresh exact-window capture may use the calibrated lower-center Continue band before OCR. This lets Victory variants with a visible Continue control remain `UNKNOWN` without waiting on slow full-screen OCR; it permits only the bounded result sequence and never infers win/loss/rank. Revalidate that the authorized frame is no older than 25 seconds at dispatch, matching the bounded observer stall budget.
- Missing process state can make `WarEx.inWar` and phase latches stale. Clear those fences only when the game process is absent and the mandatory surrender is no longer pending with terminal cleanup proof retained; never clear a pending surrender or infer terminal proof from an empty/unbound Power.log.
- When diagnosing latency, separate OCR provider duration from time until an input or state transition. Health polling at 6–38 seconds is not by itself user-visible delay; repeated `terminal-result-cleanup-pending` blocks before the coordinator starts are user-visible. Record first block, coordinator start, and confirmed destination as separate timestamps.
- Beta stale-client observations may reuse OCR text only when a newly authorized frame has an exact SHA-256 match across every pixel and dimensions, and the Hearthstone PID and HWND are unchanged. The fresh capture remains the authority for any decision; the cached OCR string is interpretation only. Any pixel, process, or window change evicts the one-entry cache and runs OCR again, so reconnect/modal overlays are still checked before a menu classification. Never use the visual sample hash or an elapsed-time cache as a substitute for exact frame equality.
- The 2026-10-27 Beta log measured stale `DECK_SELECTION` OCR at 12.7–19.0 seconds (`ocrTotalMs`; 14.4–21.0 seconds total probe) while the game was outside a match and the screen remained unchanged. `SCREEN_RECOVERY_OCR_ROI_TIMING` now reports the individual OCR region timings for future diagnosis. Repeated exact-frame probes should report `ocrPath=BETA_EXACT_FRESH_FRAME_REUSE` and spend only the fresh-frame fingerprint cost; new frames must continue through the full targeted modal/menu OCR set.
- In the same incident, `FINAL_GAMEOVER` was logged at 08:47:05.804, cleanup started at 08:47:10.274, and the first bounded Continue dispatch occurred at 08:47:16.594. The 10.79-second total includes 4.47 seconds before cleanup starts and the planned 5.76-second initial dispatch wait. Later Continue dispatches were 5.66 and 6.92 seconds apart; the minimum 5-second post-click observation interval is intentional safety pacing and remains covered by `TerminalResultSequenceControllerTest`. Do not reduce it without equivalent fresh-frame post-click coverage.
- A startup action can be the first dispatch attempt after an accepted result even when the named missing-game recovery action was never queued. Before any `startup.*` dispatch, release the stale terminal-cleanup fence only when the Hearthstone process is absent, terminal-cleanup proof was already accepted for that game, and no mandatory surrender is pending. Keep pause/work-window checks and ordinary startup input authorization after reconciliation. Regress both pending-surrender and still-live-process cases.
- Beta v4.16.679 report (Power.log session `Hearthstone_2026_10_24_19_05_28`): gen2 first cleanup block 19:13:23.161 to coordinator start 19:14:55.304 = 92.1s, destination 19:15:44.301 = 141.1s total; gen4 19:22:26.218 to 19:23:10.655 = 44.4s, destination 19:23:56.856 = 90.6s total; gen6 19:32:41.274 to 19:33:56.817 = 75.5s, destination 19:34:37.148 = 115.9s total; gen10 19:50:30.810 to 19:51:54.283 = 83.5s, destination 19:52:33.751 = 122.9s total. These intervals identify the pre-coordinator cleanup gate as the primary user-visible wait; coordinator-to-destination still takes 39.5–49.0s. The gen10 source log and saved screenshot were subsequently inspected below; the other supplied intervals remain incident evidence.
- The saved Beta gen10 trace was subsequently inspected at `Hearthstone Script Beta/log/hs_script.log`. It records late same-session terminal reconciliation at 19:50:25.262 (`gameIdentity=5:laz#12793`, `ownPlayState=LOST`, `ownConceded=true`, `capabilityIssued=true`), followed by a visible result-page Continue loop issuing generic `recovery.left` clicks that `ActionDispatchGate` rejected every ~1.08s. Hearthstone PID 83656 remained alive. The authorized capture at 19:51:42.511 showed `resultContinueGrayLight=0.040`, `resultBannerLowSaturation=0.492`, `loadingCentralDark=0.277`, `resultBannerWarm=0.402`; the screenshot is the defeat page with “Click to continue”. The wrong cause was waiting for stale-state recovery to later classify this already-proven result page. The missing-client startup-fence optimization cannot affect a live PID.
- Beta-only prevention: when late Power.log reconciliation accepts complete terminal proof, inspect the exact live PID/HWND and current same-game log identity immediately. Promote to the bounded `terminal-result.dismiss` worker only when a fresh authorized capture confirms the result page and Continue band, cleanup capability is valid, work is enabled, and no mandatory rank-surrender fence remains pending. Unknown/stale captures, absent process/window, identity mismatch, pending surrender, and all ordinary gameplay/queue actions stay denied. The bounded worker performs its own fresh post-input checks. Regression coverage includes the exact four-region gen10 screenshot signature and an allow/deny matrix for session proof, capture freshness, rank fences, channel, and action name.

- A trigger is not an action. Always inspect `SCREEN_RECOVERY_ACTION_GATE` to
  tell whether safety, state freshness, startup policy, or a missing strategy
  blocked input.
- Beta missing-client recovery has two separate timing boundaries: the
  always-on monitor observes the 120-second no-client grace on its own
  dedicated daemon scheduler, then its final-gate/serialized restart
  continuation uses a separate dedicated daemon executor. Neither clock may
  wait behind the shared OCR/screen-recovery pool; otherwise a saturated
  capture queue can silently stretch the recovery interval. The monitor and
  continuation must still recheck exact Beta identity, guardian freshness,
  pause, active queue/session, and game-process absence; a permit or queued
  intent is not transport or launch confirmation. When no Hearthstone PID is
  present, the monitor must skip the uncorrelated native crash-dialog
  enumeration and proceed to the guarded missing-client policy; exact dialog
  probing is gated by the current game PID and downstream owner/window checks,
  and never dismisses a dialog without that identity. Every fixed-delay observation is
  exception-contained and logs `watchdog=RETAINED`; a tick that still reaches
  the 10-second cadence is logged as
  `BETA_STARTUP_RECOVERY_OBSERVATION_SLOW` so probe latency is distinguishable
  from scheduler starvation. RC retains its prior shared-pool behavior.
- Beta's current-session Power.log watchdog is independent of visual
  classification: when the exact live PID/HWND, current-session log lineage,
  and window are still verified, an unreadable or UNKNOWN frame must not reset
  or indefinitely defer the 120-second no-progress clock. Active matchmaking,
  pause, identity, guardian, terminal-proof, and session fences remain final
  vetoes. At the same boundary, a verified external modal dispatches the
  serialized restart immediately; legacy/RC modal behavior remains the
  prior dismiss-then-retry policy. Cover both rules at 119999/120000ms.
- `Mode.currMode == HUB` does not prove the HUB strategy is active. Recovery
  must request strategy re-entry when the visible screen is HOME.
- A throttled screenshot is an explicit diagnostic outcome, not evidence that
  the screen was captured. Use the preceding `DEBUG_SCREENSHOT_THROTTLED` log.
- Do not use an old debug screenshot or old Power.log with a new run ledger.
  Provider, screenshot, Power.log marker, PID, and build hash must share the
  same run id.
- Game-process liveness and a stale mode/phase are not evidence of progress.
  After launch, the current-session `Power.log` can remain empty; in that case,
  ordinary recovery must not foreground or click based on stale state. Keep a
  fresh, exact-window-authorized screenshot classification path available for
  a non-game state stalled for 60 seconds, including `Mode.NONE` during
  startup, and allow input only for a recognized safe
  screen with current state confirmation. `UNKNOWN` probe retries must end in
  bounded recovery, never an indefinite defer loop. A client restart is
  permitted only after two fresh authorized observations at least 60 seconds
  apart show the same UNKNOWN screen on the same PID/HWND with perceptual
  distance at most two bits, the current-session Power.log is absent, and
  independent evidence confirms no active matchmaking. Changed identity or
  screenshot resets the timer; unavailable queue evidence, a current session,
  active game, terminal state, or recognized matchmaking defers the restart.
  The action is a no-input, no-pause client restart. Preserve active
  matchmaking/game state and manual F2 pause semantics. Lock these rules
  with deterministic tests for the stale-probe authority and bounded UNKNOWN
  policy before changing lifecycle/reconnect recovery. For the generic offline
  dialog, click only the recognized Reconnect control; never click Cancel while
  a recoverable match may still be connected, and escalate a stalled spinner
  with an automatic no-pause client restart after the bounded retry budget.
- The launcher owns a single-instance guardian outside the JVM because no
  in-process watchdog can recover after Java exits. The app writes a fresh
  `log/guardian-state.json` heartbeat with its run intent; explicit shutdown
  writes `STOPPED`, manual F2 pause writes `PAUSED_MANUAL`, and only a fresh
  `RUNNING` heartbeat can authorize a bounded script relaunch. The guardian
  never terminates Hearthstone: when its process is present it restarts only
  the script, and otherwise normal startup owns launching Hearthstone. Keep
  cooldown, per-hour restart budget, runtime mutex, launcher logs, and tests
  for explicit stop, manual pause, active-game preservation, and duplicates.
  Intentional JVM exits outside the normal shutdown path (including unsupported
  AOT/native startup) must record `STOPPED` with a reason before exiting.
  This launcher supervisor survives Java termination but not its own forced
  termination, user sign-out, or machine restart; those cases require an
  external service or Scheduled Task, which is intentionally not installed by
  this change.
- A direct manual Start click after Test Run expiry must call the configured
  bounded startup-window path again and log the decision/result. The expired
  lease itself grants no time. Active game, terminal, and recent queue evidence
  must be recorded as resume-existing-session state so Start does not discard
  or restart the live client. A closed schedule and closed startup window must
  produce a visible explanation without dispatching Start.
- A visible HUB is not, by itself, a completed startup handshake for closing
  Battle.net. Keep the platform alive through HUB and hand off only after a
  later confirmed startup phase (or authoritative in-game state); startup tests
  must retain the no-existing-Hearthstone-process launch path.
- Before the current session `Power.log` is ready, terminal and mulligan flags
  retained by the previous `WarEx` model are not authoritative blockers for a
  read-only screenshot probe. The independently observed active-game fence
  remains enforced.
- The process-wide action dispatch gate must stay closed to Login, HUB,
  Tournament, mulligan, strategy, recovery, and random/test mouse input until
  either the exact current-process `Power.log` is ready or a fresh authorized
  startup capture positively confirms a clean online menu for the same PID and
  HWND. Do not infer readiness from process liveness, mode selection, an empty
  log, or an underlying menu visible behind a modal. A current `WarEx.inWar`
  state requires current-session readiness before gameplay input, so the new
  match can start from Tournament but must reach the fresh active-game rank
  preflight before mulligan/gameplay input. Offline startup remains blocked
  except for one short-lived permit bound to the current PID, HWND, and exact
  Reconnect button point; issue it only after a second fresh, foreground- and
  pixel-authorized capture positively identifies `RECONNECT` and no active
  game or matchmaking evidence. The Yogg `SERVER_UNAVAILABLE` page never grants
  that permit. Unknown or reconnect-failure dialogs keep ordinary input
  blocked and use bounded no-pause restart/visible-alert policy. Add dispatch
  regressions for Login/HUB/Tournament/mulligan before readiness and recovery
  pass-through after a fresh online menu/session; include the captured
  disconnect attachment and the Yogg fixture to prevent classifier conflation.
- A manual Start request while already working must explicitly rearm a stale
  startup/recovery chain when the current game session is not ready. If Start
  changes the pause state, let the pause listener perform the single scheduled
  start dispatch; do not race it with a second `Core.start`. An expired Test
  Run lease is not authority to start outside both the schedule and the
  configured startup window.
- A complete, current local terminal result (`CONCEDED`, `WON`, or `LOST` with
  the final game-over marker and complete log) may release a stale rank or
  mulligan barrier for terminal-screen dismissal only. It must not grant
  ordinary gameplay input; keep the action-dispatch fence active until cleanup
  finishes. Incomplete or contradictory terminal evidence stays blocked.
- For the upstream comparison used during this recovery, the exact public
  `main` ref was `644a0a7c2ed417684d8e33c132c8c11733bc35f2`. Its reconnect
  retry primitive remains useful, but its idle-time direct restart is not
  sufficient evidence for this stale-session case. Keep bounded screen
  classification and current-session/game fences around any restart policy.
- Automation-originated failure, watchdog, reconnect, mode-confirmation,
  missing-log, missing-deck, and startup paths must not synthesize a pause.
  They may stop an unsafe stage, retry within a bound, or show an operator
  notice while preserving the user's pause state. Pause transitions remain
  manual controls; shutdown-only pause-state cleanup is not a running recovery
  action. Keep regression coverage over every production pause call site.
- The Hearthstone page reading `Yogg has devoured the server again. Please
  check back later!` is `SERVER_UNAVAILABLE`: classify it as non-game startup
  state and send no input. The 2026-10-25 incident screenshot showed legible
  parchment text while the shared Chinese OCR path returned unrelated glyphs.
  Read the fixed parchment message ROI with `eng.traineddata`, behind exact
  Hearthstone process/HWND/foreground/pixel ownership. A fresh startup probe
  classifies `SERVER_UNAVAILABLE` without input. Other screens remain
  classification-only unless the exact fresh startup rules above prove a clean
  online menu or a separately authorized reconnect modal. A restart requires repeated exact Yogg observations for the same
  PID/HWND at least 60 seconds apart, no current-session Power.log, no active
  game or queue evidence, and remaining restart budget. Restart through the
  no-pause watchdog path, enforce the five-minute cooldown and three-restart
  cap, then alert while keeping monitoring active.
- Mandatory rank surrender has its own fresh settings-overlay probe schedule:
  after the dispatched gear click, inspect at five seconds and recheck uncertain
  frames every two seconds within the bounded probe window. The generic
  thirty-second stale-screen threshold must not delay this confirmation.
  Preserve the captured settings-menu fixture and assert the scheduled probe
  actually classifies the overlay before allowing the surrender click.
- Keep rank-progress continuation signatures tied to saved client frames and
  all four measured regions (Continue band, desaturated banner, center darkness,
  and warm-color ratio). A changed rank or board palette must add an exact
  screenshot fixture with both recovery classifiers tested; UNKNOWN result
  frames retain bounded observation/retry behavior and never count an accepted
  OS input as proof of transition.
- The Beta Platinum 10 rank-up page (2026-11-22 live frame) can overlap the
  broad Event Quest structural visual. Its calibrated four-region signature
  (Continue light, low-saturation banner, center darkness, and warm banner)
  must be evaluated before `EVENT_QUEST_OVERLAY` in both recovery classifiers.
  This is a read-only classification: it permits only the existing terminal
  result Continue/recovery path after authoritative Power.log proof. Chest,
  generic event-quest, unknown, active-game, queue, and paused frames remain
  fail-closed and must not be auto-dismissed or restarted by this signature.
- The Old Gods promo variant is a separate, exact visual authority. The
  `event-quest-promo-close-visual` signature requires the existing quest
  overlay structure plus the calibrated lower-center close-button ROI from
  the captured frame. It may issue only the one-use
  `recovery.startup-quest-overlay.promo-close` action at that button; generic
  mouse actions, mode changes, cancellation, and gameplay input remain
  blocked. If focus/OCR contention makes a fresh sample unavailable, retain
  only the same foreground PID/HWND authorized observation for the bounded
  candidate window; at 120 seconds the watchdog may restart only after its
  independent no-session/queue/game/pause/foreground fences pass. Keep
  `start-game-error` and reconnect modal frames as negative controls.
- The v4.16.698 Diamond 10 capture demonstrates that foreground/SendInput
  acceptance does not prove client consumption: the exact center Continue
  target `(960, 1020)` was inside the visible lower-center label, yet the page
  remained open. Keep the first defeat-page Continue and subsequent rank-page
  retries distinct. Replay the captured 1920x1080 rank-10 frame through both
  screen classifiers and the real bounded sequence controller; it must select
  `RANK_PROGRESS`, permit only a fresh authorized retry, and stop only after a
  positively observed destination. Never spend retries from one stale frame or
  treat dispatch acceptance as a transition.
- If the Hearthstone process disappears after complete terminal Power.log
  evidence, both the recent matchmaking-intent latch and the derived stale
  terminal-state latch may be released for the bounded configured starter
  chain. A recently observed active matchmaking screen remains an unconditional
  blocker; only stale matchmaking input intent may be superseded by complete
  proof. Release the terminal-result action fence only at the same missing
  process + complete proof boundary, then recheck guardian identity/heartbeat,
  pause, recovery generation, process absence, and action dispatch at the actual
  callback. Test the policy result and invoke the configured starter callback
  with both stale terminal latches set, plus active-screen and incomplete-proof
  negative cases. Preserve the user's working schedule intent while reconciling
  the stale GAMEPLAY mode to STARTUP.
- Recent matchmaking input intent may fence missing-client restart while a
  launch or queue is still in flight. A complete terminal proof from the
  current CREATE_GAME segment may release that stale queue-intent fence after
  the Hearthstone process disappears. Keep active-game, terminal-state,
  current-session, launcher guardian, generation, and action-dispatch checks at
  the actual starter-chain dispatch boundary, and test both the policy decision
  and invocation of the configured recovery callback.
- Startup captures must OCR the exact reconnect title/status/message bands from
  their current client coordinates. The 2026-10-26 reconnect prompt moved its
  heading to y=.21-.27 and its status/body to y=.51-.68; the previous ROIs
  started below the heading and missed most of the message, so a blank-session
  reconnect remained UNKNOWN and the existing reconnect permit path never ran.
  If localized OCR remains garbled, require the combined fixed frame signature
  (dark centered panel, parchment title tab, warm Wi-Fi emblem, and both warm
  bottom buttons); the signature classifies the reconnect dialog but does not
  itself permit input. Keep the live frame at
  `src/test/resources/fixtures/screen-recovery/offline-reconnect-modal-startup-20261026-105925.png`
  and assert both the structural signature and upstream classifier return
  RECONNECT from the actual image. The overlaid Amazon sunset frame must fail
  the reconnect signature.
  The startup reconnect action still requires a second fresh, exact PID/HWND,
  foreground/pixel-authorized capture and its one-use permit; active game and
  active or recent matchmaking evidence block it.
- Startup modal recovery is not a generic permission to click through UNKNOWN.
  The 2026-10-26 Amazon Appstore sunset notice can be recognized by its dedicated
  title (`亚马逊应用商店支持调整`) and Close (`关闭`) ROIs, or by the exact
  OCR-independent card/logo/two-button visual signature tested against the
  runtime capture `amazon-appstore-sunset-notice-runtime-20261026-123653.png`.
  Visual recognition only permits the known Close-button coordinate after a
  second fresh exact PID/HWND capture; it does not authorize broad clicking.
  Do not use `currentSessionReady` alone to deny this permit: an attached
  non-empty Power.log can coexist with the startup modal. Require the exact
  fresh notice classifier, trusted window, no active game/queue, non-gameplay
  mode, and non-terminal state at both authorization and dispatch. The central
  gate should emit `startup.notice-dismiss`; ordinary `mouse.left` and
  `mouse.right` attempts remain blocked until menu proof exists. Diagnose
  `STARTUP_NOTICE_DISMISS_BLOCKED stage=...` before treating generic mouse gate
  logs as evidence the notice path ran.
  If neither signature matches, keep the frame UNKNOWN and send no click. A stable UNKNOWN lasting at least 60 seconds may escalate to
  the established client restart only after a fresh exact-window probe again
  reports UNKNOWN, with no active game, terminal state, or recent/visible queue
  evidence; retries are bounded and back off for 120 seconds, without pausing.
  Coalesce delayed restart callbacks and defer exhaustion alerts until the
  in-flight request finishes, so repeated observers cannot queue past the cap.
  Reconfirm a clean menu after any exact-notice click before granting normal
  startup input. Keep the screenshot at
  `src/test/resources/fixtures/screen-recovery/amazon-appstore-sunset-notice-20261026-104313.png`.
  When the notice postcheck sees the HUB mode chooser (`TOURNAMENT` visual and
  Traditional Battle menu text while script mode is `HUB`), preserve a
  process/HWND-bound `HUB_MODE_CHOOSER` proof. Do not record generic online-menu
  readiness for that screen: `TournamentModeStrategy` requires the narrow
  chooser proof to dispatch its one exact entry action. A later exact,
  foreground-owned `IDLE_CLIENT_PROBE` may refresh that same short-lived proof
  after the chooser classifier passes; generic idle screenshots and menu OCR
  alone remain insufficient. The offline regression constructs the chooser
  frame over search-like colors and verifies the proof route, dispatch gate,
  and queue exclusion. When the current process has an empty or unbound
  Power.log, `WarEx.inWar` is stale phase state and must not prevent the
  bounded startup probe or chooser proof; active-game fencing requires an
  authoritative current-session model. At dispatch, the process-bound chooser
  proof may bypass stale phase flags for `mode.select-traditional` only; keep
  generic clicks, matchmaking, and gameplay input blocked.
  The exact four-button chooser can also satisfy both the broad centered-panel
  and red/dark matchmaking pixel heuristics in the same capture. Treat the
  generic panel result as explained only when the same fresh frame structurally
  identifies the four-option chooser and does not identify the dedicated Event
  Quest overlay; suppress OCR only for that same exact chooser signature. Its
  same-frame queue-color hit is not active queue proof, but independent recent
  active-matchmaking evidence and the active entry guard remain hard vetoes.
  The regression fixture
  `src/test/resources/offline-ocr/screen-recovery/hub-mode-chooser-live-20261101-234632.png`
  reproduces both false positives and must pass through classification, exact
  PID/HWND one-use chooser proof, and the Traditional-only dispatch. Never
  replace that proof with generic online-menu readiness or loosen the ordinary
  click gate.
  Regression case: after the Amazon notice closes, the mode chooser can be
  classified as `TOURNAMENT` while the script is still in `HUB`. A generic
  `STARTUP_READINESS_RECONFIRMED` proof is not sufficient for
  `TournamentModeStrategy`; the postcheck must log
  `HUB_MODE_CHOOSER_PROOF_RECONFIRMED`. If the first proof expires, a fresh
  exact `IDLE_CLIENT_PROBE` may renew only the chooser action. The symptom
  `STARTUP_MODE_ENTRY_WAITING_FOR_PROOF ... mode=HUB` after a chooser observation
  means the proof was either recorded as the wrong kind or never minted; do not
  loosen the ordinary `mouse.left` gate.
  The read-only chooser reprobe must use the Beta candidate observation path:
  its structural four-button classifier runs before OCR and its fallback is the
  single-flight bounded OCR probe. Do not route this startup reprobe through the
  generic observer, whose legacy Tesseract fallback can block the mode-entry
  consumer long enough to expire the fresh proof. Keep the generic observer
  unchanged for ordinary matchmaking-input guards and non-Beta channels.
  UNKNOWN/modal captures stay input-free; preserve rank and terminal gates, do
  not block matchmaking on rank, and never synthesize a pause.
- An exact RECONNECT screen is classified from the fresh foreground capture,
  then passed through the regular screen-recovery route. The narrow
  `MATCHMAKING_ERROR_DIALOG_PROBE` may correctly return UNKNOWN for this
  non-matchmaking offline prompt; that result must not prevent the separate
  reconnect route from seeing the screen. After the bounded 60-second
  indefinite-reconnect policy fires, shut down/restart the client with
  `Core.restartFromIdleWatchdog()` without clicking Reconnect or pausing.
  Active game evidence requires both the `WarEx.inWar` latch and a non-empty
  Power.log proven to belong to the current Hearthstone process; an empty or
  stale log cannot make a stale latch authoritative. A fresh active-queue
  screen and terminal evidence also defer restart. The 15-minute matchmaking
  input intent is capture context, not proof the queue is still active. Keep
  the original reconnect age while a fresh queue briefly defers restart, so
  expired queue evidence cannot restart the 60-second grace period. The policy
  caps retries; a transient reconnect must not restart the client.
  Reconnect routing depends on `BETA_RECOVERY_EXTENSIONS_ENABLED`: disabled
  routes `ScreenStateRecovery.inspectAndRecover` to
  `UpstreamScreenStateRecovery`; enabled uses the Beta `ScreenStateRecovery`
  implementation. Keep both paths aligned: exact RECONNECT is classification
  only during a 60-second grace period, then restart Hearthstone without
  clicking Reconnect or Cancel. Require current-session authority for an
  active-game fence; a fresh queue screen and current terminal proof still
  defer restart. Reuse the persisted reconnect screenshot fixture and verify
  stale queue intent does not fence restart, while fresh queue/current game/
  terminal evidence does. `Core.restartFromIdleWatchdog()` kills/restarts the
  client without changing the script's pause state. The separate generic
  loading-screen threshold remains 120 seconds.
- Missing-client recovery must treat matchmaking/game latches as live-client
  evidence only while the exact Hearthstone process is present. If the process
  is absent, preserve the working/unpaused and guardian identity checks, wait
  the bounded startup grace, then use the configured starter chain even when
  recent matchmaking telemetry is stale. Never terminate or cancel a live
  queued client to recover a missing process.
- Terminal result cleanup has a 60-second progression target. Once an
  authorized frame shows the calibrated lower-center Continue band, classify
  defeat/rank-progress signatures from that frame and skip full-page OCR for
  the input retry. Keep the observer cadence above the bounded probe-budget
  floor. Frames without the band still require OCR to confirm a destination;
  matchmaking resumes only after fresh authorized DECK_SELECTION confirmation
  and its normal rank preflight.
- When a current foreground/PID capture confirms DECK_SELECTION, reconcile the
  same game's terminal cleanup capability before mode, deck, or queue actions.
  Unknown mode-title OCR does not confirm the requested mode and must block
  deck selection without pausing; after three unknown title observations it
  emits a bounded operator notice and returns without dispatching input. A
  positive mode mismatch also remains blocked with an operator notice. Notices
  are deduplicated by expected mode until a valid mode is observed; neither
  condition changes the user's pause state. A fresh deck-selection title and enabled Start control authorize
  only `matchmaking.start` after the observed mode matches the selected run
  mode. Do not carry the previous game's cleanup fence into the next queue.
  The selected-mode permit by itself cannot start a queue; the final click path
  must revalidate a fresh, same-window enabled deck Start proof. When title OCR
  is UNKNOWN, that proof may use a recent same-window selected-mode permit as
  secondary mode identity evidence.
  The startup mode-switch sequence uses generic mouse input after leaving the
  HUB chooser; the final dispatch gate can reject those clicks until a narrow
  mode-selector proof exists. Do not let upstream recovery call `startMatching`
  merely because the structural deck-selection classifier succeeded: it must
  first mint the fresh deck Start proof, and the production click path must
  recheck it immediately before input. UNKNOWN title OCR can use an independently
  selected same-window mode; a known opposite mode revokes that permit. We do not currently have an
  authorized capture of the tournament mode selector after opening it. A
  Standard deck screenshot may identify the mismatch, but cannot authorize
  selector or Wild-option coordinates; require a fresh selector screenshot and
  exact Wild-control classifier before either click. The supplied 1919x1079
  Standard deck frame matches the existing title template and is now accepted
  despite its missing final row/column. At the 1920x1080 client geometry,
  `CHANGE_MODE_RECT` maps to the format crest above the ranked portrait, not
  the rank badge. The supplied screenshot does not show the selector after
  opening or its Wild option, so automatic correction remains blocked pending
  selector evidence. Resume only
  after a new exact deck-selection capture confirms the configured mode. The visible tooltip
  `狂野模式套牌无法用于标准模式` with an exact deck-selection Start signature is
  a specific wrong-mode terminal state for the matchmaking-error probe: emit
  `OPERATOR_ACTION_REQUIRED`, send no confirm/Start input, and stop retry timers.
  Keep one error-dialog recovery task active so PaddleX latency cannot create a
  swarm of overlapping OCR probes.
- A victory page can leave all OCR/screen classifiers UNKNOWN even while the
  exact current game is complete and the authorized frame visibly contains
  Hearthstone's lower-center Continue band. Keep a distinct Continue-band
  observation; permit a bounded result-sequence input only with current
  capture authority and valid same-game terminal capability. UNKNOWN pixels
  without that band remain input-free. Include `continueBand` in each sequence
  observation so UNKNOWN-plus-control evidence is distinguishable from
  UNKNOWN-without-control in the live trace. If the Hearthstone process exits,
  the final startup dispatch gate must itself release `terminalCleanupPending`
  only when complete current-game Power.log proof or the already-minted
  same-game terminal-cleanup capability exists. Live process-owned game and
  matchmaking evidence remains a blocker. Complete proof may also override a
  stale `REPLACE_CARD` phase, but never an active game or queue. Preserve fresh
  guardian, generation, pause, and starter-chain checks, plus bounded retry/cooldown
  policy. Regress this exact `WON`/`LOST`/`FINAL_GAMEOVER`/`COMPLETE` tail,
  UNKNOWN-without-band rejection, UNKNOWN-with-band bounded input, and the
  gate's missing-process cleanup reconciliation with live-game/queue negative
  cases. The 2026-10-26 v4.16.703 victory screenshot was not available in the
  offline fixture tree; add it before claiming screenshot-level replay.
- Regression for the Oct 26 RC v705 incidents: an already accepted terminal-
  cleanup capability remains durable proof if the game process exits and the
  old Power.log can no longer bind as the current session. With no game process,
  ignore process-owned `WarEx.inWar` and recent-screen matchmaking latches for
  stale cleanup reconciliation; a still-live process/queue and a pending rank
  surrender remain hard blockers. Keep fresh guardian identity/heartbeat,
  running schedule, pause, recovery generation, starter-chain, and cooldown
  checks before restart. The paired Victory case measured
  continue=.040, low-saturation=.372, center-dark=.363, warm=.500: it is not a
  known defeat or rank visual signature, but the lower-center Continue band
  must yield UNKNOWN+continueControl and skip the slow OCR request. Dispatch
  remains bounded and requires the same-game terminal capability plus a fresh
  exact foreground/PID capture. Offline incident evidence and those four
  screenshot measurements are in
  `src/test/resources/offline-ocr/result-flow/rc-v705-terminal-recovery/incident-evidence.txt`;
  the original Victory PNG was not present in the integration checkout, so this
  is a measurement-level regression, not a pixel screenshot replay.
- Tess4J writes intermediate TIFF images through the JVM's `java.io.tmpdir`.
  Keep Beta's canonical launcher passing a private `-Djava.io.tmpdir` on a
  fixed volume with at least 1 GiB free, selected before the JVM starts; record
  that path in `launcher-selection.log`. This policy must be conditional on the
  Beta manifest so RC and Stable retain their existing temp configuration. Do
  not treat OCR `I/O error writing TIFF` as an empty classification: record
  capture/save, targeted OCR, secondary OCR, decision, and total durations even
  when OCR throws. Retain the bounded visual matchmaking detector and queue
  preservation if OCR or screenshot persistence fails. Regress Beta/RC channel
  separation and the no-capacity fail-closed case in
  `tests/BetaTempDirectoryPolicy.Tests.ps1`.
- Keep Beta's bulky diagnostic image and replay artifacts separate from its
  canonical runtime tree: the launcher selects a fixed volume with at least
  20 GiB free and uses `HearthstoneScriptArtifacts\Beta\<runtime-key>` for
  `mcts-replay`, `unknown-states`, `game-results`, and `mulligan`. The runtime
  key isolates separate Beta installs. Never migrate, delete, or overwrite the
  existing C: history as part of this routing. If no volume meets the primary
  threshold, use `<runtime>\log\beta-artifacts` only when its volume has at
  least 5 GiB free; otherwise mark artifact writing disabled for the new
  process and keep application logs and runtime data on their usual paths.
  Every routed writer must preserve a 5 GiB free-space reserve so artifact
  growth stops before exhausting the selected volume. Existing MCTS 50-game
  and unknown-state 100-images-per-category/day retention limits remain the
  only deletion behavior; game-result and mulligan writers stop at the reserve
  without deleting history. RC and Stable must receive no Beta artifact root.
### Beta guardian health evidence

- A fresh guardian heartbeat does not prove the app is progressing. Beta guardian snapshots also record the selected `hs_script.log` path, last-write UTC time, and file age; a stale/missing app log is surfaced as `ALERT_STALE_APP_LOG` without stopping or restarting the process.
- When the launcher observes its child exit and no restart is authorized, it must atomically reconcile only that exact PID/start-time/deployment marker to `EXITED`, record the exit code/time and last app-log write, and set the matching guardian state to `STOPPED` with unknown health. A stale PID marker must never claim `RUNNING` after observed process exit.
- Guardian health log lines must be formatted from the actual values and tested for literal `{0}`-style placeholders. Beta app-log checks must not change RC or Stable behavior.

### Beta post-result transition latency

- Diagnose post-result delay from the per-stage timings, not elapsed time alone. Keep the intentional result-screenshot animation wait separate from authorized capture, image save, visual classification, and each OCR ROI duration. A slow OCR pass is not evidence that the result page is still visible.
- On the Beta upstream OCR path, probe the exact deck-selection title ROI first. It may short-circuit only for a fresh authorized capture with confidence at or above `FreshPostResultDestinationPolicy.MIN_CONFIDENCE` and no centered modal. Matchmaking, rank reward, unknown screens, and modal-covered deck geometry must continue through the existing recognition and exact destination confirmation path; a Continue input never counts as confirmation.
- A settings-settle policy change is effective only after the corresponding Beta manifest-backed artifact is deployed and its runtime lineage is verified. In traces, distinguish the settle timer from subsequent foreground reacquisition and authorized capture time; do not attribute the latter to the timer.

- Beta reconnect regression (2026-10-28 22:14): the exact current capture was
  `RECONNECT confidence=94 evidence=reconnect-dialog-structural-visual`, but a
  recent prior MATCHMAKING screen kept the queue latch active and deferred the
  60-second no-pause restart even though the current Power.log was empty and
  current screen was not a queue. When an exact reconnect frame is confirmed,
  clear the prior active-queue-screen latch before evaluating restart; keep
  authoritative current-game and terminal-result fences. The long matchmaking
  input-intent window is historical only and must never independently veto
  this reconnect restart. Regress a recent queue-screen latch plus retained
  input-intent history through the 60-second restart, and retain negative cases
  for a current queue, authoritative live game, and terminal proof. No
  reconnect click or pause is part of this escalation.

- Beta startup deck-selection regression (2026-10-29): when broad OCR returns
  UNKNOWN but a fresh, exact client capture has the fixed enabled Start-control
  visual, no modal/quest/queue visual, and a configured deck, classify only the
  deck-selection screen. The Start proof still requires an independently
  confirmed configured format. For an exact Standard page with configured
  Wild, the opposite-mode screenshot may authorize only opening the visible
  upper-right mode crest. Capture the same PID/HWND again; click Wild only when
  that fresh centered selector modal visibly identifies Standard and OCR finds
  Wild inside the exact configured Wild-control rectangle, under a five-second
  PID/HWND-bound selector-control proof. Generic Wild text elsewhere on the
  screenshot is not target proof. A deck page mismatch alone must never
  authorize the Wild-option coordinate. Never
  pre-click a format option with a right-click because it can dismiss the
  selector. Recheck the mode after selection before deck selection or Start,
  and retain
  active-game, current-queue,
  terminal, exact-window, and post-mulligan surrender fences. Regression must
  use the saved live frame and assert that only the crest dispatch is reached,
  then require the fresh selector proof before the Wild dispatch; keep
  `matchmaking.start` blocked until the subsequent mode and deck proofs exist.
  Commit the one-attempt recovery budget only after the final mouse dispatcher
  accepts input. A stale screen or rejected dispatch releases the reservation
  so a later fresh probe can retry. Unknown OCR never means the deterministic
  click succeeded: fail closed unless a fresh visible mode identity is found.
  Use title-bar visual templates for Standard and Wild when title OCR fails.
  After configured-mode correction is accepted, schedule a fresh
  process/window-bound mode probe. Do not treat the click or the old
  deck-selection capture as proof that the configured format is now selected;
  only a subsequent fresh mode confirmation and deck-selection capture may
  authorize Start. The selected Wild deck's gray incompatibility tooltip is a
  fixed hover card above the deck list, not a centered blocking dialog. The
  tooltip alone cannot authorize mode correction; exact visible opposite-format
  title evidence plus independent configured-mode confirmation is required.
  Never waive the centered-panel veto for Start or another action.
- The generic idle stuck-screen ladder applies only to a fresh, exact-window,
  same-screen UNKNOWN blocker (using perceptual identity), exact reconnect dialog, or structurally
  confirmed HUB mode chooser in a confirmed non-game, non-queue state. A HUB
  chooser requires its dedicated visual signature and Mode=HUB; OCR labels such
  as PACKOPENING or HUB alone cannot qualify. Event Quest retains its dedicated
  exact-overlay recovery path.
  After 60 seconds, click the exact client origin three times, logging each
  dispatch and re-capturing after the sequence. For known screens, continuity
  uses semantic classification and mode evidence (for deck selection, expected
  and observed format); perceptual hash is only a fallback for UNKNOWN.
  Animation or glow noise cannot reset the ladder. A proven semantic state
  transition ends it. If the same blocker remains for another 60 seconds, re-capture and
  recheck every game/queue/pause/terminal/window fence immediately before the
  no-pause client restart. A confirmed deck-mode mismatch first gets one
  bounded configured-mode selector correction, then enters this ladder if the
  same opposite mode persists. Event Quest, results, gameplay, queue and pause
  remain owned by their dedicated recovery paths. Exact
  reconnect uses the staged top-left-only ladder; never click Reconnect or
  Cancel. Reconfirm current PID and Power.log/session evidence immediately
  before its final restart. Known-screen identity must tolerate
  small animation/glow changes but distinguish a real screen transition; it is
  bound to PID/HWND rather than lifecycle phase labels.
- The Beta candidate watchdog also recognizes the exact opponent-disconnect
  start-error/reconnect-failure dialog and the three terminal season-rank
  reward stages as bounded same-screen restart candidates. They must remain
  unchanged in a fresh authorized PID/HWND capture for 119999/120000 ms before
  the full no-pause close-and-starter restart is eligible. The disconnect
  dialog is pre-session-only; season-rank reward restart requires current
  Power.log/session plus terminal proof. Active gameplay, queue evidence,
  mulligan, pause, missing capture, and OCR exceptions all resolve to WAIT or
  a structured fence reason—never input or restart.
- A Beta `FILL_DECK` candidate never promotes arbitrary OCR-`UNKNOWN` to a
  restart target. If a fresh capture is temporarily missing, classify it as
  `WAIT_UNCERTAIN`/`observation-missing`; preserve the same exact PID/HWND
  DECK_SELECTION episode only across the bounded 45-second capture gap, then
  require a fresh baseline. Do not conflate missing capture with active
  matchmaking; a real current queue visual/session remains a separate hard
  fence. Manual F2 pause remains a hard veto even after a candidate has aged
  past 120 seconds.
- A post-game Event Quest overlay can leave the in-memory Tournament phase at
  `FILL_DECK` after `WarEx` cleanup. Permit its exact top-left dismiss only
  when the fresh foreground-owned client capture confirms the structural Event
  Quest card and the current-session Power.log has complete terminal markers
  plus a locally verified `WON`, `LOST`, or `CONCEDED` outcome. This terminal
  exception is limited to Tournament/FILL_DECK; it cannot override active
  gameplay, a current matchmaking screen or short race guard, pause, or either
  mandatory-rank-surrender guard. After each dispatch, capture and classify
  again: accepted SendInput is not proof that the card or game menu changed.
  Restart at most once per automation run and semantic underlay; a repeated
  post-restart overlay logs an alert and stops automatic restarts. Regress the
  `FINAL_GAMEOVER` + stale `FILL_DECK` path with exact overlay, incomplete or
  unowned terminal log, false overlay, failed foreground proof, active game,
  active queue, pause, accepted click without visual transition, verified
  transition, and restart-cap exhaustion.
- After a Hearthstone restart, an Event Quest card can cover the startup menu
  while the model still says `LOGIN|FILL_DECK` and the current Power.log is
  empty. This is a narrow recovery exception only: bind the readable zero-byte
  Power.log to the current Hearthstone process start, require an exact fresh
  foreground PID/HWND capture with the structural Event Quest card, and retain
  all no-session-ready, no-game, no-queue-screen/intent/race, no-reconnect,
  no-rank-guard, working, and unpaused fences. Empty bytes are not session
  progress or gameplay authority. Recheck that proof on every top-left retry
  and before the bounded no-pause restart. If a later fresh capture shows the
  quest card gone and no centered modal, the same empty-session/window proof
  may release the recovery fence without sending another input; overlay
  absence alone, reconnect/queue frames, and untrusted captures cannot release
  it. Regress the positive startup path, each fence, zero-byte process lineage,
  unchanged overlay through restart-cap alert, and verified overlay-absent
  fence release.
- Event Quest retries that were admitted from an empty-session startup capture
  must keep using a named startup-purpose capture on every retry, even if a
  callback's stuck-duration argument is zero. That purpose authorizes capture
  only; repeat the exact PID/HWND, current Power.log, foreground/pixel,
  overlay, queue, gameplay, reconnect, rank, and pause checks before input or
  restart. Log the retry context and the specific capture gate/purpose that
  rejected it; do not collapse a preflight, foreground, window, or frame failure
  into one generic unavailable reason. Regress the retry callsite with an empty
  Power.log and verify it selects a pre-session probe without granting input.
- A post-game Event Quest completion popup may use a blue-violet ribbon instead
  of the startup modal's gold title while retaining the dimmed HUB and centered
  parchment card. The structural classifier must recognize both title variants
  without broadening to rank progression or the four-choice HUB chooser. Keep
  the exact 1920x1080 completion screenshot as a SHA-256-pinned fixture and
  assert it enters the bounded three-click, fresh-recheck, one-minute restart
  flow; retain rank-medal and chooser neighbor fixtures as negative cases.
- The v4.16.746 post-result card-back reward frame can satisfy broad Event Quest
  geometry while showing a real Continue control. Pin
  `card-back-reward-overlay-v746-20261101.png` to SHA-256
  `60B6110F397AE2173185A4387F8497A04CCF69EB1B7F7BE14F667D7D418C88A3` and
  recognize its blue-and-gold card back and blue reward ribbon before the Event
  Quest branch. Both result observers must produce the same authorized,
  timestamped Continue observation so only the bounded terminal-result flow
  can dispatch input; never enter the generic Event Quest ladder for this page.
- An OCR `UNKNOWN` mode can support only `matchmaking.start` when the same
  verified client has a recent independent configured-mode selection proof and
  a fresh exact deck-selection frame with enabled Start. A fresh visible
  opposite-mode title invalidates that proof and must block the actual Start
  dispatcher even when the OCR string is `UNKNOWN`; test both the authorized
  selected-mode path and the captured Standard screen with a configured Wild
  run. Queue entry remains rank-independent before mulligan; mandatory
  post-mulligan surrender guards retain their existing scope.
- For an exact reconnect screen, the 60-second no-pause restart grace must
  schedule its own fresh authorized capture at the threshold rather than wait
  for the next slow periodic OCR pass. Re-evaluate current active-game,
  matchmaking-screen/short-race, and terminal fences on that capture and again
  before restarting. Cover the timer cadence deterministically; OCR latency or
  a delayed global probe must not silently extend the configured grace.
- Once a fresh exact HUB mode chooser is confirmed after a deck-mode Return,
  reset that deck-screen's one-attempt navigation budget. This permits one new
  bounded Return only after the app re-enters a fresh wrong-mode deck screen;
  an unchanged deck frame cannot create repeated Back clicks. Regression should
  replay the live Standard chooser with its configured Wild deck tooltip,
  assert Return reaches the dispatcher, confirm the fresh selector stage, and
  keep Start denied until fresh WILD mode and deck proof exist.
- A wrong-mode Wild-deck tooltip means Start may be visibly disabled by design.
  Do not require an enabled Start control to recognize this recovery case:
  require fresh deck-selection evidence, configured WILD, observed STANDARD,
  the exact tooltip footprint, and the existing no-game/no-queue/no-terminal /
  exact-window fences. Permit only opening the mode selector; require a fresh
  selector capture before selecting Wild and a later fresh enabled Wild-deck
  Start proof before queue entry. Keep a disabled-Start Standard/Wild tooltip
  fixture and assert selector dispatch succeeds while matchmaking Start stays
  blocked. The regression must exercise the accepted transition sequence
  (OPEN_SELECTOR, fresh selector proof, Wild selection, fresh Wild deck/Start
  proof, then one queue dispatch) and rejection paths (missing tooltip, stale or
  wrong-window proof, disabled Start, active queue/game, terminal state, and
  failed selector dispatch); assert the dispatch callback counts, not intent
  logs or policy decisions alone.
- A fresh exact HUB chooser capture may authorize only one Traditional Battle
  entry action before a current Power.log exists, provided exact PID/HWND,
  foreground/pixel authority, no-game/no-queue/no-terminal fences, and
  unpaused/working checks pass. Consume chooser proof on accepted dispatch;
  UNKNOWN post-click captures cannot mint or reuse it. A retry requires a new
  exact HUB capture. HUB proof never authorizes deck Start. Test after
  Hearthstone restart with an empty new Power.log and a captured HUB fixture.
- A centered season-rank award modal (season title plaque, rank medal with a
  tier-dependent blue or neutral numeral, reward panel, and lower-center
  Continue control) can resemble a single-card Event Quest overlay. Classify
  the award signature before the broad quest signature, keep exact live frames
  for each medal palette as fixtures, and assert they never enter
  the top-left quest click/restart ladder. Recovery may dispatch only the
  fixture-calibrated Continue point from a fresh exact PID/HWND foreground
  capture while working, unpaused, and outside gameplay, queue, and terminal
  states. This dedicated scope must leave generic startup/menu readiness revoked
  and must be removed immediately after one Continue attempt; ordinary recovery,
  menu, and gameplay input remain denied until their own proofs are fresh.
  Continue is navigation only; matchmaking Start remains blocked until
  independent fresh numeric-rank preflight and configured-mode/deck proof.
- For the five-chest seasonal reward layout, a warm/gold outer rim is not proof
  that the lower-center Continue is enabled. Require the inner button label in
  a fresh authorized frame before dispatching Continue. Keep screenshots with
  blank controls as negative replay fixtures; OS-level `SendInput accepted=true`
  is not proof of a UI transition. Do not infer individual chest-click targets
  until a fresh before/after capture pair shows that exact interaction
  advancing the screen.
- The five-closed-chest monthly rank reward modal with no visible Continue is a
  human-intervention screen, not an idle-recovery target. Require both the
  five-chest modal signature and absence of the inner Continue label; a reward
  layout with a visible Continue follows its dedicated bounded reward flow.
  On the exact fresh authorized blank-Continue classification, send one
  forced user notification per occurrence and apply a manual pause; do not open
  chests, click Continue, press Escape, or restart Hearthstone/Battle.net.
  Repeated probes must keep automation paused without repeating the notification.
  Clear the notification dedupe only after a fresh different screen is observed,
  so a later occurrence can notify again. Regress the exact captured
  blank-Continue frame for one notification, a held pause, zero input/restart,
  and reset/re-arm after the modal is gone.
- Beta v4.16.743 post-win evidence (2026-11-01): authoritative Power.log shows
  the player WON, while the fresh post-result frame still visibly has the
  Victory/Continue modal. OCR classified MATCHMAKING and result cleanup logged
  destination confirmation without dispatch. OCR destination text alone is
  insufficient when that same authorized frame still contains result, rank
  progress, or calibrated Continue evidence. Preserve these competing signals
  at every result-page destination callsite and regress that the cleanup
  callback is not invoked until a fresh clean destination appears. Keep the
  positive fresh DECK_SELECTION/MATCHMAKING confirmation path covered.
- Temporary all-rank play is authorized only on the exact Beta channel when
  `NEVER_SURRENDER` is enabled and the one-shot `DEBUG_RUN_MODE` lease is
  active. The 30-minute deadline starts at actual lease activation, not policy
  class initialization. A non-target rank may pass only with fresh numeric
  evidence meeting provider, confidence/agreement, mode/game state, and age
  checks; unresolved OCR never authorizes rankless gameplay. While the lease is
  active, unresolved rank preflight may wait and retry bounded fresh captures,
  but does not pass the first-action barrier. At expiry, the standard rank
  policy resumes and dispatch rechecks the same live lease identity. The
  process-owned watchdog must stop Beta and its exact owned game process at or
  before the 30-minute deadline. Bind the watchdog plan, durable lease, and
  `READY` handshake to the manifest `hs.script.deployment.id` actually supplied
  by the canonical launcher; do not use a test fallback in production. If that
  identity is missing or unknown, refuse to arm, and cover the production plan
  construction seam so restart continuity compares the same deployment ID.
  Regression coverage includes lease activation and expiry, fresh numeric
  evidence, dispatch revalidation, and runtime deployment binding in
  `BetaNeverSurrenderOverrideTest`, `MulliganRankPreflightTest`,
  `MulliganRankDispatchBarrierTest`, `DebugRunLeaseTest`, and
  `DebugRunHardCapSupervisorTest`.
- PaddleX rank preflight must not use the generic fixed five-second deadline:
  the persistent sidecar may lazily load its models on the first rank request
  (the v4.16.799 health probe took over 16 seconds). Use the provider-aware,
  finite 45-second cap so cancellation does not restart a cold sidecar on
  every retry; retain the pending-rank barrier and fail-closed surrender path.
  Regression coverage must assert the provider budget, cap, cancellation, and
  legacy-provider deadline separately.
- An invalid or expired persisted Debug Run lease must remain refused on
  process/script startup. A normal all-day schedule becoming active does not
  prove a Debug Run deadline or an armed process watchdog. Only the explicit
  `DEBUG_RUN_MODE` UI toggle may create a fresh 30-minute lease after refusal;
  it must arm the Beta watchdog before it reports ACTIVE. Regress restart
  refusal, explicit fresh rearm, the exact deadline, and refusal to auto-start
  after an invalid lease.
- After the startup Event Quest panel disappears, a trusted current frame that
  positively shows the matchmaking queue or proves a current active game
  session may release the stale modal action fence. This release sends no
  input. Queue/game state without the matching fresh visual/session proof,
  visible quest overlay, reconnect modal, terminal/result state, pause, or a
  pending mandatory-rank guard must retain the fence. Cover both allowed
  transitions and every retained safety fence.
- Beta 2026-11-21 Platinum 9 reward regression: a centered blue-ribbon rank
  reward can be structurally mistaken for Event Quest when the stale lifecycle
  phase remains `FILL_DECK` and the current Power.log has no new bytes. Check
  the calibrated Continue/ribbon/center/warm signature before the broad Event
  Quest classifier and before the Beta candidate current-session OCR shortcut,
  so the production path reaches `RANK_PROGRESS_CONTINUATION` and its existing
  terminal-cleanup capability. The signature is only a
  classification; current-session, exact PID/HWND/foreground, active-game,
  active-queue, terminal, and manual-pause fences still govern any click or
  restart. A manual pause must defer without erasing a proven same-identity
  episode; after explicit resume, the unchanged authorized reward may finish
  the 119999/120000 ms watchdog boundary, while changed identity or ambiguous
  evidence requires a fresh baseline. Regress the captured Platinum 9 frame,
  the full Beta candidate-to-restart chain, and live-game/queue/pause fences.
- Beta empty-session startup handoff: a fresh Battle.net launcher frame can be
  the only visible result while the new Hearthstone Power.log is still empty.
  The Beta candidate watchdog may classify that frame structurally as
  `STARTUP_LAUNCHER` only after exact foreground/PID/HWND/pixel ownership has
  been established; it must skip OCR (launcher OCR is slow and has no reliable
  Hearthstone text), wait the full 119999/120000 ms boundary, and dispatch only
  the existing serialized close-and-starter-chain restart. A stale terminal
  latch from the prior session is not current-session proof and must not veto
  this pre-session candidate. Current SEARCHING/active-game evidence, manual
  pause, missing/exceptional OCR, changed PID/HWND, or an unverified window
  remain hard fences. Preserve the existing post-restart mode/rank/start proof
  barriers; this classification never authorizes matchmaking input.
  The regression fixture `battlenet-launcher-startup-live-20261031-redacted.png`
  uses the same launcher mark, Hearthstone hero panel, and lower-left blue
  `In Game` control as the captured 2026-11-22 incident frame; the production
  capture authority still requires that those pixels come from the exact
  foreground target HWND/PID before this structural classification is used.
- Beta structural Event Quest retention: the upstream classifier emits
  `EVENT_QUEST_OVERLAY` with `event-quest-overlay-structural-visual` for the
  live overlay, while the older Old Gods path emits
  `event-quest-promo-close-visual`. Both exact proofs may retain the same
  foreground PID/HWND across the bounded capture/focus gap; generic Event
  Quest-looking or UNKNOWN labels may not. The structural frame need not be a
  centered modal, but empty-session, no-queue, confidence, foreground, and the
  final live PID/HWND/window fence remain mandatory. At 119999 ms the watchdog
  still waits; at 120000 ms it may enter the existing serialized restart chain.
  A dead or replaced PID must veto stale-identity dispatch and fall back to the
  separate missing-game relaunch path. Keep exact structural Event Quest and
  fresh HUB chooser fixtures in the production candidate snapshot/final-fence
  regression, including the PID-death veto.
- Beta HUB chooser recovery must preserve the known-good mode-entry lifecycle:
  a fresh exact chooser proof may re-enter the already configured HUB strategy
  scheduler, but it must never infer a run mode or dispatch a generic click.
  The re-entry is keyed to the current PID/HWND, throttled, and fenced by
  working/pause/session/game/queue/terminal state; the strategy scheduler then
  remains responsible for the one-use Traditional Battle proof, followed by
  the existing mode-selector/Wild/Start sequence. This prevents the
  `75748b49` early-return regression where
  `WAIT_FOR_AUTHORIZED_TRADITIONAL_ENTRY` skipped the configured strategy
  callback and the watchdog eventually exhausted on the four-button Hub screen.
  A raw time-rule row is not itself an active runtime selection: the callback
  may use a scheduled `WILD`/deck-2 selection only when the normal runtime
  snapshot has resolved its mode and strategy (including the configured
  high-priority schedule semantics). A missing default deck, or a schedule
  that is not authoritative, must produce a diagnostic and remain no-input;
  pixels must never be used to guess the intended mode.
- Beta pre-match Start proof is a fresh startup capture, not a stale-client
  probe. `STALE_CLIENT_PROBE` requires a bounded stale interval and therefore
  must not be used with `staleForMs=0` while the current Power.log is empty;
  `STARTUP_CLIENT_PROBE` is the narrow pre-session exception, and its exact
  PID/HWND/foreground, enabled Start, configured-mode, modal, queue, pause, and
  terminal fences remain mandatory before dispatch. Candidate watchdog null
  captures are uncertainty rather than queue evidence. When the preceding
  positive frame and the next fresh frame retain the same exact identity and
  semantic screen, intermittent capture gaps may span the full 120000 ms
  candidate threshold; a changed identity, contradictory screen, active queue
  or game, pause, or a gap beyond that bound requires a fresh baseline and
  never permits an input action from UNKNOWN.
- Beta candidate queue evidence must be reconciled when a newer exact
  `DECK_SELECTION` frame (enabled Start control, trusted foreground PID/HWND,
  no current session, no modal) proves the client returned from a rejected or
  expired start attempt. Clear the old screen, short-entry, and input-intent
  latches together and retain that exact deck identity across bounded null
  captures; do not let a 15-minute intent history veto the resulting 120-second
  startup restart. A fresh `MATCHMAKING` visual, current session, active game,
  pause, changed PID/HWND, unverified foreground, or contradictory frame must
  remain a hard final-dispatch fence. Regression coverage must exercise the
  production candidate snapshot/service/final fence, not only the pure fence
  policy.
 - A repeated exact `MATCHMAKING` search frame is a bounded queue episode, not
   proof that the queue is progressing. After the same foreground PID/HWND
   and search identity remain positively captured for 120000 ms, the Beta
   candidate watchdog may request the serialized Core restart; 119999 ms still
   waits. A changed identity, active game/war, pause, missing capture,
   unverified foreground, current-session transition, or fresh contradictory
   evidence resets or vetoes the episode. The queue-specific final fence may
   supersede only the stale queue latches created by that same episode. After
   verified client termination, clear the exact queue screen and input-intent
   latches, arm one single-use `startup.handoff` capability, and consume it at
   the real `ActionDispatchGate` once; duplicate or stale-generation handoffs
   remain denied. Release Candidate and Stable retain their existing queue
   behavior.
- Beta pre-session Hearthstone loading transitions must not spend a 12-second
  native OCR slot when the frame itself proves the bounded loading state. The
  structural shortcut requires the warm Hearthstone palette (warmRatio >= 0.14
  to cover the darker 07:09 production frame), a bright/warm center-emblem
  region corresponding to the blue spiral, and the bright lower-center loading
  label from the exact foreground PID/HWND capture. This narrow signature may
  outrank the generic centered-panel heuristic only when all three regions
  match; it is read-only and never authorizes a click. Current session/game,
  queue, pause, unknown, or contradictory evidence must continue through their
  existing fences, and ordinary dialogs without the emblem/label signature
  remain on the OCR/modal path. A loading candidate may only reach the
  serialized restart path after the normal 120-second watchdog threshold. Keep
  an exact-PNG production-callsite regression so OCR timeout on a startup
  loading frame cannot recur unnoticed.
- A fresh authorized `matchmakingSearchVisual` is a screen-classification
  authority for both the upstream and generic `ScreenStateRecovery` watchdogs,
  not an input opportunity. When the exact queue visual is present and neither
  HUB chooser geometry nor a centered dialog is visible, classify the same
  capture as `MATCHMAKING` before the generic OCR fallback. This keeps animated
  search frames from becoming transient UNKNOWN/stuck screenshots or allowing
  post-Start deck-completion clicks, and emits a structured
  `SCREEN_RECOVERY_OCR_SKIPPED` `reason=exact-matchmaking-search-visual`
  record. The branch must perform no click, cancel, mode change, or restart;
  HUB chooser, modal, non-queue, paused, and unverified captures remain on their
  existing fail-closed paths. Regress the exact 2026-11-22 queue PNG through
  the production classifier and assert that its no-OCR branch is not selected
  for HUB/modal controls.
- After an accepted initial matchmaking Start, a missing/foreground-unconfirmed
  follow-up capture is not permission to click deck completion or Start again.
  The post-Start guard must require a fresh observation, while an exact
  `MATCHMAKING` frame or recent queue latch remains the stronger veto. Emit
  `MATCHMAKING_INPUT_BLOCKED reason=post-start-screen-unconfirmed` and stop
  the sequence; do not convert a transient capture gap into duplicate queue
  input. Regress accepted-Start -> queue-visible and accepted-Start ->
  uncertain-capture transitions with zero completion/final-Start clicks.
- Result-artifact authority is separate from Power.log outcome authority. A
  delayed `GAME_RESULT_SCREENSHOT` capture can still be the gameplay board
  with the in-game settings menu open (especially after a fast surrender), so
  `ScreenWatchdog.hasVerifiedGameMenuOverlay` must reject that frame before it
  is saved under `game-####-win/loss`. Emit
  `GAME_RESULT_SCREENSHOT_SKIPPED reason=verified-game-menu-overlay` and let
  the bounded terminal-result observer obtain a fresh result/destination frame;
  never relabel the menu as a result page. Regress the exact v4.16.794 menu
  capture and retain active-game, queue, pause, and unknown-result fences.
- A final matchmaking Start proof may briefly contend with an already-authorized
  mode-entry focus transaction. The proof capture may wait only within one
  bounded lock budget (currently 1.5 seconds), then must revalidate the exact
  PID/HWND foreground and deck/Start visual before dispatch. It must never
  capture concurrently with mode input, reuse an expired permit, or turn a
  `capture-null` into a click; queue-visible, active-game, paused, and unknown
  frames remain hard vetoes. Keep a production-policy regression for the
  bounded wait and timeout/fail-closed behavior.
- Mandatory rank surrender is a gameplay fence, not a best-effort suggestion.
  After a fresh rank-9/8/etc. denial moves `MulliganRankDispatchBarrier` to
  `SURRENDER_REQUIRED`, a failed settings/confirmation capture must emit
  `SURRENDER_POLICY_DEFERRED reason=mandatory-rank-surrender-pending` and wait
  for bounded recovery; `NeverSurrender` must not emit a generic CONTINUE
  bypass, and turn-start/card/mulligan input must remain blocked. Only an
  authoritative mandatory-surrender completion or terminal proof may release
  the fence. Keep regressions for capture-failed recovery, manual pause, and
  ordinary gameplay dispatch while the barrier is unresolved.
- For Beta only, the same fence has one explicit second-stage recovery: if a
  fresh, foreground-authorized PID/HWND capture repeatedly proves the exact
  Mulligan screen while `SURRENDER_REQUIRED` remains pending, no queue visual
  is present, and the worker is not manually paused, the existing candidate
  watchdog may force the canonical Beta/game restart at exactly 120000 ms
  (119999 ms remains WAIT). This intentionally abandons the invalid rank-test
  game; ordinary live gameplay, a different phase, unknown/capture-failed
  frames, queue evidence, changed identity, or pause remain hard vetoes. When
  the live game is authoritative but no exact authorized frame is available,
  the surrender worker resets its finite retry batch and keeps ordinary input
  blocked rather than clicking blindly; it logs
  `RANK_SURRENDER_RECOVERY_RETRY_BUDGET_RESET` and delegates any restart to
  the identity-fenced Beta watchdog. Regress both the 119999/120000 boundary
  and the post-restart startup/mode/queue handoff.

### Beta current-session Power.log no-progress watchdog

The clientless startup deadline and the current-session Power.log watchdog are
separate clocks. The latter is mandatory for exact Beta even when optional
screen-recovery extensions are disabled, and uses its own daemon scheduler so
OCR/capture work cannot silently stretch the interval. It starts only after
the current Hearthstone PID/HWND and the current-session Power.log are
verified. Progress means newly consumed bytes/cursor position or an
authoritative current-session state transition; file modification time,
stale bytes, an old log, or an unbound path is not progress. A changed
PID/HWND/session rebinds the baseline rather than authorizing a restart.

For the pre-session empty-log case, the separate Beta candidate/queue watchdog
anchors its episode to the earliest accepted Start or fresh queue evidence for
the same PID/HWND, not to the first later OCR frame. The anchor survives a
bounded missing-capture gap; a changed PID/HWND, contradictory queue/game
evidence, pause, or failed foreground proof starts over or vetoes. Thus a
repeated DECK_SELECTION/MATCHMAKING frame reaches the 119999/120000 boundary
from the accepted action, while an empty or unbound Power.log never becomes
progress evidence and never bypasses the final restart fence.

At 119999 ms the watchdog waits; at 120000 ms it may request the existing
serialized Beta Core restart for active gameplay, expected Mulligan/opponent
turn/animation phases, or a verified terminal result that has not advanced.
The final gate rechecks exact Beta identity, process/window/session binding,
guardian freshness, working state, manual pause, active queue/entry evidence,
and replay state. A fresh queue or entry guard remains a veto. A stale
matchmaking intent or screen latch is superseded only by positive current-game
or verified-terminal proof. A pending mandatory-rank surrender is still a
hard veto except for the narrow exact-current-session Mulligan case, where
the 120-second restart may abandon the invalid rank-test game. Ordinary
gameplay and rank gates are unchanged. Terminal proof is required before the
terminal-settle branch can restart, and the clientless path never substitutes
Power.log evidence for its own missing-process identity checks.

The Beta path dispatches directly through the serialized Core restart seam and
resets its baseline only after client termination is observed. Release
Candidate and Stable retain the legacy optional watchdog behavior. Regression
coverage must include 119999/120000 boundaries, byte/cursor progress, old or
unbound logs, PID/HWND/session changes, terminal proof, stale-intent override,
fresh queue veto, pause, active matchmaking, ordinary pending surrender, and
the exact Mulligan-plus-pending-rank exception.

### Beta missing-game recovery and unresolved startup quest fences

An unresolved startup quest overlay remains a hard fence for ordinary desktop
input, queue actions, and modal dismissal. It must not deadlock the Beta
guardian when the exact Beta runtime identity is fresh, working and unpaused,
Hearthstone is absent, and the bounded missing-game policy reaches its retry
grace. In that one case the guardian uses the scoped
`startup.missing-game-recovery` gate to re-enter the configured starter chain;
that authorization carries a short-lived, single-use handoff capability across
the serialized restart boundary and starter scheduler to the final
`startup.handoff` gate. The scope is
Beta-only, no-client-only, and action-specific. Stable and Release
Candidate runtimes, live game/queue states, manual pause, stale or ambiguous
guardian identity, and all other startup actions remain fail-closed. Structured
logs must distinguish the scoped gate (`ACTION_DISPATCH_SCOPE`) from the actual
starter-chain request (`BETA_MISSING_GAME_RECOVERY_CHAIN_REQUESTED`), and the
retry state advances only after the final handoff gate accepts it. For the
exact `beta` identity, the 120000 ms boundary invokes the serialized
`Core.restartFromIdleWatchdog` force-close/starter path and permits one handoff
per missing-client generation. Any capability from the old generation is
invalidated before Core starts; the fresh capability is armed only from Core's
`afterClientTerminated` callback, immediately before its starter chain, so
queued old retries cannot dispatch alongside the new launch. The initial
handoff after that restart is recorded as generation setup rather than a
second restart attempt; the forced-restart budget is recorded before Core is
invoked. A fresh generation is re-armed only after the synchronous
restart-completion signal, even when the optional screen-recovery extensions
are disabled; that UI toggle must never preserve the prior missing-client
attempt budget. Beta launches through the registered
WTCG product path from known-good `8ea73ac2`; Release Candidate retains the
previous three-attempt starter-chain policy and is never allowed to invoke the
Beta forced-restart seam.

The same unresolved-quest fence must not block the separate Beta idle-watchdog
restart after the watchdog has force-closed and verified the exact stale
Hearthstone PID. That path arms a distinct, short-lived, single-use
`startup.handoff` capability only between the verified close and the
`ClearStarter`/`GameStarter` handoff. The final gate rechecks Beta channel,
restart generation, guardian identity/heartbeat, worker working state, manual
pause, current session, active queue/entry evidence, and absence of the killed
PID; ordinary startup and every ambiguous or changed-identity path remain
quest-fenced. Emit `ACTION_DISPATCH_CAPABILITY_ARMED source=idle-watchdog`
and consume it only at the actual `startup.handoff` call, never at a logged
restart request.

Prevention rule: a missing diagnostic PID is not authoritative proof that the
client exited. Before reconciling an observed PID/HWND quest fence or entering
the missing-game timer, independently probe `GameUtil.isAliveOfGame()`. A true
result, or any probe exception, is fail-closed: retain the fence and return
without entering `startup.missing-game-recovery` or dispatching a starter
handoff. Keep this rule separate from the positively captured client-screen
watchdog: both use a 120-second boundary, but the missing-game timer requires
fresh Beta identity, independent process absence, guardian freshness, and all
safety vetoes. When optional screen-recovery extensions are disabled, exact-Beta
generation re-arm must also clear any older startup-handoff activity window;
otherwise its optional 300-second continuous-activity cap can defer the
always-on missing-game monitor after a failed restart. Startup-handoff activity
may postpone the missing-game decision only before the independent 120000 ms
no-client grace; repeated starter attempts must not recreate that deferment
after the boundary. Regress probe-true and probe-exception cases,
stale-activity re-arm, active-handoff 119999/120000 behavior, and the later
generation cycle.

The Beta handoff deadline is armed from the first authoritative
`startup.handoff` transport in a fresh generation, including an ordinary
GameStarter transport that is still awaiting an authoritative Hearthstone
process. It runs on a dedicated scheduler, independent of the synchronous
screen/process observation callback. If the monitor observed the missing
process before that transport callback, the first transport timestamp replaces
the provisional observation baseline; later failed transports do not move the
deadline. This prevents a blocked native/process probe, or repeated starter
retries, from silently stretching the 120000 ms no-client grace into minutes.
An intermittent `WAIT_UNVERIFIED` monitor result must not erase an already
armed Beta baseline; the deadline callback retains its token and retries, then
rechecks guardian identity and heartbeat at the final dispatch boundary.
The deadline only requests the existing serialized, identity-fenced Beta
restart path; it does not bypass guardian, pause, queue/session, process,
channel, or final-dispatch checks. Reservation remains under the same token
lease until the final restart request is accepted; the accepted callback then
cancels that deadline. A completed restart, lifecycle stop, or generation
re-arm cancels the old deadline, and a failed guarded attempt is retried
without creating a second handoff for the same generation. Release Candidate
retains its prior shared-monitor behavior.
