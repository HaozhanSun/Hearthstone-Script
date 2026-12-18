# tools/hs-debug — Hearthstone Script debug/control CLI

`hs_debug.py [--channel stable|beta|release-candidate] <command>` (default beta, `rc` alias).
Per-command `--channel` overrides the global one. PID always comes from the
channel runtime's `hs-script.pid.json` marker (never first-javaw);
deploymentId from its manifest; log/artifact roots from the computed
runtimeKey. Bridges assert `-Channel` against root leaf,
`release-channel.json`, manifest, JAR hash, `build.info`, pid marker.

Commands: status | state | log | shots | fetch | capture | bundle |
control <op> | selector <action> | window <action>

- control ops: getstate start pause select save-default auto-start
  debug-run (Beta-only) schedule-priority schedule-rule show/hide-log
  open-settings/statistics/time, plus generic resume, check-update,
  reset-stats, open-version, clear-log, open-settings-tab, get-config,
  set-config, statistics, time-preset-{list,create,update,delete},
  time-rule-{list,create,update,delete} (`--params '{...}'`, `--tab/--key/
  --value/--name/--preset/--rule`). Generic ops forward operation +
  paramsJsonB64 (schema=2); app-side handlers for all ops above are
  implemented (groups A/B/C integrated). SetDebugRun is Beta-only;
  control/selector/UI bridges run on stable, beta, and release-candidate
  with channel identity asserted at every layer. Window titles: stable
  `hs-script`, beta `hs-script-beta`, RC `HS Script Release Candidate`.
- schedule-rule: one GetState snapshot supplies stateToken + full current
  rule; overrides (`--mode/--strategy/--start/--end/--enabled`) merge onto
  it. Partial/stale sends are rejected by CLI and bridge.
- selector: select | lease | cancel-lease | resume-lease | pause-lease |
  schedule-casual (`--mode/--strategy/--minutes/--preset/--rule/--start/--end`),
  wraps set-beta-selector.ps1 -AsJson with marker-PID identity.

Tests: `python3 -m unittest test_hs_debug` (offline; SSH mocked).
