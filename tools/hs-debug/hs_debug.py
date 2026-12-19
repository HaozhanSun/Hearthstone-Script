#!/usr/bin/env python3
"""Hearthstone Script debug/control CLI via SSH to the frontier laptop.

Channels: stable | beta (default) | release-candidate (alias rc).
Identity is never guessed from "first javaw": PID comes from the channel
runtime's hs-script.pid.json marker, deploymentId from its manifest, and
log/artifact roots from the computed runtimeKey (SHA256 of the lowercased
canonical runtime root, first 24 hex chars, uppercase) -- the same key the
launcher/diagnostic-retention policy computes.

Mutating control ops fetch ONE GetState snapshot and send its stateToken
plus, for schedule-rule, the full current rule fields merged with overrides
(the app rejects partial rules and stale tokens). Generic ops
(resume/check-update/reset-stats/open-version/clear-log/open-settings-tab/
get-config/set-config/statistics/time-preset-*/time-rule-*) are forwarded
as operation + paramsJsonB64 (schema=2); app-side handlers are implemented
for all of them. SetDebugRun is Beta-only.

Channel skew: deployed bridge ps1s differ per channel/deployment (older
stable/RC builds may not declare -Channel/-AsJson, or ship no bridge at
all). Before invoking a bridge, a capability preflight reads the target
ps1's AST param block on the laptop and -Channel/-AsJson are emitted only
when declared; results are cached per (channel, script, deploymentId).
A missing bridge is a clear error naming channel/script/expected path --
never a silent fallback to another channel's bridge, and never a guessed
emit/omit when the preflight itself fails.
"""
import argparse, base64, datetime, hashlib, io, contextlib, json, os, re, subprocess, sys

def _env(name, default=""):
    return os.environ.get(name, default)


SSH = os.path.expanduser(_env("HS_DEBUG_SSH", "~/workspace/hearthstone/ssh-laptop.sh"))
OUT = os.path.expanduser(_env("HS_DEBUG_OUT", "~/workspace/hearthstone/debug/out"))
OUTPUTS_PARENT = _env(
    "HS_DEBUG_OUTPUTS_PARENT",
    r"C:\Users\yzjsh\Documents\Codex\2026-08-15\for-all-these-delay-short-are-2\outputs")
PWSH = _env("HS_DEBUG_PWSH", r"D:\Workspace\Tooling\PowerShell-7.7.0\pwsh.exe")

CHANNELS = {
    "stable": {"runtime_dir": "Hearthstone Script", "diag_dir": "Stable", "window_title": "hs-script"},
    "beta": {"runtime_dir": "Hearthstone Script Beta", "diag_dir": "Beta", "window_title": "hs-script-beta"},
    "release-candidate": {"runtime_dir": "Hearthstone Script Release Candidate",
                          "diag_dir": "ReleaseCandidate", "window_title": "HS Script Release Candidate"},
}
ALIASES = {"rc": "release-candidate", "releasecandidate": "release-candidate"}


def normalize_channel(name):
    c = (name or "beta").strip().lower()
    c = ALIASES.get(c, c)
    if c not in CHANNELS:
        raise SystemExit(f"unsupported channel {name!r} (stable|beta|release-candidate)")
    return c


def runtime_root(channel):
    channel = normalize_channel(channel)
    return OUTPUTS_PARENT + "\\" + CHANNELS[channel]["runtime_dir"]


def runtime_key(channel):
    return hashlib.sha256(runtime_root(channel).lower().encode()).hexdigest()[:24].upper()


def log_root(channel):
    channel = normalize_channel(channel)
    return rf"D:\HearthstoneScriptLogs\{CHANNELS[channel]['diag_dir']}\{runtime_key(channel)}"


def art_root(channel):
    channel = normalize_channel(channel)
    return rf"D:\HearthstoneScriptArtifacts\{CHANNELS[channel]['diag_dir']}\{runtime_key(channel)}"


# Back-compat names (beta defaults).
BETA_ROOT = runtime_root("beta")
LOG_BETA = log_root("beta")
ART_BETA = art_root("beta")


def ps(cmd):
    r = subprocess.run([SSH, cmd], capture_output=True, text=True, errors="replace", timeout=180)
    if r.returncode != 0:
        sys.stderr.write(r.stderr[-2000:])
    return r.stdout


def newest(root, pattern="*", depth=0, n=10):
    rec = f"-Recurse -Depth {depth}" if depth else ""
    return ps(f"Get-ChildItem '{root}' {rec} -File -Filter '{pattern}' -ErrorAction SilentlyContinue | "
              f"Sort-Object LastWriteTime -Descending | Select-Object -First {n} | "
              f"ForEach-Object {{ \"$($_.LastWriteTime.ToString('yyyy-MM-dd HH:mm:ss')) $($_.Length) $($_.FullName)\" }}")


