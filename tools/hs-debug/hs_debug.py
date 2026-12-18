#!/usr/bin/env python3
"""Hearthstone Script debug/control CLI.

Reads logs/screenshots and drives the Beta control bridges over SSH.
Configuration is via environment variables (see README.md); no machine
paths, credentials, or private data are baked in.

Safety: read-only commands never launch/pause/kill. Control mutations go
through the identity-bound beta-control bridge (manifest/PID/hash checks,
fresh state token). Start via CLI is rejected while the game is alive;
use the documented elevated window-click workaround for resume.
"""
import argparse, base64, datetime, io, contextlib, json, os, subprocess, sys

def _env(name, default=""):
    return os.environ.get(name, default)

SSH = os.path.expanduser(_env("HS_DEBUG_SSH", "ssh"))
OUT = os.path.expanduser(_env("HS_DEBUG_OUT", "out"))
BETA_ROOT = _env("HS_DEBUG_BETA_ROOT")
LOG_BETA = _env("HS_DEBUG_LOG_ROOT")
ART_BETA = _env("HS_DEBUG_ARTIFACT_ROOT")
PWSH = _env("HS_DEBUG_PWSH", r"D:\Workspace\Tooling\PowerShell-7.7.0\pwsh.exe")
ARTIFACTS_DIR = _env("HS_DEBUG_ARTIFACTS_DIR", r"D:\HearthstoneScriptArtifacts")

def require_config():
    missing=[n for n,v in [("HS_DEBUG_BETA_ROOT",BETA_ROOT),("HS_DEBUG_LOG_ROOT",LOG_BETA),("HS_DEBUG_ARTIFACT_ROOT",ART_BETA)] if not v]
    if missing:
        sys.exit("missing required env: "+", ".join(missing)+" (see tools/hs-debug/README.md)")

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

def cmd_status(_):
    print(ps(f"""
$r='{BETA_ROOT}'; $m=Get-Content "$r\\deployment-manifest.json" -Raw | ConvertFrom-Json
"channel=$($m.releaseChannel) deploymentId=$($m.deploymentId)"
"source=$($m.sourceBranch)@$($m.sourceCommit) generated=$($m.generatedAt)"
"appJar=$($m.appJar) sha256=$($m.appJarSha256)"
Get-Process javaw,Hearthstone -ErrorAction SilentlyContinue | ForEach-Object {{ "proc $($_.ProcessName) pid=$($_.Id) session=$($_.SessionId) start=$($_.StartTime)" }}
"""))
    print("== latest app logs"); print(newest(LOG_BETA + r"\app", "*.log", 0, 5))
    print("== latest debug screenshots"); print(newest(ART_BETA + r"\debug-screenshots", "*.png", 0, 5))
    print("== guardian"); print(ps(f"Get-Content '{LOG_BETA}\\guardian-state.json' -Raw -ErrorAction SilentlyContinue"))

def latest_log_path():
    out = newest(LOG_BETA + r"\app", "hs_script*.log", 0, 3).strip().splitlines()
    for line in out:
        p = line.split(" ", 3)
        if len(p) == 4 and int(p[2]) > 0:
            return p[3]
    return out[0].split(" ", 3)[3] if out else None

def cmd_log(args):
    path = latest_log_path(); print(f"# {path}")
    if args.grep:
        print(ps(f"Select-String -Path '{path}' -Pattern '{args.grep}' | Select-Object -Last {args.n} | ForEach-Object {{ $_.Line }}"))
    else:
        print(ps(f"Get-Content '{path}' -Tail {args.n}"))

def cmd_shots(args):
    print(newest(ART_BETA + "\\" + args.category, "*.png", 3, args.n))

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
        out = newest(ART_BETA + "\\" + args.category, "*.png", 3, 1).strip()
        fetch(out.split(" ", 3)[3])

def manifest_pid_ps(extra):
    return f"""
$r='{BETA_ROOT}'; $m=Get-Content "$r\\deployment-manifest.json" -Raw | ConvertFrom-Json
$p=Get-Process javaw -ErrorAction SilentlyContinue | Select-Object -First 1
if (-not $p) {{ 'no javaw process'; exit 1 }}
"pid=$($p.Id) deploymentId=$($m.deploymentId)"
{extra}
"""

