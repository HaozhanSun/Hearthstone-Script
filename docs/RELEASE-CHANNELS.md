# Stable, beta, and release-candidate channels

These are intentionally separate release channels with distinct runtime roots,
manifests, single-instance identities, and shortcuts.

## Stable

- GitHub `main` is the stable source of truth.
- `release-channel.json` on `main` must declare `channel: stable` and
  `branch: main`.
- Stable deploys use the canonical `Hearthstone Script` runtime and the
  `Hearthstone Script.lnk` shortcuts.
- A stable release must be buildable, pass the checked-in regression tests, and
  pass the online E2E completion gate before it is promoted to `main`.

## Beta

- Experimental work lives on `beta/*` branches. A beta branch must declare
  `channel: beta` in its own `release-channel.json`.
- Beta deploys use a separate `Hearthstone Script Beta` runtime and
  `Hearthstone Script Beta.lnk` shortcuts, so they cannot overwrite stable
  files, manifests, PIDs, logs, or launcher selection.
- Beta shortcuts use `hs-script-beta.ico`, which is generated from the stable
  application icon with a visible `B` badge. Stable shortcuts continue to use
  the application icon embedded in `hs-script.exe`.
- Beta is allowed to fail or change behavior while it is under investigation;
  it must never be promoted to `main` merely because it compiles.
- CI labels beta artifacts as beta and validates that the branch metadata and
  runtime identity are consistent.
- The Beta deployment stop helper first uses the exact runtime JAR command line
  or readable process image path. Image-path lookup tries `MainModule`, CIM,
  then read-only `QueryFullProcessImageNameW` with
  `PROCESS_QUERY_LIMITED_INFORMATION`; it never treats that API result alone as
  channel ownership. If elevation still hides the executable path,
  its fallback requires the schema-1 Beta ownership marker, matching Java
  process name and exact process start time, the adjacent Beta channel config,
  and a successfully hash-validated current Beta manifest whose deployment ID
  matches the marker. Missing/corrupt marker data, missing or mismatched
  manifest identity, PID reuse, unreadable Java command lines without an exact
  marker match, or unrelated process names fail closed. The one foreign-process
  exclusion is an unreadable Java command line whose exact PID lookup reports
  the exact Release Candidate window title `HS Script Release Candidate`; this
  lookup applies whether the Beta marker is absent or a valid marker is stale.
  The PID is recorded as foreign only when it is not independently verified as
  the exact Beta marker process, and the window title never establishes Beta
  ownership. A missing, altered, or unrelated title still fails closed. This
  fallback is Beta-root-only and must not be applied to Stable or Release
  Candidate process handling.