def channel_of(args):
    return normalize_channel(getattr(args, "channel", None) or "beta")


def cmd_status(args):
    ch = channel_of(args); root = runtime_root(ch)
    print(ps(f"""
$r='{root}'; $m=Get-Content "$r\\deployment-manifest.json" -Raw | ConvertFrom-Json
"channel=$($m.releaseChannel) deploymentId=$($m.deploymentId) runtimeKey={runtime_key(ch)}"
"source=$($m.sourceBranch)@$($m.sourceCommit) generated=$($m.generatedAt)"
"appJar=$($m.appJar) sha256=$($m.appJarSha256)"
$mk=Get-Content "$r\\hs-script.pid.json" -Raw -ErrorAction SilentlyContinue | ConvertFrom-Json
if ($mk) {{ "marker pid=$($mk.processId) channel=$($mk.releaseChannel) deploymentId=$($mk.deploymentId) start=$($mk.processStartTimeUtc)" }} else {{ 'marker missing' }}
Get-Process javaw,Hearthstone -ErrorAction SilentlyContinue | ForEach-Object {{ "proc $($_.ProcessName) pid=$($_.Id) session=$($_.SessionId) start=$($_.StartTime)" }}
"""))
    print("== latest app logs"); print(newest(log_root(ch) + r"\app", "*.log", 0, 5))
    print("== latest debug screenshots"); print(newest(art_root(ch) + r"\debug-screenshots", "*.png", 0, 5))
    print("== guardian"); print(ps(f"Get-Content '{log_root(ch)}\\guardian-state.json' -Raw -ErrorAction SilentlyContinue"))


def latest_log_path(channel="beta"):
    out = newest(log_root(channel) + r"\app", "hs_script*.log", 0, 3).strip().splitlines()
    for line in out:
        p = line.split(" ", 3)
        if len(p) == 4 and int(p[2]) > 0:
            return p[3]
    return out[0].split(" ", 3)[3] if out else None


def cmd_log(args):
    path = latest_log_path(channel_of(args)); print(f"# {path}")
    if args.grep:
        print(ps(f"Select-String -Path '{path}' -Pattern '{args.grep}' | Select-Object -Last {args.n} | ForEach-Object {{ $_.Line }}"))
    else:
        print(ps(f"Get-Content '{path}' -Tail {args.n}"))


def cmd_shots(args):
    print(newest(art_root(channel_of(args)) + "\\" + args.category, "*.png", 3, args.n))


def fetch(remote):
    os.makedirs(OUT, exist_ok=True)
    b64 = ps(f"[Convert]::ToBase64String([IO.File]::ReadAllBytes('{remote}'))").strip()
    data = base64.b64decode(b64)
    local = os.path.join(OUT, remote.split("\\")[-1])
    open(local, "wb").write(data); print(f"{local} {len(data)} bytes"); return local


def cmd_fetch(args):
    if args.path:
        fetch(args.path)
    else:
        out = newest(art_root(channel_of(args)) + "\\" + args.category, "*.png", 3, 1).strip()
        fetch(out.split(" ", 3)[3])


def pwsh_encoded(inner):
    enc = base64.b64encode(inner.encode("utf-16-le")).decode()
    return f'& "{PWSH}" -NoProfile -EncodedCommand {enc}'


class BridgeMissingError(RuntimeError):
    """Target channel runtime has no such bridge ps1 deployed."""


# Capability cache: (channel, script, deploymentId) -> frozenset of declared
# param names (lowercased), or a BridgeMissingError for a missing bridge.
# _CAP_LATEST remembers the last deploymentId seen per (channel, script) so
# repeat calls in one CLI invocation skip the preflight round-trip; a caller
# that knows a newer deploymentId passes it and misses the stale entry.
_CAP_CACHE = {}
_CAP_LATEST = {}
_NO_POINTER = object()


def clear_capability_cache():
    _CAP_CACHE.clear(); _CAP_LATEST.clear()


def _validate_script(script):
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*\.ps1", script or ""):
        raise ValueError(f"invalid bridge script name {script!r}")


def _normalize_caps(caps):
    return frozenset(str(c).strip().lower() for c in caps if str(c).strip())