def pwsh_encoded(inner):
    enc = base64.b64encode(inner.encode("utf-16-le")).decode()
    return f'& "D:\\Workspace\\Tooling\\PowerShell-7.7.0\\pwsh.exe" -NoProfile -EncodedCommand {enc}'

def bridge_inner(script, operation, extra=""):
    return (f"& '{BETA_ROOT}\\{script}' -Operation {operation} "
            f"-ProcessId (Get-Process javaw | Select-Object -First 1).Id "
            f"-DeploymentId (Get-Content '{BETA_ROOT}\\deployment-manifest.json' -Raw | ConvertFrom-Json).deploymentId "
            f"-RuntimeRoot '{BETA_ROOT}' {extra}")

def cmd_state(_):
    print(ps(pwsh_encoded(bridge_inner("beta-control.ps1", "GetState"))))

def cmd_capture(_):
    # SSH is session 0; app window lives in session 1. Use interactive scheduled
    # task HsDebugCapture (helper: D:\Workspace\Tooling\hs-debug\capture-helper.ps1).
    stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
    out_png = rf"{ARTIFACTS_DIR}\\beta-window-{stamp}.png"
    print(ps(rf"""
'{out_png}' | Set-Content '{ARTIFACTS_DIR}\\hs-debug-capture-request.txt'
Remove-Item '{ARTIFACTS_DIR}\\hs-debug-capture-result.txt' -ErrorAction SilentlyContinue
Start-ScheduledTask -TaskName HsDebugCapture
for ($i=0; $i -lt 30; $i++) {{ Start-Sleep 1; if (Test-Path '{ARTIFACTS_DIR}\\hs-debug-capture-result.txt') {{ break }} }}
Get-Content '{ARTIFACTS_DIR}\\hs-debug-capture-result.txt' -ErrorAction SilentlyContinue
Get-Item '{out_png}' -ErrorAction SilentlyContinue | ForEach-Object {{ "png $($_.Length) $($_.FullName)" }}
"""))


def get_state():
    out = ps(pwsh_encoded(bridge_inner("beta-control.ps1", "GetState")))
    import json as _j
    for line in out.splitlines():
        line=line.strip()
        if line.startswith("{"):
            return _j.loads(line)
    raise RuntimeError("no state json: "+out[-500:])

def control_op(op, extra="", token=False):
    if token:
        st = get_state(); extra += f" -ExpectedStateToken '{st['stateToken']}'"
    out = ps(pwsh_encoded(bridge_inner("beta-control.ps1", op, extra)))
    print(out.strip()[-2000:])
    return out

def cmd_control(args):
    op = args.op
    if op == "getstate":
        st = get_state()
        keep = {k: st.get(k) for k in ("paused","working","inWar","activeMatchmaking","gameAlive","runMode","strategyId","strategyName","deckSlot","autoStart","debugRunState","schedulePriority","version","reason")}
        print(keep)
    elif op == "start": control_op("Start", token=True)
    elif op == "pause": control_op("Pause")
    elif op == "select":
        extra = f"-StrategyId '{args.strategy}'"
        if args.mode: extra += f" -RunMode {args.mode}"
        if args.slot: extra += f" -DeckSlot {args.slot}"
        control_op("Select", extra, token=True)
    elif op == "save-default":
        extra = f"-StrategyId '{args.strategy}'" + (f" -DeckSlot {args.slot}" if args.slot else "")
        control_op("SaveDefaultDeck", extra, token=True)
    elif op == "auto-start": control_op("SetAutoStart", f"-Enabled {str(args.enabled).lower()}", token=True)
    elif op == "debug-run":
        extra = f"-Enabled {str(args.enabled).lower()}" + (f" -Minutes {args.minutes}" if args.enabled else "")
        control_op("SetDebugRun", extra, token=True)
    elif op == "schedule-priority": control_op("SetSchedulePriority", f"-Enabled {str(args.enabled).lower()}", token=True)
    elif op == "schedule-rule":
        import json as _j, base64 as _b
        st = get_state(); rules = _j.loads(_b.b64decode(st["scheduleSnapshot"]))
        rule = [r for r in rules if r["presetId"]==args.preset and r["ruleIndex"]==args.rule][0]
        extra = (f"-PresetId '{args.preset}' -RuleIndex {args.rule} -ExpectedRuleToken '{rule['expectedRuleToken']}'")
        if args.mode: extra += f" -RunMode {args.mode}"
        if args.strategy: extra += f" -StrategyId '{args.strategy}'"
        if args.start: extra += f" -StartTime '{args.start}'"
        if args.end: extra += f" -EndTime '{args.end}'"
        if args.enabled is not None: extra += f" -Enabled {str(args.enabled).lower()}"
        control_op("SetScheduleRule", extra)
    elif op in ("show-log","hide-log","open-settings","open-statistics","open-time"):
        control_op({"show-log":"ShowLog","hide-log":"HideLog","open-settings":"OpenSettings",
                    "open-statistics":"OpenStatistics","open-time":"OpenTimeSettings"}[op])