- Beta process identity, restart ordering, and the secretary-only force-stop
  fallback are defined once in the canonical procedure at
  [`docs/OPERATIONS-SOP.md` §2.5](OPERATIONS-SOP.md#25-restart-and-lineage).
  This channel rule keeps the boundary explicit: the checked-in Beta path is
  the only install path, and ambiguous identity or any Stable/Release
  Candidate process remains out of scope and fails closed.

### Beta post-result recovery latency

Post-result Beta recovery keeps Continue clicks bound to fresh authorized
captures that visibly contain the calibrated Continue control. The first
terminal animation frame may skip broad OCR only when terminal cleanup and
capture authority are valid, no Continue control is visible, and no centered
modal is detected. After an accepted Continue input, a centered modal frame
first gets one focused OCR pass over the exact lower-center Continue ROI. Only
the exact localized or English control label can authorize the existing
bounded Continue click. If that label is absent, the flow waits for one fresh
capture with no input and then returns to full classification. Rejected clicks
do not enable this shortcut.
`Beta897ResultScreenLatencyIntegrationTest` replays exact v4.16.897 animation,
Victory, Event Quest, and Casual deck captures. It checks that only the fresh
Continue frame dispatches and a fresh deck destination stops retries. The
replay does not establish live terminal-to-Start latency; that remains part of
secretary owned online E2E verification.

The v4.16.899 traces exposed a bright lower-center gameplay band that looked
like Continue before the result page appeared. On a terminal-authorized capture,
an UNKNOWN visual with that band now requires the exact fixed-ROI Continue text;
the band alone stays no-input. Known result and rank-progress visual signatures
retain their bounded Continue path. Result probes can wait up to 2.5 seconds for
a competing authorized foreground capture, then must classify a fresh frame;
lock contention never grants input permission. `Beta899CasualPostResultLatencyIntegrationTest`
uses the retained terminal-board artifact and the exact UNKNOWN/bright-band
observation from the evicted 12:08:30.411 authorized frame to cover this gate,
bounded capture contention, both defeat/rank Continue stages, and the existing
fresh-CASUAL-proof accepted-Start consumer. Its timing assertion is controller
replay evidence, not wall-clock evidence for Robot capture and OCR.

The v4.16.902 Casual trace then showed a 24.910-second result-sequence probe
and an earlier rejected deck-page attempt. When a fresh authorized post-result
frame has no Continue signature or centered modal, Beta now checks the exact
configured mode-title template and enabled Start control before multi-ROI OCR.
Only a matching title plus Start may produce a destination candidate; it still
records the normal same-frame, foreground-authorized Start proof and passes
through the existing terminal destination and queue guards. The selector
consumer remains blocked until that fresh proof exists. Any missing or
contradictory visual evidence falls through to the existing OCR classifier or
fails closed. This is a source-level diagnosis of the slow fallback path; the
per-ROI timing breakdown for the reported live probe was not retained here, so
only a fresh secretary-owned online run can establish the actual wall-clock
cause and whether the latency target is met.

The exact v4.16.902 Casual win capture is now retained as a regression fixture.
Its fixed lower-center OCR ROI returns `妇趾沫洲` for the visible `点击继续`
label, explaining why the exact-label authorization path failed. The capture's
measured Continue band plus a narrow four-region victory-plaque signature now
classifies that frame as a result, so the existing terminal capability can
retry only while the same fresh authorized frame still shows the Continue
control. Observation-budget exhaustion also gets at most one new 20-probe
episode, and only after a new authorized positive-result observation; the
input budget stays cumulative. UNKNOWN captures do not authorize retry or
input, and final exhaustion remains explicitly failed instead of looping.

The two v4.16.899 Casual online traces remain above the 10-second target:
the loss path took 30.796 seconds (terminal to classification 4.843s; terminal
sequence to deck proof 19.649s; deck proof to accepted Start 5.836s), and the
win path took 20.927 seconds (terminal to classification 4.792s; first Continue
to deck proof 6.876s; deck proof to accepted Start 6.031s). The traces include
2.1-2.5s authorized capture work, a 1.7s foreground-lock contention gap, and
required result/rank animations. This patch prevents an UNKNOWN bright-band
false click and waits boundedly for capture ownership; it does not establish
that the mandatory UI/capture work now fits the requested 10 seconds. Secretary
must measure the next fresh online Casual run before claiming the latency goal.

## Release Candidate

- Release-candidate builds are prepared on `beta/release-candidate-*` branches
  from a reviewed Beta source snapshot, but use `channel: release-candidate`.
- They install only to `Hearthstone Script Release Candidate` and use
  `Hearthstone Script Release Candidate.lnk` plus
  `hs-script-release-candidate.ico` with an `RC` badge. They have their own
  manifest and launcher directory; that launcher rejects manifests whose
  declared channel/root do not match the Release Candidate runtime.
- Release Candidate keeps Beta-derived app behavior, including the isolated
  Beta Hearthstone executable selection and optional Beta recovery controls,
  while using a distinct app title, mutex, activation signal, runtime root,
  manifest, and shortcuts.
- Preparing an RC artifact does not change Beta or Stable installations. Only
  the secretary installs it, after reviewing the artifact and exact RC paths.

## Promotion and rollback

1. Start from the last known-good stable commit and record the working-version
   comparison when repairing a regression.
2. Develop and test experimental and Release Candidate work on `beta/*` in an
   isolated worktree.
3. Deploy beta only to the beta runtime and run the online E2E gate against the
   exact beta artifact.
4. Promote by merging the verified beta commit into `main`; do not copy a JAR
   over stable by hand.
5. If beta fails, leave `main` and its stable runtime unchanged. Roll back by
   selecting the previous stable commit through the normal release path.

The local `build-and-deploy.ps1` and `sync-shortcuts.ps1` scripts enforce the
runtime and shortcut separation. The deployment manifest records the channel,
runtime root, and shortcut name so stale beta artifacts cannot be selected by a
stable launcher.

When syncing the Beta channel, `sync-shortcuts.ps1` removes only numbered
Taskbar aliases whose exact channel name and launcher argument both identify
the canonical Beta pin. Stable, Release Candidate, wrong-target, and unrelated
shortcuts are left untouched. The offline regression is
`tests/SyncShortcutsBetaDuplicate.Tests.ps1`.

## Beta to Release Candidate promotion

Use the checked-in promotion command from a named Beta checkout after the Beta
artifact has passed the online E2E gate. First run the read-only preflight. The
gate must be exported as a JSON evidence file bound to the exact deployed Beta
commit and JAR:

```powershell
pwsh -File .\promote-beta-to-release-candidate.ps1 `
  -VerificationEvidencePath .\evidence\beta-online-e2e.json `
  -PreflightOnly
```

Preflight validates the deployed Beta manifest, artifact hashes and embedded
build metadata, source commit/branch, evidence binding, channel isolation, and
the existing RC runtime without creating a branch, worktree, commit, build,
manifest, or shortcut. It must print `PREFLIGHT_OK` before the real command is
allowed:

```powershell
pwsh -File .\promote-beta-to-release-candidate.ps1 `
  -VerificationEvidencePath .\evidence\beta-online-e2e.json
```

The evidence file must contain `status: PASS`, `releaseChannel: beta`, the
exact `sourceBranch`, `sourceCommit`, `artifactName`, and `artifactSha256`,
`gamesCompleted >= 3`, `terminalMarkers >= 3`, `scriptProcessStable: true`,
and an existing `finalScreenshotPath`. Omitting the file or presenting proof
for another build is a hard refusal. The script also accepts `-ShortcutRoot`
for offline contract tests; normal promotion verifies the real Desktop, Start
Menu, and Taskbar locations.

The command reads the current Beta deployment manifest and requires its
`sourceBranch` and `sourceCommit` to match the checkout exactly. A post-deploy
Beta checkout may contain only generated POM version updates to the manifest's
exact artifact version and the root `pom.xml`
`local-build-timestamp-pacific` update to the manifest's exact timestamp. This
handles the checked-in build path's version propagation across module POMs;
all other staged, unstaged, or untracked changes are rejected. It then
creates or reuses a `beta/release-candidate-*` branch in a separate worktree,
commits Release Candidate channel metadata (including `promotionVersion`)
plus POM version stamps at the exact Beta artifact version, and invokes that
worktree's checked-in `build-and-deploy.ps1 -Channel release-candidate
-VersionOverride <exact Beta version>`. The checked-in POM version is stale
by design and the RC channel manifest must never derive a successor version:
RC artifact, `build.info`, POM, `promotionVersion`, and manifest `appVersion`
must all equal the promoted Beta version. The build path
controls the isolated Release Candidate runtime, manifest, icon, and Desktop,
Start Menu, and Taskbar shortcuts. It never copies a JAR into Beta or Stable.

The generated manifests record `sourceBranch`/`sourceCommit` for the actual
checkout, `promotionSourceBranch`/`promotionSourceCommit`/`promotionVersion`
for the Beta snapshot, and `appVersion` for the built artifact. A rerun with
a matching Release Candidate manifest (including exact version equality)
exits with
`PROMOTION_ALREADY_COMPLETE` without rebuilding or touching the runtime.
Missing source metadata, a dirty checkout, a branch/channel mismatch, an
existing worktree at an unexpected path, a missing Beta manifest, a missing or
stale E2E evidence file, an embedded JAR version/channel/timestamp mismatch, an
invalid manifest hash, a missing launcher/shortcut, duplicate or stale RC
shortcuts, a non-numeric Beta artifact version, or a non-empty RC runtime with
no validated matching manifest is a hard refusal. An older RC installation is
therefore not silently overwritten: archive or otherwise reconcile it through
the channel owner's approved procedure, then rerun preflight. The secretary
owns the actual build/deploy invocation and live restart.

For repeat use, rerun the same command with the same evidence only after the
Beta manifest still names the same source commit and artifact. A matching RC
manifest returns `PROMOTION_ALREADY_COMPLETE` without rebuilding or changing
shortcuts. For rollback, do not copy a JAR by hand: select the previously
verified Beta source snapshot, rerun preflight, and use the same promotion
script so the RC manifest, artifact hashes, launcher, and three shortcuts are
validated together. Verify the resulting RC manifest and launcher before any
live restart. This runbook change is prepared in the worker branch; publishing
it to GitHub `main` remains a secretary-owned action.

## PaddleX runtime parity

Both channels use the same PaddleX sidecar contract. During deployment,
`build-and-deploy.ps1` fills only blank `PADDLEX_OCR_PYTHON` and
`PADDLEX_OCR_MODEL_CACHE` values. It preserves a configured
`PADDLEX_OCR_MODULE_PATH` when that directory exists; a blank or invalid module
path is repaired to the packaged module directory. Deployment then fails
closed unless the resolved module directory exists. Runtime resolution uses the configured value,
environment variable, packaged module path, or per-user PaddleX venv/cache
default in that order. The application startup log records the resolved values
and health check result, so a missing PaddleX installation is explicit rather
than a silent legacy-provider substitution.

Beta preserves its configured `GAME_PATH` and `PLATFORM_PATH` as before. The
Release Candidate deployment may repair invalid values from the validated Beta
runtime or verified machine defaults. Both build paths hold the channel runtime
mutex while they build and deploy, and refresh the deployment contract and
launcher guardian policy beside the runtime launcher so a shortcut cannot start
against files being replaced or stale guardian logic.