def _preflight_inner(channel, script):
    """PowerShell: report bridge existence, manifest deploymentId, and the
    ps1's declared param names from its AST (never executes the bridge)."""
    return (r"""
$root='__ROOT__'; $scriptPath="$root\__SCRIPT__"
$deploymentId=$null
try { $deploymentId=(Get-Content "$root\deployment-manifest.json" -Raw -ErrorAction Stop | ConvertFrom-Json).deploymentId } catch {}
if (-not (Test-Path -LiteralPath $scriptPath -PathType Leaf)) {
  [pscustomobject]@{exists=$false; deploymentId=$deploymentId; params=@(); parseErrors=@()} | ConvertTo-Json -Compress
  return
}
$tokens=$null; $parseErrors=$null
$ast=[System.Management.Automation.Language.Parser]::ParseFile($scriptPath,[ref]$tokens,[ref]$parseErrors)
$params=@()
if ($ast.ParamBlock) { $params=@($ast.ParamBlock.Parameters | ForEach-Object { $_.Name.VariablePath.UserPath }) }
[pscustomobject]@{exists=$true; deploymentId=$deploymentId; params=@($params);
  parseErrors=@($parseErrors | ForEach-Object { $_.Message })} | ConvertTo-Json -Compress -Depth 4
""".replace("__ROOT__", runtime_root(channel)).replace("__SCRIPT__", script))


def _as_list(value):
    if value is None:
        return []
    return value if isinstance(value, list) else [value]


def _parse_preflight(out, channel, script):
    for line in reversed((out or "").splitlines()):
        line = line.strip()
        if not line.startswith("{"):
            continue
        try:
            obj = json.loads(line)
        except ValueError:
            continue
        if not isinstance(obj, dict) or "exists" not in obj:
            continue
        deployment_id = obj.get("deploymentId") or None
        if not obj["exists"]:
            exc = BridgeMissingError(
                f"missing bridge: channel={channel} script={script} expected at "
                f"{runtime_root(channel)}\\{script} "
                f"(deploymentId={deployment_id or 'unknown'}); this {channel} runtime "
                f"has no {script} deployed -- deploy/promote a build that ships it or "
                f"use a channel that has it; refusing to fall back to another "
                f"channel's bridge")
            exc.deployment_id = deployment_id
            raise exc
        errors = _as_list(obj.get("parseErrors"))
        if errors:
            raise RuntimeError(
                f"bridge script {script} for channel={channel} failed AST parse, "
                f"refusing to guess its parameters: {errors[0]}")
        return deployment_id, _normalize_caps(_as_list(obj.get("params")))
    raise RuntimeError(
        f"capability preflight for channel={channel} script={script} returned no "
        f"parseable result; refusing to guess -Channel/-AsJson support: "
        f"{(out or '')[-300:]!r}")


def bridge_capabilities(channel, script, deployment_id=None, refresh=False):
    """Declared param names (lowercased frozenset) of channel's bridge ps1.

    Cached per (channel, script, deploymentId). Raises BridgeMissingError
    when the script is not deployed in that channel root, RuntimeError when
    the preflight itself cannot be read (fail closed, not cached)."""
    channel = normalize_channel(channel); _validate_script(script)
    if not refresh:
        key_id = deployment_id if deployment_id is not None else _CAP_LATEST.get(
            (channel, script), _NO_POINTER)
        if key_id is not _NO_POINTER and (channel, script, key_id) in _CAP_CACHE:
            cached = _CAP_CACHE[(channel, script, key_id)]
            if isinstance(cached, BridgeMissingError):
                raise BridgeMissingError(str(cached))
            return cached
    out = ps(pwsh_encoded(_preflight_inner(channel, script)))
    try:
        found_id, caps = _parse_preflight(out, channel, script)
    except BridgeMissingError as exc:
        _CAP_CACHE[(channel, script, exc.deployment_id)] = exc
        _CAP_LATEST[(channel, script)] = exc.deployment_id
        raise
    _CAP_CACHE[(channel, script, found_id)] = caps
    _CAP_LATEST[(channel, script)] = found_id
    return caps


def _resolve_caps(channel, script, caps):
    return bridge_capabilities(channel, script) if caps is None else _normalize_caps(caps)


def _reject_owned_flags(extra, script):
    if re.search(r"(?i)(?<![\w-])-(Channel|AsJson)\b", extra or ""):
        raise ValueError(f"-Channel/-AsJson are owned by capability preflight for "
                         f"{script}; do not pass them in extra")


