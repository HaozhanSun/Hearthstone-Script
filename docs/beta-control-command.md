# Beta control command

`beta-control.ps1` is a channel-scoped (stable/beta/release-candidate,
`-Channel`) local diagnostic bridge; `SetDebugRun` remains Beta-only. It
writes one short-lived, one-use request to the app's authenticated runtime
directory; the watcher verifies the channel against root leaf, manifest
`releaseChannel`/`runtimeDirectoryName`, and embedded `build.info`, plus the manifest-selected JAR, SHA-256, embedded `build.info`,
deployment id, process id, and a bounded expiry before dispatching an
allowlisted controller action on the JavaFX thread. It is caller-identity and
artifact bound, not a remote cryptographic authentication mechanism; keep the
runtime directory ACL private to the user.

The wire protocol is schema 2. Schema 1 requests are rejected
(`unsupported-schema`); the client and the app must be from the same build.
Generic operations (`OpenSettingsTab`, `GetConfig`, `SetConfig`,
`Statistics`, `TimePresetList/Create/Update/Delete`,
`TimeRuleList/Create/Update/Delete`) carry their arguments in one
`paramsJsonB64` field: standard Base64 of a JSON object (group C
contract). Unknown params keys are rejected. Short keys `tab`, `key`,
`value`, `preset`, `name`, and `ruleIndex` are accepted alongside the
explicit names. `beta-control.ps1` accepts either `-ParamsJsonB64`
directly or typed parameters, which it encodes into `paramsJsonB64`.

Supported operations are `GetState`, `Start`, `Pause`, `Select`,
`SaveDefaultDeck`, `SetAutoStart`, `SetDebugRun`, `SetScheduleRule`,
`SetSchedulePriority`, `ShowLog`, `HideLog`, `OpenSettings`,
`OpenStatistics`, `OpenTimeSettings`, `OpenSettingsTab`, `GetConfig`,
`SetConfig`, `Statistics`, `TimePresetList`, `TimePresetCreate`,
`TimePresetUpdate`, `TimePresetDelete`, `TimeRuleList`, `TimeRuleCreate`,
`TimeRuleUpdate`, and `TimeRuleDelete`. `Pause` and read-only state/window operations remain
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
array. Decode it to obtain preset id/name, jitter, rule index, mode,
strategy, times, enabled state, deck positions, paired strategies, and the
exact `expectedRuleToken` needed by rule mutations; JSON avoids delimiter
ambiguity because the token itself contains `|`. `schedulePriority` is
returned separately. `timeSnapshot` is Base64 JSON with every preset
(id, name, jitter seconds, rule count) and `weekdayPresetIds`
(0=Monday … 6=Sunday, empty string = no preset). `configSnapshot` is
Base64 JSON of the tier-1 config values and `configDigest` is their digest;
the digest is folded into the state token, so any tier-1 config change
invalidates previously issued mutation tokens.

## Settings tab and tier-1 config

`OpenSettingsTab -SettingsTab <tab>` opens the settings window on one
allowlisted tab: `INIT_SETTINGS`, `ADVANCED_SETTINGS`, `PLUGIN_SETTINGS`,
`STRATEGY_SETTINGS`, `CARD_GROUP_SETTINGS`, `DEVELOPER_SETTINGS`, `ABOUT`.

`GetConfig` (optionally `-ConfigKey <key>`) returns the tier-1 values in
`configSnapshot`/`payload`. `SetConfig -ConfigKey <key> -ConfigValue <value>`
writes one tier-1 key. Only these keys exist on the bridge; every other
config key is rejected by absence (`config-key-not-allowlisted`), including
paths, the platform password, update sources, injection switches, boot and
hotkey settings:

- Boolean: `SEND_NOTICE`, `RANDOM_EVENT`, `RANDOM_EMOTION`,
  `NEVER_SURRENDER`, `KILLED_SURRENDER`,
  `OPPONENT_HERO_NON_ORIGINAL_SURRENDER`, `SAVE_OCR_IMG`.
- Integer: `OVER_TURN_SURRENDER` (-1…99999). Out-of-range values are
  rejected (`config-value-out-of-range`).
- Enum: `FILE_LOG_LEVEL` (`OFF`, `ERROR`, `WARN`, `INFO`, `DEBUG`), written
  through `ConfigExUtil.storeFileLogLevel`, exactly like the developer
  settings combo box.