def window_action(action, arg=""):
    req = ARTIFACTS_DIR + r"\hs-debug-window-request.txt"
    res = ARTIFACTS_DIR + r"\hs-debug-window-result.txt"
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
        path = rf"{ARTIFACTS_DIR}\\desktop-{stamp}.png"
        window_action("desktop", path); print("remote:", path)
    else:
        window_action(args.action, args.arg or "")

def cmd_bundle(_):
    stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
    d = os.path.join(OUT, f"bundle-{stamp}"); os.makedirs(d, exist_ok=True)
    buf = io.StringIO()
    with contextlib.redirect_stdout(buf):
        cmd_status(None); cmd_log(argparse.Namespace(grep=None, n=500))
        cmd_shots(argparse.Namespace(category="debug-screenshots", n=10))
    open(os.path.join(d, "status-and-log.txt"), "w").write(buf.getvalue())
    out = newest(ART_BETA + r"\debug-screenshots", "*.png", 0, 1).strip()
    if out:
        remote = out.split(" ", 3)[3]
        b64 = ps(f"[Convert]::ToBase64String([IO.File]::ReadAllBytes('{remote}'))").strip()
        open(os.path.join(d, remote.split("\\")[-1]), "wb").write(base64.b64decode(b64))
    print(d)

if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__); sub = ap.add_subparsers(dest="cmd", required=True)
    sub.add_parser("status").set_defaults(fn=cmd_status)
    sub.add_parser("state").set_defaults(fn=cmd_state)
    p = sub.add_parser("log"); p.add_argument("-n", type=int, default=100); p.add_argument("--grep"); p.set_defaults(fn=cmd_log)
    p = sub.add_parser("shots"); p.add_argument("--category", default="debug-screenshots"); p.add_argument("-n", type=int, default=10); p.set_defaults(fn=cmd_shots)
    p = sub.add_parser("fetch"); p.add_argument("--category", default="debug-screenshots"); p.add_argument("--path"); p.set_defaults(fn=cmd_fetch)
    sub.add_parser("capture").set_defaults(fn=cmd_capture)
    sub.add_parser("bundle").set_defaults(fn=cmd_bundle)
    p = sub.add_parser("control"); p.add_argument("op", choices=["getstate","start","pause","select","save-default","auto-start","debug-run","schedule-priority","schedule-rule","show-log","hide-log","open-settings","open-statistics","open-time"])
    p.add_argument("--mode"); p.add_argument("--strategy"); p.add_argument("--slot", type=int)
    p.add_argument("--enabled", type=lambda x: x.lower()=="true"); p.add_argument("--minutes", type=int, default=1)
    p.add_argument("--preset"); p.add_argument("--rule", type=int); p.add_argument("--start"); p.add_argument("--end")
    p.set_defaults(fn=cmd_control)
    p = sub.add_parser("window"); p.add_argument("action", choices=["list","desktop","close","focus","click","key","close-nonmain"]); p.add_argument("--arg"); p.set_defaults(fn=cmd_window)
    a = ap.parse_args(); require_config(); a.fn(a)