def bridge_inner(channel, script, operation, extra="", caps=None):
    """Invoke a runtime bridge with marker PID (never first-javaw) + manifest
    deploymentId. -Channel is emitted only if the target ps1 declares it
    (capability preflight, cached); caps overrides the preflight (tests)."""
    channel = normalize_channel(channel)
    caps = _resolve_caps(channel, script, caps)
    _reject_owned_flags(extra, script)
    root = runtime_root(channel)
    channel_part = f" -Channel {channel}" if "channel" in caps else ""
    return (f"& '{root}\\{script}' -Operation {operation}{channel_part} "
            f"-ProcessId (Get-Content '{root}\\hs-script.pid.json' -Raw | ConvertFrom-Json).processId "
            f"-DeploymentId (Get-Content '{root}\\deployment-manifest.json' -Raw | ConvertFrom-Json).deploymentId "
            f"-RuntimeRoot '{root}' {extra}")


def get_state(channel="beta"):
    out = ps(pwsh_encoded(bridge_inner(channel, "beta-control.ps1", "GetState")))
    for line in out.splitlines():
        line = line.strip()
        if line.startswith("{"):
            return json.loads(line)
    raise RuntimeError("no state json: " + out[-500:])


def cmd_state(args):
    print(ps(pwsh_encoded(bridge_inner(channel_of(args), "beta-control.ps1", "GetState"))))


def cmd_capture(args):
    ch = channel_of(args)
    # SSH is session 0; app window lives in session 1. Use interactive scheduled
    # task HsDebugCapture (helper: D:\Workspace\Tooling\hs-debug\capture-helper.ps1).
    stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
    out_png = rf"D:\HearthstoneScriptArtifacts\{ch}-window-{stamp}.png"
    print(ps(rf"""
'{out_png}' | Set-Content 'D:\HearthstoneScriptArtifacts\hs-debug-capture-request.txt'
Remove-Item 'D:\HearthstoneScriptArtifacts\hs-debug-capture-result.txt' -ErrorAction SilentlyContinue
Start-ScheduledTask -TaskName HsDebugCapture
for ($i=0; $i -lt 30; $i++) {{ Start-Sleep 1; if (Test-Path 'D:\HearthstoneScriptArtifacts\hs-debug-capture-result.txt') {{ break }} }}
Get-Content 'D:\HearthstoneScriptArtifacts\hs-debug-capture-result.txt' -ErrorAction SilentlyContinue
Get-Item '{out_png}' -ErrorAction SilentlyContinue | ForEach-Object {{ "png $($_.Length) $($_.FullName)" }}
"""))


# --- control ---------------------------------------------------------------
GENERIC_OPS = {
    "resume": "Resume", "check-update": "CheckUpdate", "reset-stats": "ResetStats",
    "open-version": "OpenVersion", "clear-log": "ClearLog",
    "open-settings-tab": "OpenSettingsTab", "get-config": "GetConfig",
    "set-config": "SetConfig", "statistics": "Statistics",
    "time-preset-list": "TimePresetList", "time-preset-create": "TimePresetCreate",
    "time-preset-update": "TimePresetUpdate", "time-preset-delete": "TimePresetDelete",
    "time-rule-list": "TimeRuleList", "time-rule-create": "TimeRuleCreate",
    "time-rule-update": "TimeRuleUpdate", "time-rule-delete": "TimeRuleDelete",
    "stats-snapshot": "StatsSnapshot", "restore-stats": "RestoreStats",
    "update-status": "UpdateStatus", "download-update": "DownloadUpdate",
    "launch-game": "LaunchGame", "launch-platform": "LaunchPlatform",
    "inject-game": "InjectGame", "inject-status": "InjectStatus",
    "card-group-list": "CardGroupList", "card-group-get": "CardGroupGet",
    "card-group-create": "CardGroupCreate", "card-group-update": "CardGroupUpdate",
    "card-group-delete": "CardGroupDelete", "card-group-copy": "CardGroupCopy",
    "card-group-import": "CardGroupImport", "card-group-export": "CardGroupExport",
    "plugin-list": "PluginList", "plugin-set-enabled": "PluginSetEnabled",
    "plugin-control-list": "PluginControlList",
    "plugin-control-invoke": "PluginControlInvoke",
}
# Destructive / fenced ops: CLI refuses without --confirm, and forwards
# -Confirm to the bridge ps1 plus confirm=true in params. Download is
# check-only by default: check-update/update-status never download.
CONFIRM_OPS = {"reset-stats", "restore-stats", "download-update",
               "launch-game", "launch-platform", "inject-game",
               "card-group-update", "card-group-delete", "card-group-import",
               "plugin-set-enabled", "plugin-control-invoke"}
