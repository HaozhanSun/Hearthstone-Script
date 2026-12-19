#!/usr/bin/env python3
"""Collect Beta->RC online E2E evidence JSON, fail-closed.

Schema consumed by promote-beta-to-release-candidate.ps1
(Assert-VerificationEvidence): status, releaseChannel, sourceBranch,
sourceCommit, artifactName, artifactSha256, gamesCompleted>=3,
terminalMarkers>=3, scriptProcessStable, finalScreenshotPath (existing).

PASS is emitted only when every criterion is proven from the supplied
inputs. Otherwise status=FAIL with `reasons`, exit code 2. Never fabricates.

Inputs are files collected during the observation window (log slices from
deploy time onward), so counts describe this build's run, not history.
"""
import argparse, hashlib, json, re, sys
from pathlib import Path

TERMINAL = re.compile(r"(?:PLAYSTATE=|tag=PLAYSTATE value=)(WON|LOST|CONCEDED|TIED)\b")
WON = re.compile(r"(?:PLAYSTATE=WON|tag=PLAYSTATE value=WON)\b")
SCRIPT_PID = re.compile(r"LIFECYCLE_STATE .*?\bscriptPid=(\d+)")
TS = re.compile(r"^(\d{4}-\d{2}-\d{2})[ T](\d{2}:\d{2}:\d{2})")

def sha256_file(p):
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()

def count_power_log(text):
    # Real Power.log writes each terminal TAG_CHANGE twice: once under
    # GameState.DebugPrintPower and again under PowerTaskList.DebugPrintPower
    # (tag=PLAYSTATE value=... form). Count the GameState copy only; the
    # synthetic PLAYSTATE= form is never duplicated that way.
    markers = games = 0
    for line in text.splitlines():
        if "PowerTaskList" in line and "tag=PLAYSTATE value=" in line:
            continue
        for value in TERMINAL.findall(line):
            markers += 1
            if value == "WON":
                games += 1  # exactly one WON per completed game
    return games, markers

def app_log_facts(text, since=None):
    pids, first_ts, last_ts = [], None, None
    for line in text.splitlines():
        m = TS.match(line)
        if m:
            ts = f"{m.group(1)}T{m.group(2)}"
            if since and ts < since:
                continue
            first_ts = first_ts or ts
            last_ts = ts
        elif since:
            continue
        pm = SCRIPT_PID.search(line)
        if pm:
            pids.append(int(pm.group(1)))
    stable = len(pids) >= 2 and len(set(pids)) == 1
    return {"scriptPids": sorted(set(pids)), "samples": len(pids),
            "stable": stable, "firstTs": first_ts, "lastTs": last_ts}

def collect(manifest, jar_path, app_log_text, power_log_text,
            screenshot_path, state=None, since=None):
    reasons = []
    if manifest.get("releaseChannel") != "beta":
        reasons.append(f"manifest releaseChannel != beta: {manifest.get('releaseChannel')!r}")
    branch = manifest.get("sourceBranch") or ""
    commit = manifest.get("sourceCommit") or ""
    if not branch:
        reasons.append("manifest missing sourceBranch")
    if not re.fullmatch(r"[0-9a-fA-F]{40}", commit or ""):
        reasons.append("manifest sourceCommit is not a 40-hex commit")
    jar_name = manifest.get("appJar") or ""
    if not jar_name or "/" in jar_name or "\\" in jar_name:
        reasons.append("manifest appJar is not a runtime-local file name")
    jar_sha = (manifest.get("appJarSha256") or "").lower()
    if not re.fullmatch(r"[0-9a-f]{64}", jar_sha):
        reasons.append("manifest appJarSha256 is not 64-hex")
    if jar_path is None:
        reasons.append("actual JAR not supplied (--jar); hash unverified")
    elif Path(jar_path).name != jar_name:
        reasons.append(f"JAR name {Path(jar_path).name} != manifest appJar {jar_name}")
    elif sha256_file(jar_path) != jar_sha:
        reasons.append("JAR SHA256 does not match manifest appJarSha256")

    games, markers = count_power_log(power_log_text)
    if games < 3:
        reasons.append(f"gamesCompleted {games} < 3 (PLAYSTATE=WON count)")
    if markers < 3:
        reasons.append(f"terminalMarkers {markers} < 3")
    if markers < games:
        reasons.append("terminalMarkers < gamesCompleted; inconsistent Power.log")

    facts = app_log_facts(app_log_text, since)
    if not facts["stable"]:
        reasons.append(f"script process not proven stable: pids={facts['scriptPids']} samples={facts['samples']}")
    if state is not None:
        dep = manifest.get("deploymentId")
        if dep and state.get("deploymentId") not in (None, dep):
            reasons.append("state deploymentId does not match manifest")

    shot = Path(screenshot_path) if screenshot_path else None
    if not shot or not shot.is_file() or shot.stat().st_size == 0:
        reasons.append(f"final screenshot missing/empty: {screenshot_path}")
    elif shot.read_bytes()[:8] != b"\x89PNG\r\n\x1a\n":
        reasons.append("final screenshot is not a PNG")

    evidence = {
        "status": "PASS" if not reasons else "FAIL",
        "releaseChannel": "beta",
        "sourceBranch": branch,
        "sourceCommit": commit,
        "artifactName": jar_name,
        "artifactSha256": jar_sha,
        "gamesCompleted": games,
        "terminalMarkers": markers,
        "scriptProcessStable": bool(facts["stable"] and not reasons),
        "finalScreenshotPath": str(screenshot_path or ""),
        "collector": {"scriptPids": facts["scriptPids"], "pidSamples": facts["samples"],
                      "logWindow": [facts["firstTs"], facts["lastTs"]], "since": since},
    }
    if reasons:
        evidence["reasons"] = reasons
    return evidence

def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--manifest", required=True)
    ap.add_argument("--jar", help="deployed Beta JAR file (hash verified)")
    ap.add_argument("--app-log", required=True, help="app log slice from deploy onward")
    ap.add_argument("--power-log", required=True, help="Power.log slice from deploy onward")
    ap.add_argument("--screenshot", required=True, help="final screenshot PNG")
    ap.add_argument("--state-json", help="optional GetState JSON for deployment binding")
    ap.add_argument("--since", help="ISO timestamp; ignore app-log lines before it")
    ap.add_argument("--out", required=True)
    a = ap.parse_args(argv)
    manifest = json.loads(Path(a.manifest).read_text(encoding="utf-8-sig"))
    state = json.loads(Path(a.state_json).read_text(encoding="utf-8-sig")) if a.state_json else None
    ev = collect(manifest, a.jar,
                 Path(a.app_log).read_text(encoding="utf-8", errors="replace"),
                 Path(a.power_log).read_text(encoding="utf-8", errors="replace"),
                 a.screenshot, state, a.since)
    Path(a.out).write_text(json.dumps(ev, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(ev, indent=2))
    return 0 if ev["status"] == "PASS" else 2

if __name__ == "__main__":
    sys.exit(main())