No tier-1 key is currently service-bound, but the write path replicates
the bound settings component generically: persist, `intelligentStartStop`,
`valueChanged`, and roll value and service back to the old state if the
transition fails.
If the settings window is open, its already-loaded bound components are
refreshed from the stored config after a bridge write.

## Statistics filter and summary

`Statistics` takes `-StatsStart` and `-StatsEnd` as `yyyy-MM-ddTHH:mm`
local date-times (end exclusive, maximum span 366 days) plus optional
`-StatsStrategyId`, `-StatsRunMode`, `-StatsNonSurrenderOnly`,
`-StatsKnownSurrenderOnly`, `-StatsExcludePractice`, `-StatsResult`
(`true`/`false`), and `-StatsMode summary|filter|both` (default
`summary`). Summary mode queries the
statistics database off the JavaFX thread and returns Base64 JSON in
`payload`: total/wins/losses, played games and played win-rate percent,
surrendered/unknown counts, experience totals and averages, duration
totals and averages, experience per minute, and per-run-mode/per-strategy
breakdowns — the same quantities as the statistics window's summary pane.
`filter` mode opens the statistics window and applies the same
filter to its controls (the window end minute is inclusive, so the bridge
end is converted by minus one minute), then reloads.

## Time preset and rule CRUD

Preset operations: `TimePresetList` (read-only; presets plus weekday
ids in `payload`), `TimePresetCreate -PresetName <name>`
(`-CopyFromPresetId <id>` clones that preset's rules under a new id,
`-JitterSeconds 0…86400`), `TimePresetUpdate -PresetId <id>`
(`-PresetName` and/or `-JitterSeconds`), `TimePresetDelete -PresetId <id>`
(rejected while any weekday still references the preset unless
`-ClearWeekdays true` clears those mappings in the same clone). The
built-in empty preset (id `""`) cannot be modified or deleted. At most
32 presets. `TimePresetUpdate -DayIndex 0…6 [-PresetId <id>]` assigns a
preset to a weekday (0=Monday); omitting `-PresetId` clears the day.

Rule operations: `TimeRuleList [-PresetId <id>]` (read-only),
`TimeRuleCreate`, `TimeRuleUpdate`, and `TimeRuleDelete` take
`-PresetId`, `-StartTime`/`-EndTime` (`HH:mm`), `-RunMode`
(`CASUAL`/`WILD`), `-StrategyId` (loaded strategy supporting the mode),
`-Enabled`, and `-DeckPos` (comma-separated deck slots 1–9; blank means
default slot 1 on create and "keep existing" on update). Update and
delete require `-RuleIndex` plus the current `-ExpectedRuleToken` from
`scheduleSnapshot` (CAS). `TimeRuleCreate -CopyFromRuleIndex <n>
-ExpectedRuleToken <token>` copies an existing rule instead of creating
a fresh one. At most 32 rules per preset.

All time mutations clone the whole model first, mutate only the clones,
and persist through `WorkTimeStatus.storeWorkTimeSchedule`; if the time
settings window is open it is reloaded from the persisted model (unsaved
in-window edits are discarded by that reload). Successful CRUD returns
Base64 JSON in `payload` with the affected `presetId`, `ruleIndex`, and
`weekdayPresetIds`.

Rule `operates` are never read, returned, or set by the bridge. Fresh rules
get the UI default (close game/platform); copied rules/presets are
sanitized to that harmless subset, so shutdown, sleep, lock, and
screen-off operations cannot be created through the bridge. Updating an
existing rule preserves whatever operates the user configured in the UI,
untouched and unexposed.

Typical use is:

```powershell
.\beta-control.ps1 -Operation GetState -ProcessId 15712 -DeploymentId $deploymentId
.\beta-control.ps1 -Operation Pause -ProcessId 15712 -DeploymentId $deploymentId
.\beta-control.ps1 -Operation Select -ProcessId 15712 -DeploymentId $deploymentId `
  -ExpectedStateToken $stateToken -RunMode CASUAL `
  -StrategyId e71234fa-8-pirate-warrior-mcts-9b1f-4d29-8f4f
.\beta-control.ps1 -Operation Start -ProcessId 15712 -DeploymentId $deploymentId `
  -ExpectedStateToken $stateToken