# Ops the app treats as safe-UI (no state token). Everything else must carry
# the token from a single fresh GetState snapshot.
SAFE_UI_OPS = {"getstate", "pause", "show-log", "hide-log", "open-settings",
               "open-statistics", "open-time", "open-version", "clear-log",
               "open-settings-tab", "get-config", "statistics",
               "time-preset-list", "time-rule-list",
               "stats-snapshot", "update-status", "inject-status",
               "card-group-list", "card-group-get", "card-group-export",
               "plugin-list", "plugin-control-list"}


def control_op(channel, op, extra="", state=None):
    """Send one control op. Unless op is safe-UI, attach ExpectedStateToken
    from `state` (fetched once here if not supplied by the caller, so a
    schedule-rule edit uses the SAME snapshot for token + rule fields)."""
    if op not in SAFE_UI_OPS and "-ExpectedStateToken" not in extra:
        st = state if state is not None else get_state(channel)
        if not st.get("stateToken"):
            raise RuntimeError("GetState snapshot has no stateToken; refusing stale/partial op")
        extra += f" -ExpectedStateToken '{st['stateToken']}'"
    out = ps(pwsh_encoded(bridge_inner(channel, "beta-control.ps1", _ps_op(op), extra)))
    print(out.strip()[-2000:])
    return out


def parse_bridge_response(out):
    """Last JSON object line from a bridge invocation, or None."""
    for line in reversed((out or "").splitlines()):
        line = line.strip()
        if line.startswith("{"):
            try:
                return json.loads(line)
            except ValueError:
                continue
    return None


def decode_payload(out):
    """Decoded base64-JSON payload from a bridge response, or None."""
    response = parse_bridge_response(out)
    payload = (response or {}).get("payload") or ""
    if not payload:
        return None
    try:
        return json.loads(base64.b64decode(payload))
    except (ValueError, TypeError):
        return None


def _ps_op(op):
    return {
        "getstate": "GetState", "start": "Start", "pause": "Pause", "select": "Select",
        "save-default": "SaveDefaultDeck", "auto-start": "SetAutoStart",
        "debug-run": "SetDebugRun", "schedule-priority": "SetSchedulePriority",
        "schedule-rule": "SetScheduleRule", "show-log": "ShowLog", "hide-log": "HideLog",
        "open-settings": "OpenSettings", "open-statistics": "OpenStatistics",
        "open-time": "OpenTimeSettings", **GENERIC_OPS,
    }[op]


def build_schedule_rule_extra(state, preset, rule_index, overrides):
    """Merge overrides onto the snapshot's full current rule. The app policy
    requires start/end/runMode/strategyId/enabled all present and the CAS
    expectedRuleToken; partial sends were the state-token-mismatch bug."""
    rules = json.loads(base64.b64decode(state["scheduleSnapshot"]))
    match = [r for r in rules if r["presetId"] == preset and r["ruleIndex"] == rule_index]
    if not match:
        raise SystemExit(f"schedule rule not in snapshot: preset={preset} rule={rule_index} "
                         f"(have {[(r['presetId'], r['ruleIndex']) for r in rules]})")
    rule = dict(match[0])
    for key, val in overrides.items():
        if val is not None:
            rule[key] = val
    return (f"-PresetId '{rule['presetId']}' -RuleIndex {rule['ruleIndex']} "
            f"-ExpectedRuleToken '{match[0]['expectedRuleToken']}' "
            f"-RunMode {rule['runMode']} -StrategyId '{rule['strategyId']}' "
            f"-StartTime '{rule['startTime']}' -EndTime '{rule['endTime']}' "
            f"-Enabled {str(rule['enabled']).lower()}")


def generic_params(args):
    params = {}
    if getattr(args, "params", None):
        params.update(json.loads(args.params))
    for key in ("tab", "key", "value", "preset", "name"):
        val = getattr(args, key, None)
        if val is not None:
            params[key] = val
    if getattr(args, "rule", None) is not None:
        params["ruleIndex"] = args.rule
    if getattr(args, "confirm", False):
        params["confirm"] = True
    if getattr(args, "group", None):
        params["groupName"] = args.group
    if getattr(args, "new_group", None):
        params["newGroupName"] = args.new_group
    if getattr(args, "plugin_id", None):
        params["pluginId"] = args.plugin_id
    if getattr(args, "control_index", None) is not None:
        params["controlIndex"] = args.control_index
    if getattr(args, "control_value", None) is not None:
        params["controlValue"] = args.control_value
    if getattr(args, "enabled", None) is not None:
        params["enabled"] = args.enabled
    if getattr(args, "overwrite", False):
        params["overwrite"] = True
    cards = None
    if getattr(args, "cards_file", None):
        cards = json.loads(open(args.cards_file, encoding="utf-8").read())
    elif getattr(args, "cards_json", None):
        cards = json.loads(args.cards_json)
    elif getattr(args, "import_file", None):
        imported = json.loads(open(args.import_file, encoding="utf-8").read())
        params.setdefault("groupName", imported.get("name", ""))
        if "enabled" in imported:
            params.setdefault("enabled", imported["enabled"])
        cards = imported.get("cards", [])
    if cards is not None:
        if not isinstance(cards, list):
            raise SystemExit("cards must be a JSON array")
        params["cards"] = cards
    if getattr(args, "backup_file", None) and getattr(args, "op", "") == "restore-stats":
        backup = open(args.backup_file, encoding="utf-8").read().strip()
        # Accept either the raw payload base64 or the decoded JSON.
        try:
            json.loads(backup)
            backup = base64.b64encode(backup.encode()).decode()
        except ValueError:
            pass
        params["backupJsonB64"] = backup
    return params


def cmd_control(args):
    ch = channel_of(args); op = args.op
    if op == "debug-run" and ch != "beta":
        raise SystemExit("debug-run is Beta-only; refusing on " + ch)
    if op == "getstate":
        st = get_state(ch)
        keep = {k: st.get(k) for k in ("paused", "working", "inWar", "activeMatchmaking", "gameAlive",
                "runMode", "strategyId", "strategyName", "deckSlot", "autoStart",
                "debugRunState", "schedulePriority", "version", "reason", "channel")}
        print(keep)
    elif op == "start":
        control_op(ch, op)
    elif op == "pause":
        control_op(ch, op)
    elif op == "select":
        extra = f"-StrategyId '{args.strategy}'"
        if args.mode: extra += f" -RunMode {args.mode}"
        if args.slot: extra += f" -DeckSlot {args.slot}"
        control_op(ch, op, extra)
    elif op == "save-default":
        extra = f"-StrategyId '{args.strategy}'" + (f" -DeckSlot {args.slot}" if args.slot else "")
        control_op(ch, op, extra)
    elif op == "auto-start":
        control_op(ch, op, f"-Enabled {str(args.enabled).lower()}")
    elif op == "debug-run":
        extra = f"-Enabled {str(args.enabled).lower()}" + (f" -Minutes {args.minutes}" if args.enabled else "")
        control_op(ch, op, extra)
    elif op == "schedule-priority":
        control_op(ch, op, f"-Enabled {str(args.enabled).lower()}")
    elif op == "schedule-rule":
        state = get_state(ch)  # single snapshot: token + full rule fields
        extra = build_schedule_rule_extra(state, args.preset, args.rule, {
            "runMode": args.mode, "strategyId": args.strategy,
            "startTime": args.start, "endTime": args.end, "enabled": args.enabled})
        control_op(ch, op, extra, state=state)
    elif op in GENERIC_OPS:
        if op in CONFIRM_OPS and not getattr(args, "confirm", False):
            raise SystemExit(
                f"{op} is destructive/fenced and requires --confirm; "
                "refusing to send it")
        params_b64 = base64.b64encode(json.dumps(generic_params(args)).encode()).decode()
        extra = f"-ParamsJsonB64 '{params_b64}'"
        if getattr(args, "confirm", False):
            extra += " -Confirm"
        out = control_op(ch, op, extra)
        decoded = decode_payload(out)
        if decoded is not None:
            print(json.dumps(decoded, ensure_ascii=False, indent=2))
            export_file = getattr(args, "export_file", None)
            backup_out = getattr(args, "backup_file", None)
            if export_file:
                open(export_file, "w", encoding="utf-8").write(
                    json.dumps(decoded, ensure_ascii=False, indent=2))
                print(f"exported to {export_file}")
            if backup_out and op in ("reset-stats", "stats-snapshot"):
                open(backup_out, "w", encoding="utf-8").write(
                    json.dumps(decoded, ensure_ascii=False, indent=2))
                print(f"stats backup written to {backup_out}")
    elif op in SAFE_UI_OPS:
        control_op(ch, op)


# --- selector lease ----------------------------------------------------------
SELECTOR_STRATEGIES = ("ElementalMageMcts", "PirateWarriorMcts", "PirateDemonHunterMcts")