.\beta-control.ps1 -Operation OpenSettingsTab -ProcessId 15712 `
  -DeploymentId $deploymentId -SettingsTab DEVELOPER_SETTINGS
.\beta-control.ps1 -Operation SetConfig -ProcessId 15712 `
  -DeploymentId $deploymentId -ExpectedStateToken $stateToken `
  -ConfigKey NEVER_SURRENDER -ConfigValue true
.\beta-control.ps1 -Operation Statistics -ProcessId 15712 `
  -DeploymentId $deploymentId -StatsStart 2026-12-18T00:00 `
  -StatsEnd 2026-12-19T00:00 -StatsNonSurrenderOnly true
```

The wrapper reads the real manifest identity and callers must use the returned
PID, deployment id, and state token; the numbers above are illustrative only.
There is intentionally no arbitrary click, key, process, force-close, restart,
direct config-file, or unsupported UI-control operation.

## CLI-remaining operations (2026-12-18)

Added operations: `StatsSnapshot`, `RestoreStats`, `UpdateStatus`,
`DownloadUpdate`, `LaunchGame`, `LaunchPlatform`, `InjectGame`,
`InjectStatus`, `CardGroupList/Get/Create/Update/Delete/Copy/Import/
Export`, `PluginList`, `PluginSetEnabled`, `PluginControlList`,
`PluginControlInvoke`. All are generic paramsJsonB64 operations.

Fences: read-only ops (snapshot/status/list/get/export/inject-status)
are safe-UI. Mutations keep the state-token + idle fence (paused, not
working, no game/session/queue/terminal cleanup). Launch/inject keep
paused + not-working but allow an already-alive game/platform, matching
the developer-settings button chains. Destructive/fenced ops require
`confirm=true` in params and `-Confirm` on the bridge script:
ResetStats, RestoreStats, DownloadUpdate, LaunchGame, LaunchPlatform,
InjectGame, CardGroupUpdate/Delete/Import, PluginSetEnabled,
PluginControlInvoke, plus confirm-required config keys.

Stats: `StatsSnapshot` returns the live counters + today's summary as
Base64 JSON payload. `ResetStats` returns the same snapshot taken
before the reset, so a drill is snapshot -> reset -> verify zero ->
`RestoreStats` with that backup -> verify restored. Restore only
accepts today's date and validated counter ranges; statistics records
are never touched.

Update: `CheckUpdate`/`UpdateStatus` are check-only. `DownloadUpdate`
requires confirm, an available update, and downloads only 鈥?it never
executes the update. `AUTO_UPDATE`/`UPDATE_DEV` are read-only config.

Card groups: CRUD/copy/import/export go through CardGroupUtil (the
settings UI store) and re-apply enabled groups. Create rejects an
existing name; import overwrites only with `overwrite=true`. Delete
returns the deleted group export as payload for restore. Card entries
are validated (id, dbfId, effect/action enums, weight bounds, at most
500 cards, no duplicates).

Plugins: `PluginList` enumerates deck-strategy and card-action plugins
(id/name/version/author/kind/enabled/spiCount). `PluginSetEnabled`
persists through the same disabled-list config as the settings
checkbox and reports the previous state. `PluginControlList`
enumerates the controls in the plugin-supplied
`graphicDescription()` pane (type/text/id/disabled/selected/invokeKind;
text-field contents are never surfaced). `PluginControlInvoke`
re-enumerates, bounds/type-checks the index, toggles
CheckBox/RadioButton/ToggleButton with the previous state reported for
restore, and fires Button/Hyperlink only under confirm + idle fence.
Other controls are list-only.

Config: every ConfigEnum key is classified exactly once 鈥?writable
(bool/int/long/double/enum/bounded string with ranges), read-only
(paths GAME_PATH/PLATFORM_PATH/PADDLEX_* read + validate, update
switches, version bookkeeping), or excluded with a recorded reason
(PLATFORM_PASSWORD and custom update-server username are credentials;
update sources, hotkey JSON, PREVENT_AC, internal/layout JSON, and
keys covered by dedicated operations). Confirm-required config keys:
POWER_BOOT, UNINSTALL_DLL_AFTER_QUIT_SOFT, ALLOW_GAME_INJECT,
ALLOW_PLATFORM_INJECT, STRATEGY, ENABLE_MOUSE, MOUSE_CONTROL_MODE,
SOFT_PROTECTED_MODE.