def selector_inner(channel, args, caps=None):
    """-Channel/-AsJson emitted only if set-beta-selector.ps1 declares them
    (capability preflight, cached); caps overrides the preflight (tests)."""
    channel = normalize_channel(channel)
    caps = _resolve_caps(channel, "set-beta-selector.ps1", caps)
    root = runtime_root(channel)
    channel_part = f" -Channel {channel}" if "channel" in caps else ""
    asjson_part = " -AsJson" if "asjson" in caps else ""
    parts = [f"& '{root}\\set-beta-selector.ps1'{channel_part} -RuntimeRoot '{root}'{asjson_part}",
             f"-Mode {args.mode} -Strategy {args.strategy}"]
    if args.action == "lease":
        parts.append(f"-ManualTestLease -ManualTestLeaseMinutes {args.minutes}")
    elif args.action == "cancel-lease":
        parts.append("-CancelManualTestLease")
    elif args.action == "resume-lease":
        parts.append("-ResumeManualTestLease")
    elif args.action == "pause-lease":
        parts.append("-PauseManualTestLease")
    elif args.action == "schedule-casual":
        parts.append(f"-SetActiveScheduleRuleCasual -SchedulePresetId '{args.preset}' "
                     f"-ScheduleRuleIndex {args.rule} -ExpectedStartTime '{args.start}' "
                     f"-ExpectedEndTime '{args.end}'")
    return " ".join(parts)


def cmd_selector(args):
    print(ps(pwsh_encoded(selector_inner(channel_of(args), args))).strip()[-2000:])


def window_action(action, arg=""):
    req = "D:\\HearthstoneScriptArtifacts\\hs-debug-window-request.txt"
    res = "D:\\HearthstoneScriptArtifacts\\hs-debug-window-result.txt"
    out = ps(f"""
@('{action}','{arg}') | Set-Content '{req}'
Remove-Item '{res}' -ErrorAction SilentlyContinue
Start-ScheduledTask -TaskName HsDebugWindow
for ($i=0; $i -lt 30; $i++) {{ Start-Sleep 1; if (Test-Path '{res}') {{ break }} }}
Get-Content '{res}' -ErrorAction SilentlyContinue
""")
    print(out.strip()); return out


def cmd_window(args):
    if args.action == "desktop":
        stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
        path = rf"D:\HearthstoneScriptArtifacts\desktop-{stamp}.png"
        window_action("desktop", path); print("remote:", path)
    else:
        window_action(args.action, args.arg or "")


def cmd_readiness(args):
    """RC/stable/beta bridge live-drill readiness, read-only.

    For each channel: manifest identity, bridge scripts present with
    their declared params (capability preflight), pid marker, and
    whether the marker process is alive. Never sends a control op, so
    it is safe while another lane holds the live-channel locks; a live
    drill still needs those locks plus a fresh GetState token.
    """
    channels = [channel_of(args)] if getattr(args, "channel", None) not in (None, "all") \
        else ["stable", "beta", "release-candidate"]
    for ch in channels:
        root = runtime_root(ch)
        print(f"== {ch} root={root}")
        print(ps(f"""
$r='{root}'
$m=Get-Content "$r\\deployment-manifest.json" -Raw -ErrorAction SilentlyContinue | ConvertFrom-Json
if ($m) {{ "manifest channel=$($m.releaseChannel) deploymentId=$($m.deploymentId) source=$($m.sourceBranch)@$($m.sourceCommit)" }} else {{ 'manifest missing' }}
$mk=Get-Content "$r\\hs-script.pid.json" -Raw -ErrorAction SilentlyContinue | ConvertFrom-Json
if ($mk) {{
  $alive=[bool](Get-Process -Id $mk.processId -ErrorAction SilentlyContinue)
  "marker pid=$($mk.processId) channel=$($mk.releaseChannel) deploymentId=$($mk.deploymentId) alive=$alive"
}} else {{ 'marker missing' }}
foreach ($script in @('beta-control.ps1','beta-ui-command.ps1','set-beta-selector.ps1','channel-bridge.psm1')) {{
  $exists=Test-Path -LiteralPath (Join-Path $r $script) -PathType Leaf
  "bridge $script exists=$exists"
}}
"""))
        for script in ("beta-control.ps1", "set-beta-selector.ps1"):
            try:
                caps = bridge_capabilities(ch, script, refresh=True)
                print(f"  {script} params={sorted(caps)}")
            except Exception as exc:  # missing bridge is a readiness result
                print(f"  {script} unavailable: {exc}")


def cmd_bundle(args):
    ch = channel_of(args)
    stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
    d = os.path.join(OUT, f"bundle-{ch}-{stamp}"); os.makedirs(d, exist_ok=True)
    buf = io.StringIO()
    with contextlib.redirect_stdout(buf):
        cmd_status(argparse.Namespace(channel=ch))
        cmd_log(argparse.Namespace(channel=ch, grep=None, n=500))
        cmd_shots(argparse.Namespace(channel=ch, category="debug-screenshots", n=10))
    open(os.path.join(d, "status-and-log.txt"), "w").write(buf.getvalue())
    out = newest(art_root(ch) + r"\debug-screenshots", "*.png", 0, 1).strip()
    if out:
        remote = out.split(" ", 3)[3]
        b64 = ps(f"[Convert]::ToBase64String([IO.File]::ReadAllBytes('{remote}'))").strip()
        open(os.path.join(d, remote.split("\\")[-1]), "wb").write(base64.b64decode(b64))
    print(d)


CONTROL_OPS = (["getstate", "start", "pause", "select", "save-default", "auto-start",
                "debug-run", "schedule-priority", "schedule-rule", "show-log", "hide-log",
                "open-settings", "open-statistics", "open-time"] + sorted(GENERIC_OPS))


def build_parser():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--channel", default="beta", help="stable|beta|release-candidate (rc)")
    sub = ap.add_subparsers(dest="cmd", required=True)

    def add(name):
        p = sub.add_parser(name)
        p.add_argument("--channel", default=argparse.SUPPRESS, help="override global --channel")
        return p

    add("status").set_defaults(fn=cmd_status)
    add("state").set_defaults(fn=cmd_state)
    p = add("log"); p.add_argument("-n", type=int, default=100); p.add_argument("--grep"); p.set_defaults(fn=cmd_log)
    p = add("shots"); p.add_argument("--category", default="debug-screenshots"); p.add_argument("-n", type=int, default=10); p.set_defaults(fn=cmd_shots)
    p = add("fetch"); p.add_argument("--category", default="debug-screenshots"); p.add_argument("--path"); p.set_defaults(fn=cmd_fetch)
    add("capture").set_defaults(fn=cmd_capture)
    add("readiness").set_defaults(fn=cmd_readiness)
    add("bundle").set_defaults(fn=cmd_bundle)
    p = add("control"); p.add_argument("op", choices=CONTROL_OPS)
    p.add_argument("--mode"); p.add_argument("--strategy"); p.add_argument("--slot", type=int)
    p.add_argument("--enabled", type=lambda x: x.lower() == "true")
    p.add_argument("--minutes", type=int, default=1)
    p.add_argument("--preset"); p.add_argument("--rule", type=int)
    p.add_argument("--start"); p.add_argument("--end")
    p.add_argument("--tab"); p.add_argument("--key"); p.add_argument("--value"); p.add_argument("--name")
    p.add_argument("--params", help="JSON object merged into generic-op params")
    p.add_argument("--confirm", action="store_true",
                   help="required for destructive/fenced ops (reset/restore/"
                        "download/launch/inject/card-group write/plugin invoke)")
    p.add_argument("--group", help="card-group name")
    p.add_argument("--new-group", help="card-group new name (rename/copy)")
    p.add_argument("--plugin-id")
    p.add_argument("--control-index", type=int)
    p.add_argument("--control-value", type=lambda x: x.lower() == "true")
    p.add_argument("--cards-json", help="JSON array of card entries")
    p.add_argument("--cards-file", help="file with JSON array of card entries")
    p.add_argument("--import-file", help="card-group export JSON to import")
    p.add_argument("--export-file", help="write decoded payload JSON here")
    p.add_argument("--backup-file",
                   help="stats backup JSON: written by reset-stats/"
                        "stats-snapshot, read by restore-stats")
    p.add_argument("--overwrite", action="store_true",
                   help="card-group-import: replace an existing group")
    p.set_defaults(fn=cmd_control)
    p = add("selector")
    p.add_argument("action", choices=["select", "lease", "cancel-lease", "resume-lease",
                                      "pause-lease", "schedule-casual"])
    p.add_argument("--mode", default="CASUAL", choices=["CASUAL", "WILD"])
    p.add_argument("--strategy", default="PirateWarriorMcts", choices=list(SELECTOR_STRATEGIES))
    p.add_argument("--minutes", type=int, default=15)
    p.add_argument("--preset"); p.add_argument("--rule", type=int, default=-1)
    p.add_argument("--start"); p.add_argument("--end")
    p.set_defaults(fn=cmd_selector)
    p = add("window"); p.add_argument("action", choices=["list", "desktop", "close", "focus", "click", "key", "close-nonmain", "close-game"]); p.add_argument("--arg"); p.set_defaults(fn=cmd_window)
    return ap


if __name__ == "__main__":
    a = build_parser().parse_args()
    try:
        a.fn(a)
    except BridgeMissingError as exc:
        raise SystemExit(str(exc))
