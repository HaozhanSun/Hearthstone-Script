#!/usr/bin/env python3
"""Hearthstone channel promotion toolkit: Beta -> RC -> Stable, fail-closed.

One-command automation around the laptop scripts
``promote-beta-to-release-candidate.ps1`` and ``build-and-deploy.ps1``,
driven over the SSH wrapper (``HS_DEBUG_SSH``, same convention as
``hs_debug.py``: the wrapper receives one remote command string).
Remote PowerShell is always sent as a base64 ``-EncodedCommand``
(UTF-16LE), so quoting never depends on the SSH layer.

Safety model
------------
* Dry-run is the DEFAULT. Nothing executes remotely unless ``--execute``
  is passed explicitly. ``--dry-run`` records every command that would
  run (argv + decoded PowerShell) in the JSON report and runs none.
* User evidence override is explicit and fail-closed:
  ``--user-override-evidence "<reason>"`` waives ONLY the >=3
  games/terminal-markers count threshold (still >=1 game, markers >=
  games). Identity binding (branch/commit/artifact/hash/channel/
  status/stable-process/screenshot) is never waived, an empty reason
  or combination with --no-evidence blocks, and the override (reason,
  counts, waived threshold) is recorded in the JSON report and passed
  to the promote script as -UserOverrideEvidenceReason.
* Preflight is fail-closed: channel identity, version and the deployed
  JAR SHA256 are verified against ``deployment-manifest.json`` before
  any mutation; Beta evidence must match the Beta manifest exactly
  (branch, commit, artifact name + hash, >=3 games, >=3 terminal
  markers, stable script PID, screenshot path).
* A local lock file (``--locks-dir``) refuses to run under a different
  ``--lock-owner``. This is a local lock only; it does not replace any
  coordinator lock on the laptop.
* Processes are killed ONLY with ``--authorize-kill`` (script JVM +
  its guardian; the game itself needs ``--authorize-kill-game`` too).
  Stopping is pause-first via the channel control bridge when present,
  and guardian-aware: a guardian that could restart the app blocks the
  stop unless killing it is authorized. Only processes whose command
  line matches the channel root/JAR are ever stopped.
* Log-parity gate (2026-12-18 v986 lesson: same JAR, Beta-only log
  noise reduction, RC buried reasoning under E2E_/SurrenderPolicy
  flood): preflight, beta-to-rc, rc-to-stable and full all run
  ``verify-rc-log-parity`` fail-closed BEFORE any PASS verdict or
  Stable deploy claim. It requires RC reasoning lines > 0,
  ``screenshotReasoningVisible`` attested true
  (--screenshot-reasoning-visible, only after viewing the RC
  screenshot), RC E2E_/reasoning <= max(40, 3x Beta ratio), and
  SurrenderPolicy <= 20 per 1k RC log lines. A missing RC app log
  is a blocker (LOG_PARITY_LOG_MISSING), never a pass;
  --skip-observe/--skip-screenshot do not waive it. In beta-to-rc/
  full the gate runs after observe+screenshot, so an unattended run
  BLOCKS there for screenshot attestation (auto-rollback restores
  Beta); view the screenshot, then claim PASS / deploy Stable via
  preflight or rc-to-stable with the attestation flag. Dry-run:
  local log files are evaluated for real; remote log paths are only
  recorded, the step reports SKIPPED "NOT verified", and a dry-run
  PASS is a plan-only verdict, not a parity/PASS/deploy claim.
* RC -> Stable merges the exact RC-verified commit into main, runs the
  configured test command, deploys Stable, verifies the Stable
  manifest, and prunes only branches already contained in main
  (``git branch -d``, never ``-D``; canonical branches always kept).
  Pushing main is opt-in (``--push``).
* On failure after Beta was stopped, Beta is restored automatically
  unless ``--no-auto-rollback``. ``rollback`` restores Beta and
  reports; it never rewrites git history.

Configuration (flags override environment; no machine paths baked in,
no passwords/secrets anywhere):
  HS_DEBUG_SSH            SSH wrapper command (default: ssh)
  HS_DEBUG_PWSH           remote PowerShell 7 path (default: pwsh.exe)
  HS_DEBUG_BETA_ROOT / HS_DEBUG_RC_ROOT / HS_DEBUG_STABLE_ROOT
                          channel runtime roots (deployment-manifest.json)
  HS_DEBUG_WORKTREE       laptop git worktree (ProjectRoot default)
  HS_DEBUG_PROJECT_ROOT / HS_DEBUG_PROMOTION_WORKTREE
  HS_DEBUG_PROMOTE_PS1 / HS_DEBUG_BUILD_SCRIPT
                          default: <worktree>\\promote-beta-to-release-candidate.ps1
                                   <worktree>\\build-and-deploy.ps1
  HS_DEBUG_SHORTCUT_ROOT  folder holding channel .lnk shortcuts
  HS_DEBUG_POWER_LOG      Hearthstone Power.log path on the laptop
  HS_DEBUG_ARTIFACTS_DIR  capture request/result + PNG dir (HsDebugCapture)
  HS_DEBUG_LOG_ROOT       Beta log root (guardian-state.json, optional)
  HS_DEBUG_BETA_APP_LOG / HS_DEBUG_RC_APP_LOG
                          Beta/RC hs_script.log paths for the log-parity
                          gate (local file, or laptop path counted remotely)
  HS_DEBUG_SCREENSHOT_REASONING_VISIBLE=1
                          screenshotReasoningVisible attestation (see above)
  HS_DEBUG_LOCKS_DIR / HS_DEBUG_LOCK_OWNER
  HS_DEBUG_RC_BRANCH      default: release-candidate

Known gaps (also emitted in every report):
  * No RC control bridge is known to exist, so --mode/--slot/--strategy
    are applied only when --rc-control-script is supplied; otherwise
    the RC runtime's saved default is assumed and the observed games
    are the proof it ran. --require-run-config turns that into BLOCKED.
  * Shortcut name defaults ("Hearthstone Script Beta.lnk" etc.) are a
    convention to verify per host; launch verifies the resulting
    process identity against the channel manifest and fails closed.
  * The screenshot helper captures the app window via the interactive
    capture task; window identity beyond a valid PNG is not proven.
    screenshotReasoningVisible is therefore a human attestation
    (--screenshot-reasoning-visible): the toolkit cannot see whether
    the reasoning panel is visible in the PNG, so absence of the
    attestation blocks PASS/Stable deploy (fail-closed).
  * build-and-deploy.ps1 -Channel value for Stable is assumed "stable"
    (--stable-channel-name to override).
"""
import argparse
import base64
import datetime
import getpass
import json
import os
import re
import socket
import subprocess
import sys
import tempfile
import time
import uuid
from dataclasses import dataclass, field

__all__ = [
    "validate_manifest", "validate_evidence", "evidence_override_record",
    "parse_version",
    "count_log_markers", "check_log_parity",
    "plan_steps", "prune_eligible", "run_promotion", "main",
    "Options", "resolve_options", "DryRunRunner", "SubprocessRunner",
    "CommandResult", "BlockedError", "StepError",
]

SCHEMA_VERSION = 1
EXIT_PASS, EXIT_FAIL, EXIT_BLOCKED = 0, 2, 3
DEFAULT_CANONICAL = {"main", "master", "beta", "stable", "release-candidate", "rc"}
_CHANNEL_ALIASES = {
    "beta": "beta",
    "rc": "rc",
    "release-candidate": "rc",
    "release_candidate": "rc",
    "releasecandidate": "rc",
    "stable": "stable",
}
_COMMANDS = ("preflight", "beta-to-rc", "rc-to-stable", "full", "rollback")


class BlockedError(Exception):
    """Precondition not met (missing config/lock/authorization): exit 3."""


class StepError(Exception):
    """A step ran and failed verification/execution: exit 2."""


# ---------------------------------------------------------------- pure logic

def normalize_channel(channel):
    return _CHANNEL_ALIASES.get(str(channel or "").strip().lower())


def parse_version(value):
    """Extract a version tuple from a string/manifest field, else None.

    Accepts "4.16.971", "v4.16.971", JAR names embedding the version,
    or an exact two-part "4.16". Returns e.g. (4, 16, 971).
    """
    if value is None:
        return None
    if isinstance(value, (tuple, list)) and value and all(
            isinstance(v, int) and not isinstance(v, bool) for v in value):
        return tuple(value)
    text = str(value).strip()
    m = re.search(r"(?<![\d.])v?(\d+\.\d+\.\d+(?:\.\d+)?)(?!\d)(?!\.\d)", text)
    if not m:
        m = re.fullmatch(r"v?(\d+\.\d+)", text)
    if not m:
        return None
    return tuple(int(p) for p in m.group(1).split("."))


def format_version(version):
    return ".".join(str(p) for p in version) if version else None


def manifest_version(manifest):
    if not isinstance(manifest, dict):
        return None
    for key in ("version", "appVersion", "releaseVersion", "buildVersion"):
        v = parse_version(manifest.get(key))
        if v:
            return v
    return parse_version(manifest.get("appJar"))


def validate_manifest(manifest, channel):
    """Return a list of reasons the manifest is not a valid `channel`
    deployment manifest; empty list means valid. Pure, fail-closed."""
    reasons = []
    if not isinstance(manifest, dict):
        return [f"manifest is not a JSON object: {type(manifest).__name__}"]
    want = normalize_channel(channel)
    if want is None:
        reasons.append(f"unknown channel: {channel!r}")
    got = normalize_channel(manifest.get("releaseChannel"))
    if got is None:
        reasons.append(
            f"manifest releaseChannel missing/unknown: {manifest.get('releaseChannel')!r}")
    elif want is not None and got != want:
        reasons.append(
            f"manifest releaseChannel {manifest.get('releaseChannel')!r} != {channel!r}")
    branch = manifest.get("sourceBranch") or ""
    if not isinstance(branch, str) or not branch.strip() or any(c.isspace() for c in branch):
        reasons.append(f"manifest sourceBranch missing/invalid: {branch!r}")
    commit = manifest.get("sourceCommit") or ""
    if not isinstance(commit, str) or not re.fullmatch(r"[0-9a-fA-F]{40}", commit):
        reasons.append("manifest sourceCommit is not a 40-hex commit")
    jar = manifest.get("appJar") or ""
    if (not isinstance(jar, str) or not jar or "/" in jar or "\\" in jar
            or not jar.lower().endswith(".jar")):
        reasons.append(f"manifest appJar is not a runtime-local .jar name: {jar!r}")
    sha = manifest.get("appJarSha256") or ""
    if not isinstance(sha, str) or not re.fullmatch(r"[0-9a-fA-F]{64}", sha):
        reasons.append("manifest appJarSha256 is not 64-hex")
    if not str(manifest.get("deploymentId") or "").strip():
        reasons.append("manifest deploymentId missing")
    if manifest_version(manifest) is None:
        reasons.append("manifest version unparseable (no version field / appJar version)")
    return reasons


def _is_int(v):
    return isinstance(v, int) and not isinstance(v, bool)


def validate_evidence(evidence, manifest, user_override_reason=None):
    """Return reasons Beta evidence does not exactly prove `manifest`.
    Pure, fail-closed; empty list means exact-match PASS evidence.

    ``user_override_reason`` (explicit user authorization, recorded by
    the caller) waives ONLY the >=3 games/terminal-markers threshold,
    and only down to >=1 game with markers >= games. Every identity
    field still must match exactly; a blank reason waives nothing."""
    reasons = []
    if not isinstance(evidence, dict):
        return [f"evidence is not a JSON object: {type(evidence).__name__}"]
    if not isinstance(manifest, dict):
        return ["manifest missing; evidence cannot be bound to a build"]
    if evidence.get("status") != "PASS":
        reasons.append(f"evidence status != PASS: {evidence.get('status')!r}")
    if normalize_channel(evidence.get("releaseChannel")) != "beta":
        reasons.append(
            f"evidence releaseChannel != beta: {evidence.get('releaseChannel')!r}")
    if evidence.get("sourceBranch") != manifest.get("sourceBranch"):
        reasons.append(
            f"evidence sourceBranch {evidence.get('sourceBranch')!r} != "
            f"manifest {manifest.get('sourceBranch')!r}")
    ev_commit = str(evidence.get("sourceCommit") or "").lower()
    mf_commit = str(manifest.get("sourceCommit") or "").lower()
    if not re.fullmatch(r"[0-9a-f]{40}", ev_commit) or ev_commit != mf_commit:
        reasons.append("evidence sourceCommit does not exactly match manifest")
    if evidence.get("artifactName") != manifest.get("appJar"):
        reasons.append(
            f"evidence artifactName {evidence.get('artifactName')!r} != "
            f"manifest appJar {manifest.get('appJar')!r}")
    ev_sha = str(evidence.get("artifactSha256") or "").lower()
    mf_sha = str(manifest.get("appJarSha256") or "").lower()
    if not re.fullmatch(r"[0-9a-f]{64}", ev_sha) or ev_sha != mf_sha:
        reasons.append("evidence artifactSha256 does not exactly match manifest")
    games, markers = evidence.get("gamesCompleted"), evidence.get("terminalMarkers")
    override = bool(str(user_override_reason or "").strip())
    min_games = 1 if override else 3
    min_markers = 1 if override else 3
    if not _is_int(games) or games < min_games:
        reasons.append(f"evidence gamesCompleted {games!r} < {min_games}"
                       + (" (user override floor)" if override else ""))
    if not _is_int(markers) or markers < min_markers:
        reasons.append(f"evidence terminalMarkers {markers!r} < {min_markers}"
                       + (" (user override floor)" if override else ""))
    if _is_int(games) and _is_int(markers) and markers < games:
        reasons.append("evidence terminalMarkers < gamesCompleted; inconsistent")
    if evidence.get("scriptProcessStable") is not True:
        reasons.append("evidence scriptProcessStable is not true")
    shot = evidence.get("finalScreenshotPath")
    if not isinstance(shot, str) or not shot.strip():
        reasons.append("evidence finalScreenshotPath missing")
    return reasons


def evidence_override_record(evidence, user_override_reason):
    """Audit record for an explicit user evidence override, else None.

    Pure. ``applied`` is True only when the override actually waived
    the >=3 threshold (counts below 3); passing the flag with full
    evidence records applied=False so the report never overclaims."""
    reason = str(user_override_reason or "").strip()
    if not reason:
        return None
    ev = evidence if isinstance(evidence, dict) else {}
    games, markers = ev.get("gamesCompleted"), ev.get("terminalMarkers")
    applied = bool((_is_int(games) and games < 3)
                   or (_is_int(markers) and markers < 3))
    return {
        "userOverride": True,
        "reason": reason,
        "applied": applied,
        "waived": "gamesCompleted/terminalMarkers >= 3 threshold" if applied else None,
        "gamesCompleted": games,
        "terminalMarkers": markers,
        "sourceBranch": ev.get("sourceBranch"),
        "sourceCommit": ev.get("sourceCommit"),
        "artifactName": ev.get("artifactName"),
    }


# ------------------------------------------------------------- log parity
# Ported from promotion-toolkit/promotion.py check_log_parity (prevention
# #20, 2026-12-18): version/hash identity is not behavior identity. RC
# must look like Beta in the displayed log: reasoning present (log +
# screenshot), E2E and surrender spam suppressed. Ratios are per
# reasoning line, not per log line: the v986 RC denominator was
# inflated by the spam itself (E2E_/reasoning 190 vs Beta 15,
# SurrenderPolicy 56,797 lines).

def count_log_markers(app_log):
    """Marker counts for one app log text. Pure."""
    log = app_log or ""
    return {
        "lines": log.count("\n") + (1 if log else 0),
        "reasoning": log.count("MCTS_DECISION_EXPLANATION"),
        "e2e": log.count("E2E_"),
        "surrender": log.count("SurrenderPolicy"),
        "warn": log.count(" WARN "),
    }


def _marker_counts(value):
    """Normalize log text / counts dict / None to a counts dict or None."""
    if value is None:
        return None
    if isinstance(value, dict):
        return {k: int(value.get(k) or 0)
                for k in ("lines", "reasoning", "e2e", "surrender", "warn")}
    return count_log_markers(str(value))


def check_log_parity(beta_log, rc_log, screenshot_reasoning_visible):
    """Return parity blocker strings ("CODE: detail => remediation");
    empty list means RC log parity holds. Pure, fail-closed.

    ``beta_log``/``rc_log`` are log text or count_log_markers dicts;
    ``rc_log=None`` (missing RC log) is a blocker, never a pass.
    ``beta_log=None`` only drops the Beta-ratio term (limit 40).
    ``screenshot_reasoning_visible`` must be exactly True.
    """
    rc = _marker_counts(rc_log)
    if rc is None:
        return ["LOG_PARITY_LOG_MISSING: RC app log not supplied "
                "(--rc-app-log / HS_DEBUG_RC_APP_LOG) => read the RC "
                "hs_script.log (all rotated chunks in window); missing "
                "RC log blocks PASS/deploy, it never passes"]
    beta = _marker_counts(beta_log) or count_log_markers("")
    blockers = []
    if rc["reasoning"] == 0:
        blockers.append(
            "RC_REASONING_ABSENT: RC log has 0 MCTS_DECISION_EXPLANATION "
            "lines => beta-derived decision UI gate (isBetaDerived), "
            "redeploy, re-observe")
    if screenshot_reasoning_visible is not True:
        blockers.append(
            f"RC_REASONING_SCREENSHOT_UNVERIFIED: "
            f"screenshotReasoningVisible={screenshot_reasoning_visible!r}; "
            "UI screenshot must show card-play reasoning panel, not E2E "
            "warning flood => capture/view RC UI screenshot, pass "
            "--screenshot-reasoning-visible only if reasoning visible")
    if rc["reasoning"]:
        e2e_ratio = rc["e2e"] / rc["reasoning"]
        beta_ratio = (beta["e2e"] / beta["reasoning"]
                      if beta["reasoning"] else None)
        limit = max(40.0, 3 * beta_ratio) if beta_ratio is not None else 40.0
        if e2e_ratio > limit:
            blockers.append(
                f"RC_E2E_FLOOD: RC E2E_/reasoning={e2e_ratio:.1f} > limit "
                f"{limit:.1f} (beta="
                f"{beta_ratio if beta_ratio is None else round(beta_ratio, 1)}); "
                "Beta noise reduction not active on RC => "
                "DiagnosticLogChannelPolicy must be beta-derived; redeploy RC")
    surrender_per_1k = 1000 * rc["surrender"] / max(rc["lines"], 1)
    if surrender_per_1k > 20:
        blockers.append(
            f"RC_SURRENDER_SPAM: SurrenderPolicy {surrender_per_1k:.0f}/1k "
            f"lines > 20 ({rc['surrender']} lines) => same beta-derived "
            "noise-reduction fix; redeploy RC")
    return blockers


_STEP_CATALOG = {
    "acquire-lock": ("Check/acquire the local promotion lock; refuse other owners", True),
    "validate-config": ("Validate flags/env completeness and root distinctness", False),
    "fetch-beta-identity": ("Read Beta manifest, JAR hash, processes, guardian state", False),
    "validate-beta-manifest": ("Fail-closed Beta identity/version/hash validation", False),
    "fetch-rc-identity": ("Read RC manifest, JAR hash, processes", False),
    "validate-rc-manifest": ("Fail-closed RC identity/version/hash validation", False),
    "validate-evidence": ("Exact-match Beta evidence against the Beta manifest", False),
    "verify-evidence-files-remote": ("Verify evidence + screenshot files exist on laptop (PNG)", False),
    "promote-rc-preflight": ("promote-beta-to-release-candidate.ps1 -PreflightOnly; require PREFLIGHT_OK", False),
    "deploy-rc": ("promote-beta-to-release-candidate.ps1 full run (build + deploy RC)", True),
    "verify-rc-identity": ("RC manifest commit/version must equal Beta; hash verified", False),
    "stop-beta": ("Pause-first, guardian-aware stop of Beta (kill only if authorized)", True),
    "capture-observe-baseline": ("Baseline Power.log WON/terminal counts before RC launch", False),
    "launch-rc": ("Launch RC shortcut/command; verify process identity", True),
    "configure-rc-run": ("Apply mode/slot/strategy via RC control bridge if configured", True),
    "observe-rc-games": ("Poll until >=3 games and >=3 terminal markers, stable PID", False),
    "screenshot-rc": ("Capture app-window PNG via interactive capture task", True),
    "verify-rc-log-parity": ("Fail-closed RC log-parity gate: reasoning>0, "
                             "screenshotReasoningVisible, E2E/reasoning ratio, "
                             "SurrenderPolicy <=20/1k; missing RC log blocks", False),
    "git-precheck": ("Clean worktree; verified RC commit exists and is contained", False),
    "git-merge-to-main": ("Merge exact verified commit into main (abort on conflict)", True),
    "run-tests": ("Run configured test command in the worktree", True),
    "deploy-stable": ("build-and-deploy.ps1 to Stable runtime root", True),
    "verify-stable-identity": ("Stable manifest channel/version/commit verification", False),
    "push-main": ("git push main (only with --push)", True),
    "prune-branches": ("Delete only branches contained in main; keep canonical", True),
    "stop-rc": ("Pause-first, guardian-aware stop of RC (kill only if authorized)", True),
    "launch-beta": ("Launch Beta shortcut/command; verify process identity", True),
    "verify-beta-running": ("Beta process matching manifest is running", False),
    "restore-beta": ("Stop RC, relaunch Beta, verify Beta process identity", True),
    "report-rollback": ("Summarize rollback; git history untouched", False),
}


def plan_steps(command, skip_stable=False, skip_observe=False):
    """Ordered step plan for a subcommand: [{name, detail, mutating}]. Pure."""
    cmd = str(command or "").strip().lower().replace("_", "-")
    if cmd not in _COMMANDS:
        raise ValueError(f"unknown command {command!r}; expected one of {_COMMANDS}")
    beta_to_rc = [
        "acquire-lock", "validate-config", "fetch-beta-identity",
        "validate-beta-manifest", "validate-evidence",
        "verify-evidence-files-remote", "promote-rc-preflight", "deploy-rc",
        "verify-rc-identity", "stop-beta", "capture-observe-baseline",
        "launch-rc", "configure-rc-run", "observe-rc-games", "screenshot-rc",
        "verify-rc-log-parity",
    ]
    rc_to_stable = [
        "fetch-rc-identity", "validate-rc-manifest", "verify-rc-log-parity",
        "git-precheck",
        "git-merge-to-main", "run-tests", "deploy-stable",
        "verify-stable-identity", "push-main", "prune-branches",
    ]
    if cmd == "preflight":
        names = ["acquire-lock", "validate-config", "fetch-beta-identity",
                 "validate-beta-manifest", "validate-evidence",
                 "verify-evidence-files-remote", "promote-rc-preflight",
                 "verify-rc-log-parity"]
    elif cmd == "beta-to-rc":
        names = beta_to_rc + ["restore-beta"]
    elif cmd == "rc-to-stable":
        names = ["acquire-lock", "validate-config"] + rc_to_stable + ["restore-beta"]
    elif cmd == "full":
        # Parity already gated at the end of beta_to_rc, before any
        # Stable merge/deploy step; drop the rc_to_stable duplicate.
        stable = [n for n in rc_to_stable if n != "verify-rc-log-parity"]
        names = beta_to_rc + ([] if skip_stable else stable) + ["restore-beta"]
    else:  # rollback
        names = ["acquire-lock", "validate-config", "fetch-beta-identity",
                 "validate-beta-manifest", "stop-rc", "launch-beta",
                 "verify-beta-running", "report-rollback"]
    return [{"name": n, "detail": _STEP_CATALOG[n][0], "mutating": _STEP_CATALOG[n][1]}
            for n in names]


def prune_eligible(branches, contained, canonical):
    """Branches safe to prune: contained in main, not canonical/current. Pure.

    `branches` = all local branch names, `contained` = names merged into
    main, `canonical` = extra names to always keep (unioned with the
    built-in canonical set). Current-branch markers ("* name") and HEAD
    pointers are never eligible.
    """
    keep = set(DEFAULT_CANONICAL)
    for name in canonical or ():
        if name and str(name).strip():
            keep.add(str(name).strip())
    contained_set = {str(b).strip() for b in (contained or ()) if str(b).strip()}
    eligible = set()
    for raw in branches or ():
        name = str(raw).strip()
        if not name or name.startswith("*") or " -> " in name or name == "HEAD":
            continue
        if any(c.isspace() for c in name):
            continue
        if name in contained_set and name not in keep:
            eligible.add(name)
    return sorted(eligible)


# ------------------------------------------------------------------- quoting

def ps_quote(value):
    """Quote a value as a PowerShell single-quoted literal."""
    return "'" + str(value).replace("'", "''") + "'"


def encoded_pwsh_command(script, pwsh):
    """Remote command string: pwsh -EncodedCommand <base64 UTF-16LE>."""
    enc = base64.b64encode(script.encode("utf-16-le")).decode("ascii")
    return f"& {ps_quote(pwsh)} -NoProfile -NonInteractive -EncodedCommand {enc}"


def win_join(root, name):
    if not root:
        return name
    return str(root).rstrip("\\/") + "\\" + str(name).lstrip("\\/")


def parse_promote_json(stdout):
    """Parse the last PROMOTE_JSON:{...} line from remote output."""
    payload = None
    for line in (stdout or "").splitlines():
        line = line.strip()
        if line.startswith("PROMOTE_JSON:"):
            try:
                payload = json.loads(line[len("PROMOTE_JSON:"):])
            except json.JSONDecodeError:
                continue
    if payload is None:
        raise StepError("remote script emitted no PROMOTE_JSON line; "
                        f"output tail: {(stdout or '')[-500:]!r}")
    return payload


def as_list(value):
    if value is None:
        return []
    return value if isinstance(value, list) else [value]


# -------------------------------------------------------------------- runner

@dataclass
class CommandResult:
    argv: list
    returncode: int
    stdout: str = ""
    stderr: str = ""
    dry_run: bool = False


class DryRunRunner:
    """Records commands, executes nothing. Injectable runner interface:
    run(argv, timeout=None, label=None, powershell=None) -> CommandResult."""

    def __init__(self):
        self.commands = []

    def run(self, argv, timeout=None, label=None, powershell=None):
        self.commands.append({"label": label, "argv": list(argv),
                              "powershell": powershell, "dryRun": True,
                              "returncode": 0})
        return CommandResult(list(argv), 0, "", "", dry_run=True)


class SubprocessRunner:
    """Executes commands locally (the SSH wrapper is argv[0])."""

    def __init__(self):
        self.commands = []

    def run(self, argv, timeout=None, label=None, powershell=None):
        try:
            proc = subprocess.run(list(argv), capture_output=True, text=True,
                                  errors="replace", timeout=timeout)
            result = CommandResult(list(argv), proc.returncode,
                                   proc.stdout or "", proc.stderr or "")
        except subprocess.TimeoutExpired as exc:
            result = CommandResult(list(argv), 124, exc.stdout or "",
                                   f"timed out after {timeout}s")
        except OSError as exc:
            result = CommandResult(list(argv), 127, "", str(exc))
        self.commands.append({"label": label, "argv": list(argv),
                              "powershell": powershell, "dryRun": False,
                              "returncode": result.returncode})
        return result


# ------------------------------------------------------------------- options

@dataclass
class Options:
    execute: bool = False
    authorize_kill: bool = False
    authorize_kill_game: bool = False
    mode: str = "CASUAL"
    slot: int = 3
    strategy: str = None
    require_run_config: bool = False
    evidence_json: str = None
    evidence_remote_path: str = None
    no_evidence: bool = False
    user_override_evidence: str = None
    manifest_json: str = None
    rc_manifest_json: str = None
    worktree: str = None
    project_root: str = None
    promotion_worktree: str = None
    beta_root: str = None
    rc_root: str = None
    stable_root: str = None
    promote_script: str = None
    build_script: str = None
    shortcut_root: str = None
    beta_shortcut: str = "Hearthstone Script Beta.lnk"
    rc_shortcut: str = "Hearthstone Script RC.lnk"
    stable_shortcut: str = "Hearthstone Script Stable.lnk"
    stable_shortcut_name: str = None
    stable_channel_name: str = "stable"
    launch_beta_command: str = None
    launch_rc_command: str = None
    rc_branch: str = "release-candidate"
    main_branch: str = "main"
    canonical_branches: tuple = ()
    git_remote: str = "origin"
    git_command: str = "git"
    fetch: bool = True
    push: bool = False
    prune: bool = True
    prune_remote: bool = False
    test_command: str = None
    skip_tests: bool = False
    skip_stable: bool = False
    skip_observe: bool = False
    skip_screenshot: bool = False
    no_restore_beta: bool = False
    no_auto_rollback: bool = False
    allow_legacy_rc_upgrade: bool = False
    locks_dir: str = None
    lock_owner: str = None
    timeout_minutes: float = 60
    poll_seconds: float = 30
    launch_timeout_seconds: int = 120
    command_timeout_seconds: int = 1800
    report: str = None
    ssh: str = "ssh"
    pwsh: str = "pwsh.exe"
    power_log: str = None
    artifacts_dir: str = None
    capture_task: str = "HsDebugCapture"
    log_root: str = None
    beta_control_script: str = "beta-control.ps1"
    rc_control_script: str = None
    beta_app_log: str = None
    rc_app_log: str = None
    screenshot_reasoning_visible: bool = False
    expected_version: str = None
    expected_commit: str = None
    expected_branch: str = None

    @property
    def dry_run(self):
        return not self.execute

    def public_dict(self):
        out = {}
        for key, value in vars(self).items():
            out[key] = list(value) if isinstance(value, tuple) else value
        out["dryRun"] = self.dry_run
        return out


def _env(name):
    value = os.environ.get(name)
    return value if value else None


def resolve_options(ns):
    """Build Options from an argparse namespace; flags > env > defaults."""
    def pick(attr, env_name=None, default=None):
        value = getattr(ns, attr, None)
        if value is None and env_name:
            value = _env(env_name)
        return default if value is None else value

    worktree = pick("worktree", "HS_DEBUG_WORKTREE") or _env("HS_DEBUG_PROJECT_ROOT")
    beta_shortcut = pick("beta_shortcut", "HS_DEBUG_BETA_SHORTCUT",
                         "Hearthstone Script Beta.lnk")
    rc_shortcut = pick("rc_shortcut", "HS_DEBUG_RC_SHORTCUT",
                       "Hearthstone Script RC.lnk")
    stable_shortcut = pick("stable_shortcut", "HS_DEBUG_STABLE_SHORTCUT",
                           "Hearthstone Script Stable.lnk")
    stable_name = pick("stable_shortcut_name", "HS_DEBUG_STABLE_SHORTCUT_NAME")
    if not stable_name:
        stable_name = re.sub(r"\.lnk$", "", stable_shortcut, flags=re.I)
    canonical = getattr(ns, "canonical_branches", None)
    if canonical:
        canonical = tuple(b.strip() for b in str(canonical).split(",") if b.strip())
    else:
        canonical = ()
    evidence_json = pick("evidence_json", "HS_DEBUG_EVIDENCE_JSON")
    evidence_remote = pick("evidence_remote_path", "HS_DEBUG_EVIDENCE_REMOTE_PATH")
    if not evidence_remote:
        # Default assumption: the evidence path is valid on the laptop too
        # (shared/synced location); override with --evidence-remote-path.
        evidence_remote = evidence_json
    locks_dir = pick("locks_dir", "HS_DEBUG_LOCKS_DIR") or os.path.join(
        tempfile.gettempdir(), "hs-debug-promote-locks")
    lock_owner = pick("lock_owner", "HS_DEBUG_LOCK_OWNER") or (
        f"{getpass.getuser()}@{socket.gethostname()}")
    return Options(
        execute=bool(getattr(ns, "execute", False)),
        authorize_kill=bool(getattr(ns, "authorize_kill", False)),
        authorize_kill_game=bool(getattr(ns, "authorize_kill_game", False)),
        mode=(getattr(ns, "mode", None) or "CASUAL").upper(),
        slot=getattr(ns, "slot", None) if getattr(ns, "slot", None) is not None else 3,
        strategy=getattr(ns, "strategy", None),
        require_run_config=bool(getattr(ns, "require_run_config", False)),
        evidence_json=evidence_json,
        evidence_remote_path=evidence_remote,
        no_evidence=bool(getattr(ns, "no_evidence", False)),
        user_override_evidence=getattr(ns, "user_override_evidence", None),
        manifest_json=getattr(ns, "manifest_json", None),
        rc_manifest_json=getattr(ns, "rc_manifest_json", None),
        worktree=worktree,
        project_root=pick("project_root", "HS_DEBUG_PROJECT_ROOT") or worktree,
        promotion_worktree=(pick("promotion_worktree", "HS_DEBUG_PROMOTION_WORKTREE")
                            or worktree),
        beta_root=pick("beta_root", "HS_DEBUG_BETA_ROOT"),
        rc_root=pick("rc_root", "HS_DEBUG_RC_ROOT"),
        stable_root=pick("stable_root", "HS_DEBUG_STABLE_ROOT"),
        promote_script=(pick("promote_script", "HS_DEBUG_PROMOTE_PS1")
                        or win_join(worktree, "promote-beta-to-release-candidate.ps1")),
        build_script=(pick("build_script", "HS_DEBUG_BUILD_SCRIPT")
                      or win_join(worktree, "build-and-deploy.ps1")),
        shortcut_root=pick("shortcut_root", "HS_DEBUG_SHORTCUT_ROOT"),
        beta_shortcut=beta_shortcut,
        rc_shortcut=rc_shortcut,
        stable_shortcut=stable_shortcut,
        stable_shortcut_name=stable_name,
        stable_channel_name=pick("stable_channel_name", None, "stable"),
        launch_beta_command=getattr(ns, "launch_beta_command", None),
        launch_rc_command=getattr(ns, "launch_rc_command", None),
        rc_branch=pick("rc_branch", "HS_DEBUG_RC_BRANCH", "release-candidate"),
        main_branch=pick("main_branch", None, "main"),
        canonical_branches=canonical,
        git_remote=pick("git_remote", None, "origin"),
        git_command=pick("git_command", "HS_DEBUG_GIT", "git"),
        fetch=not bool(getattr(ns, "no_fetch", False)),
        push=bool(getattr(ns, "push", False)),
        prune=not bool(getattr(ns, "no_prune", False)),
        prune_remote=bool(getattr(ns, "prune_remote", False)),
        test_command=pick("test_command", "HS_DEBUG_TEST_COMMAND"),
        skip_tests=bool(getattr(ns, "skip_tests", False)),
        skip_stable=bool(getattr(ns, "skip_stable", False)),
        skip_observe=bool(getattr(ns, "skip_observe", False)),
        skip_screenshot=bool(getattr(ns, "skip_screenshot", False)),
        no_restore_beta=bool(getattr(ns, "no_restore_beta", False)),
        no_auto_rollback=bool(getattr(ns, "no_auto_rollback", False)),
        allow_legacy_rc_upgrade=bool(getattr(ns, "allow_legacy_rc_upgrade", False)),
        locks_dir=locks_dir,
        lock_owner=lock_owner,
        timeout_minutes=(getattr(ns, "timeout_minutes", None)
                         if getattr(ns, "timeout_minutes", None) is not None else 60),
        poll_seconds=(getattr(ns, "poll_seconds", None)
                      if getattr(ns, "poll_seconds", None) is not None else 30),
        launch_timeout_seconds=(getattr(ns, "launch_timeout_seconds", None)
                                if getattr(ns, "launch_timeout_seconds", None) is not None
                                else 120),
        command_timeout_seconds=(getattr(ns, "command_timeout_seconds", None)
                                 if getattr(ns, "command_timeout_seconds", None) is not None
                                 else 1800),
        report=getattr(ns, "report", None),
        ssh=os.path.expanduser(pick("ssh", "HS_DEBUG_SSH", "ssh")),
        pwsh=pick("pwsh", "HS_DEBUG_PWSH", "pwsh.exe"),
        power_log=pick("power_log", "HS_DEBUG_POWER_LOG"),
        artifacts_dir=pick("artifacts_dir", "HS_DEBUG_ARTIFACTS_DIR"),
        capture_task=pick("capture_task", None, "HsDebugCapture"),
        log_root=pick("log_root", "HS_DEBUG_LOG_ROOT"),
        beta_control_script=pick("beta_control_script", None, "beta-control.ps1"),
        rc_control_script=pick("rc_control_script", "HS_DEBUG_RC_CONTROL_SCRIPT", "beta-control.ps1"),
        beta_app_log=pick("beta_app_log", "HS_DEBUG_BETA_APP_LOG"),
        rc_app_log=pick("rc_app_log", "HS_DEBUG_RC_APP_LOG"),
        screenshot_reasoning_visible=bool(
            getattr(ns, "screenshot_reasoning_visible", False)
            or str(_env("HS_DEBUG_SCREENSHOT_REASONING_VISIBLE") or "")
            .strip().lower() in ("1", "true", "yes")),
        expected_version=getattr(ns, "expected_version", None),
        expected_commit=getattr(ns, "expected_commit", None),
        expected_branch=getattr(ns, "expected_branch", None),
    )


def config_missing(command, opts):
    """List of missing/invalid configuration for `command`. Pure."""
    missing = []
    cmd = command
    needs_beta = cmd in ("preflight", "beta-to-rc", "full", "rollback")
    needs_rc = cmd in ("beta-to-rc", "rc-to-stable", "full", "rollback")
    needs_stable = cmd == "rc-to-stable" or (cmd == "full" and not opts.skip_stable)
    needs_worktree = cmd in ("preflight", "beta-to-rc", "rc-to-stable", "full")
    if needs_beta and not opts.beta_root:
        missing.append("--beta-root / HS_DEBUG_BETA_ROOT")
    if needs_rc and not opts.rc_root:
        missing.append("--rc-root / HS_DEBUG_RC_ROOT")
    if needs_stable and not opts.stable_root:
        missing.append("--stable-root / HS_DEBUG_STABLE_ROOT")
    if needs_worktree and not opts.worktree:
        missing.append("--worktree / HS_DEBUG_WORKTREE")
    if cmd in ("preflight", "beta-to-rc", "rc-to-stable", "full") \
            and not opts.rc_app_log:
        missing.append("--rc-app-log / HS_DEBUG_RC_APP_LOG (log-parity "
                       "gate: missing RC log blocks PASS/deploy)")
    if cmd in ("preflight", "beta-to-rc", "full") and not opts.no_evidence:
        if not opts.evidence_json and not opts.evidence_remote_path:
            missing.append("--evidence-json (or --evidence-remote-path, or --no-evidence)")
    if getattr(opts, "user_override_evidence", None) is not None:
        if not str(opts.user_override_evidence).strip():
            missing.append("--user-override-evidence requires a non-empty "
                           "reason (explicit user authorization)")
        if opts.no_evidence:
            missing.append("--user-override-evidence cannot combine with "
                           "--no-evidence (override still requires evidence)")
        if cmd not in ("preflight", "beta-to-rc", "full"):
            missing.append("--user-override-evidence only applies to "
                           "preflight/beta-to-rc/full evidence validation")
    launch_rc = bool(opts.launch_rc_command or opts.shortcut_root)
    launch_beta = bool(opts.launch_beta_command or opts.shortcut_root)
    if cmd in ("beta-to-rc", "full") and not launch_rc:
        missing.append("--shortcut-root / HS_DEBUG_SHORTCUT_ROOT or --launch-rc-command")
    if cmd in ("beta-to-rc", "full", "rollback") and not launch_beta:
        missing.append("--shortcut-root / HS_DEBUG_SHORTCUT_ROOT or --launch-beta-command")
    if cmd == "rc-to-stable" and not opts.no_restore_beta and not launch_beta:
        missing.append("--shortcut-root / HS_DEBUG_SHORTCUT_ROOT or "
                       "--launch-beta-command (or --no-restore-beta)")
    if cmd in ("beta-to-rc", "full") and not opts.skip_observe:
        if not opts.power_log:
            missing.append("--power-log / HS_DEBUG_POWER_LOG (or --skip-observe)")
        if not opts.skip_screenshot and not opts.artifacts_dir:
            missing.append("--artifacts-dir / HS_DEBUG_ARTIFACTS_DIR (or --skip-screenshot)")
    if needs_stable and not opts.skip_tests and not opts.test_command:
        missing.append("--test-command / HS_DEBUG_TEST_COMMAND (or --skip-tests)")
    roots = {}
    for label, root in (("beta", opts.beta_root), ("rc", opts.rc_root),
                        ("stable", opts.stable_root)):
        if root:
            key = str(root).replace("/", "\\").rstrip("\\").lower()
            if key in roots:
                missing.append(f"{label} root equals {roots[key]} root: {root}")
            roots[key] = label
    if not re.fullmatch(r"[A-Z0-9_]+", opts.mode or ""):
        missing.append(f"--mode invalid: {opts.mode!r}")
    if not _is_int(opts.slot) or not (1 <= opts.slot <= 30):
        missing.append(f"--slot invalid (1..30): {opts.slot!r}")
    if not (isinstance(opts.timeout_minutes, (int, float))
            and opts.timeout_minutes > 0):
        missing.append(f"--timeout-minutes must be > 0: {opts.timeout_minutes!r}")
    if not (isinstance(opts.poll_seconds, (int, float)) and opts.poll_seconds > 0):
        missing.append(f"--poll-seconds must be > 0: {opts.poll_seconds!r}")
    if opts.expected_commit and not re.fullmatch(
            r"[0-9a-fA-F]{40}", opts.expected_commit):
        missing.append("--expected-commit is not a 40-hex commit")
    if opts.expected_version and parse_version(opts.expected_version) is None:
        missing.append(f"--expected-version unparseable: {opts.expected_version!r}")
    if not opts.ssh:
        missing.append("--ssh / HS_DEBUG_SSH")
    if not opts.lock_owner:
        missing.append("--lock-owner")
    return missing


# ---------------------------------------------------------------------- lock

def _lock_path(opts):
    return os.path.join(opts.locks_dir, "promote.lock.json")


def _read_lock(opts):
    path = _lock_path(opts)
    if not os.path.exists(path):
        return None
    try:
        with open(path, encoding="utf-8") as fh:
            data = json.load(fh)
    except (OSError, json.JSONDecodeError) as exc:
        raise BlockedError(f"lock file unreadable/corrupt, refusing: {path}: {exc}")
    if not isinstance(data, dict) or not data.get("owner"):
        raise BlockedError(f"lock file malformed, refusing: {path}")
    return data


def acquire_lock(opts, command):
    """Dry-run: check only. Execute: create/reclaim same-owner lock.
    Returns (token_or_None, detail). Raises BlockedError on other owner."""
    existing = _read_lock(opts)
    if existing and existing.get("owner") != opts.lock_owner:
        raise BlockedError(
            f"promotion lock held by {existing.get('owner')!r} "
            f"(command={existing.get('command')!r}, since={existing.get('createdAt')!r}); "
            f"refusing for owner {opts.lock_owner!r}")
    if opts.dry_run:
        note = "same-owner lock present; would reclaim" if existing else "lock free"
        return None, f"dry-run: {note} at {_lock_path(opts)} (owner {opts.lock_owner})"
    os.makedirs(opts.locks_dir, exist_ok=True)
    token = uuid.uuid4().hex
    payload = {"owner": opts.lock_owner, "token": token, "command": command,
               "pid": os.getpid(),
               "createdAt": datetime.datetime.now(datetime.timezone.utc).isoformat()}
    with open(_lock_path(opts), "w", encoding="utf-8") as fh:
        json.dump(payload, fh, indent=2)
        fh.write("\n")
    note = "reclaimed same-owner lock" if existing else "acquired lock"
    return token, f"{note} {_lock_path(opts)} owner={opts.lock_owner}"


def release_lock(opts, token):
    if not token:
        return False
    try:
        existing = _read_lock(opts)
    except BlockedError:
        return False
    if existing and existing.get("token") == token:
        try:
            os.remove(_lock_path(opts))
            return True
        except OSError:
            return False
    return False


# ------------------------------------------------------- remote PS templates
# Placeholders __NAME_Q__ are replaced with ps_quote(...) literals,
# __NAME__ with raw validated values (ints / pre-quoted parameter strings).
# Every script emits one PROMOTE_JSON:{...} line; exit 0 ok, 3 blocked, 2 fail.

_PS_PRELUDE = r"""
$ErrorActionPreference = 'Stop'
function Emit($o) { Write-Output ('PROMOTE_JSON:' + ($o | ConvertTo-Json -Compress -Depth 10)) }
function ProcInfo($p) { @{ name = $p.Name; pid = [int]$p.ProcessId;
  sessionId = [int]$p.SessionId; executablePath = $p.ExecutablePath;
  commandLine = $p.CommandLine } }
function MatchingProcs($root, $jar) {
  @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue | Where-Object {
    $_.Name -in @('javaw.exe','java.exe') -and $_.CommandLine -and (
      ($jar -and $_.CommandLine.IndexOf($jar, [StringComparison]::OrdinalIgnoreCase) -ge 0) -or
      ($root -and $_.CommandLine.IndexOf($root, [StringComparison]::OrdinalIgnoreCase) -ge 0))
  } | ForEach-Object { ProcInfo $_ }) }
function GuardianProcs($root) {
  @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue | Where-Object {
    $_.CommandLine -and
    $_.CommandLine.IndexOf('guardian', [StringComparison]::OrdinalIgnoreCase) -ge 0 -and
    (-not $root -or $_.CommandLine.IndexOf($root, [StringComparison]::OrdinalIgnoreCase) -ge 0)
  } | ForEach-Object { ProcInfo $_ }) }
"""

MANIFEST_PS = _PS_PRELUDE + r"""
$root = __ROOT_Q__; $logRoot = __LOG_ROOT_Q__
try {
  $manifestPath = Join-Path $root 'deployment-manifest.json'
  if (-not (Test-Path -LiteralPath $manifestPath)) {
    Emit @{ ok = $false; blocked = $true; error = "manifest not found: $manifestPath" }; exit 3 }
  $m = Get-Content -LiteralPath $manifestPath -Raw | ConvertFrom-Json
  $jarPath = Join-Path $root ([string]$m.appJar)
  $jarExists = Test-Path -LiteralPath $jarPath
  $jarHash = $null
  if ($jarExists) { $jarHash = (Get-FileHash -LiteralPath $jarPath -Algorithm SHA256).Hash.ToLower() }
  $guardian = $null
  if ($logRoot) {
    $g = Join-Path $logRoot 'guardian-state.json'
    if (Test-Path -LiteralPath $g) {
      $guardian = (Get-Content -LiteralPath $g -Raw)
      if ($guardian.Length -gt 2000) { $guardian = $guardian.Substring(0, 2000) } } }
  $java = @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -in @('javaw.exe','java.exe') } |
    ForEach-Object { ProcInfo $_ })
  $game = @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -eq 'Hearthstone.exe' } |
    ForEach-Object { ProcInfo $_ })
  Emit @{ ok = $true; manifest = $m; jarPath = $jarPath; jarExists = [bool]$jarExists;
    jarSha256Actual = $jarHash; matchingProcesses = @(MatchingProcs $root ([string]$m.appJar));
    javaProcesses = $java; gameProcesses = $game; guardianStateRaw = $guardian }
} catch { Emit @{ ok = $false; blocked = $false; error = $_.Exception.Message }; exit 2 }
"""

EVIDENCE_FILES_PS = _PS_PRELUDE + r"""
$evidencePath = __EVIDENCE_Q__; $shotPath = __SCREENSHOT_Q__
try {
  $evExists = [bool]($evidencePath -and (Test-Path -LiteralPath $evidencePath))
  $shotExists = [bool]($shotPath -and (Test-Path -LiteralPath $shotPath))
  $shotSize = 0; $shotPng = $false
  if ($shotExists) {
    $bytes = [IO.File]::ReadAllBytes($shotPath); $shotSize = $bytes.Length
    $shotPng = $bytes.Length -ge 8 -and $bytes[0] -eq 0x89 -and $bytes[1] -eq 0x50 -and
      $bytes[2] -eq 0x4E -and $bytes[3] -eq 0x47 }
  $ok = $evExists -and $shotExists -and $shotPng -and $shotSize -gt 0
  Emit @{ ok = [bool]$ok; blocked = [bool](-not $ok); evidenceExists = $evExists;
    screenshotExists = $shotExists; screenshotSize = $shotSize; screenshotPng = [bool]$shotPng;
    error = $(if ($ok) { $null } else { 'evidence/screenshot file check failed on laptop' }) }
  if (-not $ok) { exit 3 }
} catch { Emit @{ ok = $false; blocked = $false; error = $_.Exception.Message }; exit 2 }
"""

FETCH_FILE_PS = _PS_PRELUDE + r"""
$path = __PATH_Q__
try {
  if (-not (Test-Path -LiteralPath $path)) {
    Emit @{ ok = $false; blocked = $true; error = "file not found: $path" }; exit 3 }
  Emit @{ ok = $true; content = (Get-Content -LiteralPath $path -Raw) }
} catch { Emit @{ ok = $false; blocked = $false; error = $_.Exception.Message }; exit 2 }
"""

STOP_PS = _PS_PRELUDE + r"""
$root = __ROOT_Q__; $jar = __JAR_Q__; $deploymentId = __DEPLOYMENT_Q__
$control = __CONTROL_Q__; $authorizeKill = __AUTHORIZE_KILL__
$authorizeKillGame = __AUTHORIZE_KILL_GAME__; $label = __LABEL_Q__
try {
  $procs = @(MatchingProcs $root $jar); $guardians = @(GuardianProcs $root)
  $paused = $false; $pauseError = $null
  if ($procs.Count -gt 0 -and $control -and (Test-Path -LiteralPath $control)) {
    try {
      & $control -Operation Pause -ProcessId $procs[0].pid `
        -DeploymentId $deploymentId -RuntimeRoot $root | Out-Null
      $paused = $true; Start-Sleep -Seconds 5; $procs = @(MatchingProcs $root $jar)
    } catch { $pauseError = $_.Exception.Message } }
  if ($procs.Count -eq 0 -and $guardians.Count -eq 0) {
    Emit @{ ok = $true; alreadyStopped = $true; paused = $paused; pauseError = $pauseError;
      killedPids = @(); guardianPids = @(); remainingPids = @() }; exit 0 }
  if (-not $authorizeKill) {
    Emit @{ ok = $false; blocked = $true; paused = $paused; pauseError = $pauseError;
      remainingPids = @($procs | ForEach-Object { $_.pid });
      guardianPids = @($guardians | ForEach-Object { $_.pid });
      error = "$label still running after pause-first attempt (guardian may restart it); kill requires --authorize-kill" }
    exit 3 }
  $guardianPids = @($guardians | ForEach-Object { $_.pid })
  foreach ($g in $guardians) { Stop-Process -Id $g.pid -Force -ErrorAction SilentlyContinue }
  if ($guardians.Count -gt 0) { Start-Sleep -Seconds 2 }
  $killed = @($procs | ForEach-Object { $_.pid })
  foreach ($p in $procs) { Stop-Process -Id $p.pid -Force -ErrorAction SilentlyContinue }
  $gameKilled = @()
  if ($authorizeKillGame) {
    $game = @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue |
      Where-Object { $_.Name -eq 'Hearthstone.exe' })
    $gameKilled = @($game | ForEach-Object { [int]$_.ProcessId })
    foreach ($g in $game) { Stop-Process -Id $g.ProcessId -Force -ErrorAction SilentlyContinue } }
  Start-Sleep -Seconds 3
  $remaining = @(MatchingProcs $root $jar)
  if ($remaining.Count -gt 0) {
    Emit @{ ok = $false; blocked = $false; paused = $paused; pauseError = $pauseError;
      killedPids = $killed; guardianPids = $guardianPids;
      remainingPids = @($remaining | ForEach-Object { $_.pid });
      error = "$label processes remain after authorized kill" }; exit 2 }
  Emit @{ ok = $true; alreadyStopped = $false; paused = $paused; pauseError = $pauseError;
    killedPids = $killed; guardianPids = $guardianPids; gameKilledPids = $gameKilled;
    remainingPids = @() }
} catch { Emit @{ ok = $false; blocked = $false; error = $_.Exception.Message }; exit 2 }
"""

LAUNCH_PS = _PS_PRELUDE + r"""
$root = __ROOT_Q__; $jar = __JAR_Q__; $shortcut = __SHORTCUT_Q__
$launchCommand = __LAUNCH_COMMAND_Q__; $timeoutSec = __TIMEOUT_SEC__
$label = __LABEL_Q__
try {
  $existing = @(MatchingProcs $root $jar)
  if ($existing.Count -gt 0) {
    Emit @{ ok = $true; alreadyRunning = $true;
      pids = @($existing | ForEach-Object { $_.pid }) }; exit 0 }
  if ($shortcut) {
    if (-not (Test-Path -LiteralPath $shortcut)) {
      Emit @{ ok = $false; blocked = $true; error = "shortcut not found: $shortcut" }; exit 3 }
    Start-Process -FilePath $shortcut -WorkingDirectory $root
  } elseif ($launchCommand) { Invoke-Expression $launchCommand }
  else { Emit @{ ok = $false; blocked = $true; error = "no shortcut or launch command for $label" }; exit 3 }
  $deadline = (Get-Date).AddSeconds($timeoutSec)
  while ((Get-Date) -lt $deadline) {
    Start-Sleep -Seconds 2
    $procs = @(MatchingProcs $root $jar)
    if ($procs.Count -gt 0) {
      Emit @{ ok = $true; alreadyRunning = $false;
        pids = @($procs | ForEach-Object { $_.pid }) }; exit 0 } }
  Emit @{ ok = $false; blocked = $false;
    error = "$label process matching $jar did not appear within ${timeoutSec}s" }; exit 2
} catch { Emit @{ ok = $false; blocked = $false; error = $_.Exception.Message }; exit 2 }
"""

CONTROL_PS = _PS_PRELUDE + r"""
$root = __ROOT_Q__; $jar = __JAR_Q__; $control = __CONTROL_Q__
$strategy = __STRATEGY_Q__; $mode = __MODE_Q__; $slot = __SLOT__
try {
  if (-not (Test-Path -LiteralPath $control)) {
    Emit @{ ok = $false; blocked = $true; error = "control bridge not found: $control" }; exit 3 }
  $m = Get-Content -LiteralPath (Join-Path $root 'deployment-manifest.json') -Raw | ConvertFrom-Json
  $procs = @(MatchingProcs $root $jar)
  if ($procs.Count -eq 0) {
    Emit @{ ok = $false; blocked = $true; error = 'no matching script process for control bridge' }; exit 3 }
  $pid0 = $procs[0].pid
  function GetState {
    $out = & $control -Operation GetState -ProcessId $pid0 `
      -DeploymentId $m.deploymentId -RuntimeRoot $root
    foreach ($line in @($out)) {
      $t = ([string]$line).Trim()
      if ($t.StartsWith('{')) { return ($t | ConvertFrom-Json) } }
    throw 'control bridge GetState emitted no JSON' }
  $state = GetState; $selected = $false
  if ($strategy) {
    & $control -Operation Select -StrategyId $strategy -RunMode $mode -DeckSlot $slot `
      -ExpectedStateToken $state.stateToken -ProcessId $pid0 `
      -DeploymentId $m.deploymentId -RuntimeRoot $root | Out-Null
    $selected = $true; $state = GetState }
  & $control -Operation Start -ExpectedStateToken $state.stateToken -ProcessId $pid0 `
    -DeploymentId $m.deploymentId -RuntimeRoot $root | Out-Null
  Emit @{ ok = $true; selected = $selected; mode = $mode; slot = $slot; strategy = $strategy }
} catch { Emit @{ ok = $false; blocked = $false; error = $_.Exception.Message }; exit 2 }
"""

OBSERVE_PS = _PS_PRELUDE + r"""
$powerLog = __POWER_LOG_Q__; $root = __ROOT_Q__; $jar = __JAR_Q__
try {
  if (-not (Test-Path -LiteralPath $powerLog)) {
    Emit @{ ok = $false; blocked = $true; error = "Power.log not found: $powerLog" }; exit 3 }
  $text = Get-Content -LiteralPath $powerLog -Raw
  if ($null -eq $text) { $text = '' }
  $won = ([regex]::Matches($text, 'PLAYSTATE=WON\b')).Count
  $terminal = ([regex]::Matches($text, 'PLAYSTATE=(WON|LOST|CONCEDED|TIED)\b')).Count
  $procs = @(MatchingProcs $root $jar)
  Emit @{ ok = $true; wonTotal = $won; terminalTotal = $terminal;
    pids = @($procs | ForEach-Object { $_.pid }) }
} catch { Emit @{ ok = $false; blocked = $false; error = $_.Exception.Message }; exit 2 }
"""

CAPTURE_PS = _PS_PRELUDE + r"""
$requestPath = __REQUEST_Q__; $resultPath = __RESULT_Q__
$outPng = __OUT_PNG_Q__; $task = __TASK_Q__
try {
  Remove-Item -LiteralPath $resultPath -ErrorAction SilentlyContinue
  $outPng | Set-Content -LiteralPath $requestPath
  Start-ScheduledTask -TaskName $task
  for ($i = 0; $i -lt 30; $i++) {
    Start-Sleep -Seconds 1
    if (Test-Path -LiteralPath $resultPath) { break } }
  if (-not (Test-Path -LiteralPath $outPng)) {
    Emit @{ ok = $false; blocked = $true;
      error = "capture task $task produced no PNG at $outPng" }; exit 3 }
  $bytes = [IO.File]::ReadAllBytes($outPng)
  $png = $bytes.Length -ge 8 -and $bytes[0] -eq 0x89 -and $bytes[1] -eq 0x50 -and
    $bytes[2] -eq 0x4E -and $bytes[3] -eq 0x47
  Emit @{ ok = [bool]($png -and $bytes.Length -gt 0); blocked = [bool](-not $png);
    screenshotPath = $outPng; screenshotSize = $bytes.Length; screenshotPng = [bool]$png;
    error = $(if ($png) { $null } else { 'captured file is not a PNG' }) }
  if (-not $png) { exit 3 }
} catch { Emit @{ ok = $false; blocked = $false; error = $_.Exception.Message }; exit 2 }
"""

LOG_PARITY_PS = _PS_PRELUDE + r"""
$betaPath = __BETA_LOG_Q__; $rcPath = __RC_LOG_Q__
function MarkerCounts($path) {
  if (-not $path) { return @{ exists = $false; supplied = $false } }
  if (-not (Test-Path -LiteralPath $path)) {
    return @{ exists = $false; supplied = $true } }
  $text = Get-Content -LiteralPath $path -Raw
  if ($null -eq $text) { $text = '' }
  function CountOf($needle) {
    ([regex]::Matches($text, [regex]::Escape($needle))).Count }
  @{ exists = $true; supplied = $true;
     lines = [int]((CountOf "`n") + $(if ($text.Length -gt 0) { 1 } else { 0 }));
     reasoning = [int](CountOf 'MCTS_DECISION_EXPLANATION');
     e2e = [int](CountOf 'E2E_');
     surrender = [int](CountOf 'SurrenderPolicy');
     warn = [int](CountOf ' WARN ') } }
try {
  $beta = MarkerCounts $betaPath; $rc = MarkerCounts $rcPath
  if (-not $rc.exists) {
    Emit @{ ok = $false; blocked = $true; beta = $beta; rc = $rc;
      error = "LOG_PARITY_LOG_MISSING: RC app log not found on laptop: $rcPath" }
    exit 3 }
  if ($betaPath -and -not $beta.exists) {
    Emit @{ ok = $false; blocked = $true; beta = $beta; rc = $rc;
      error = "LOG_PARITY_BETA_LOG_MISSING: Beta app log not found on laptop: $betaPath" }
    exit 3 }
  Emit @{ ok = $true; beta = $beta; rc = $rc }
} catch { Emit @{ ok = $false; blocked = $false; error = $_.Exception.Message }; exit 2 }
"""

INVOKE_PS = _PS_PRELUDE + r"""
$scriptPath = __SCRIPT_Q__
try {
  if (-not (Test-Path -LiteralPath $scriptPath)) {
    Emit @{ ok = $false; blocked = $true; error = "script not found: $scriptPath" }; exit 3 }
  & __PWSH_Q__ -NoProfile -NonInteractive -File $scriptPath __PARAMS__
  $code = $LASTEXITCODE; if ($null -eq $code) { $code = 0 }
  Emit @{ ok = [bool]($code -eq 0); blocked = $false; exitCode = [int]$code }
  exit $code
} catch { Emit @{ ok = $false; blocked = $false; error = $_.Exception.Message }; exit 2 }
"""

TEST_PS = _PS_PRELUDE + r"""
try {
  Set-Location -LiteralPath __WORKTREE_Q__
  Invoke-Expression __TEST_COMMAND_Q__
  $code = $LASTEXITCODE; if ($null -eq $code) { $code = 0 }
  Emit @{ ok = [bool]($code -eq 0); blocked = $false; exitCode = [int]$code }
  exit $code
} catch { Emit @{ ok = $false; blocked = $false; error = $_.Exception.Message }; exit 2 }
"""

_GIT_PRELUDE = _PS_PRELUDE + r"""
$git = __GIT_Q__; $wt = __WORKTREE_Q__
function GitOut($gitArgs) {
  $out = & $git -C $wt @gitArgs 2>&1
  @{ code = [int]$LASTEXITCODE; text = (($out | Out-String).Trim()) } }
"""

GIT_PRECHECK_PS = _GIT_PRELUDE + r"""
$commit = __COMMIT_Q__; $remote = __REMOTE_Q__; $doFetch = __FETCH__
try {
  if ($doFetch) {
    $f = GitOut @('fetch', $remote)
    if ($f.code -ne 0) {
      Emit @{ ok = $false; blocked = $true; error = "git fetch $remote failed: $($f.text)" }; exit 3 } }
  $status = GitOut @('status', '--porcelain')
  $branch = GitOut @('branch', '--show-current')
  $head = GitOut @('rev-parse', 'HEAD')
  $exists = GitOut @('cat-file', '-e', "$commit`^{commit}")
  $contains = GitOut @('branch', '--contains', $commit, '--format=%(refname:short)')
  $ancestor = GitOut @('merge-base', '--is-ancestor', $commit, 'HEAD')
  Emit @{ ok = $true; dirty = [bool]($status.text.Length -gt 0);
    statusPorcelain = $status.text; currentBranch = $branch.text; head = $head.text;
    commitExists = [bool]($exists.code -eq 0);
    containedIn = @($contains.text -split "`n" | Where-Object { $_.Trim() } |
      ForEach-Object { $_.Trim() });
    alreadyAncestorOfHead = [bool]($ancestor.code -eq 0) }
} catch { Emit @{ ok = $false; blocked = $false; error = $_.Exception.Message }; exit 2 }
"""

GIT_MERGE_PS = _GIT_PRELUDE + r"""
$commit = __COMMIT_Q__; $main = __MAIN_Q__; $remote = __REMOTE_Q__
$doFetch = __FETCH__; $message = __MESSAGE_Q__
try {
  $co = GitOut @('checkout', $main)
  if ($co.code -ne 0) {
    Emit @{ ok = $false; blocked = $true; error = "git checkout $main failed: $($co.text)" }; exit 3 }
  if ($doFetch) {
    $pull = GitOut @('pull', '--ff-only', $remote, $main)
    if ($pull.code -ne 0) {
      Emit @{ ok = $false; blocked = $true;
        error = "git pull --ff-only $remote $main failed: $($pull.text)" }; exit 3 } }
  $ancestor = GitOut @('merge-base', '--is-ancestor', $commit, 'HEAD')
  if ($ancestor.code -eq 0) {
    $head = GitOut @('rev-parse', 'HEAD')
    Emit @{ ok = $true; alreadyMerged = $true; head = $head.text }; exit 0 }
  if ($ancestor.code -ne 1) {
    Emit @{ ok = $false; blocked = $false;
      error = "git merge-base failed: $($ancestor.text)" }; exit 2 }
  $merge = GitOut @('merge', '--no-ff', $commit, '-m', $message)
  if ($merge.code -ne 0) {
    $abort = GitOut @('merge', '--abort')
    Emit @{ ok = $false; blocked = $false; mergeAborted = [bool]($abort.code -eq 0);
      error = "git merge $commit failed (aborted): $($merge.text)" }; exit 2 }
  $head = GitOut @('rev-parse', 'HEAD')
  $status = GitOut @('status', '--porcelain')
  Emit @{ ok = $true; alreadyMerged = $false; head = $head.text;
    dirtyAfterMerge = [bool]($status.text.Length -gt 0) }
} catch { Emit @{ ok = $false; blocked = $false; error = $_.Exception.Message }; exit 2 }
"""

GIT_PUSH_PS = _GIT_PRELUDE + r"""
try {
  $push = GitOut @('push', __REMOTE_Q__, __MAIN_Q__)
  Emit @{ ok = [bool]($push.code -eq 0); blocked = [bool]($push.code -ne 0);
    output = $push.text;
    error = $(if ($push.code -eq 0) { $null } else { "git push failed: $($push.text)" }) }
  if ($push.code -ne 0) { exit 3 }
} catch { Emit @{ ok = $false; blocked = $false; error = $_.Exception.Message }; exit 2 }
"""

GIT_BRANCHES_PS = _GIT_PRELUDE + r"""
try {
  $all = GitOut @('branch', '--format=%(refname:short)')
  $merged = GitOut @('branch', '--merged', __MAIN_Q__, '--format=%(refname:short)')
  $current = GitOut @('branch', '--show-current')
  if ($all.code -ne 0 -or $merged.code -ne 0) {
    Emit @{ ok = $false; blocked = $false;
      error = "git branch listing failed: $($all.text) $($merged.text)" }; exit 2 }
  Emit @{ ok = $true;
    branches = @($all.text -split "`n" | Where-Object { $_.Trim() } | ForEach-Object { $_.Trim() });
    mergedIntoMain = @($merged.text -split "`n" | Where-Object { $_.Trim() } |
      ForEach-Object { $_.Trim() });
    currentBranch = $current.text }
} catch { Emit @{ ok = $false; blocked = $false; error = $_.Exception.Message }; exit 2 }
"""

GIT_DELETE_PS = _GIT_PRELUDE + r"""
$branches = @(__BRANCHES__); $remote = __REMOTE_Q__; $pruneRemote = __PRUNE_REMOTE__
try {
  $deleted = @(); $failed = @()
  foreach ($b in $branches) {
    $del = GitOut @('branch', '-d', $b)
    if ($del.code -eq 0) {
      $deleted += $b
      if ($pruneRemote) {
        $rd = GitOut @('push', $remote, '--delete', $b)
        if ($rd.code -ne 0) { $failed += "$b (remote delete: $($rd.text))" } }
    } else { $failed += "$b ($($del.text))" } }
  Emit @{ ok = [bool]($failed.Count -eq 0); blocked = $false;
    deleted = $deleted; failed = $failed;
    error = $(if ($failed.Count -eq 0) { $null } else { "branch prune failures: $($failed -join '; ')" }) }
  if ($failed.Count -gt 0) { exit 2 }
} catch { Emit @{ ok = $false; blocked = $false; error = $_.Exception.Message }; exit 2 }
"""


# ------------------------------------------------------------------ promoter

_STATIC_GAPS = [
    "Local lock only; no laptop-side coordinator lock is taken.",
    "RC mode/slot/strategy via beta-control.ps1 in RC root by default "
    "(verified present 2026-12-18); override --rc-control-script if moved.",
    "Shortcut name defaults are a per-host convention; launch verifies "
    "process identity against the manifest and fails closed.",
    "Screenshot proves a valid PNG from the capture task, not window identity.",
    "build-and-deploy -Channel for Stable assumed from --stable-channel-name.",
    "Promote/build script paths default to the worktree root; override if moved.",
]


def _placeholder_manifest(channel):
    return {"releaseChannel": channel, "sourceBranch": f"<{channel}-source-branch>",
            "sourceCommit": f"<{channel}-source-commit>",
            "appJar": f"<{channel}-app.jar>", "appJarSha256": f"<{channel}-sha256>",
            "deploymentId": f"<{channel}-deployment-id>"}


class Promoter:
    def __init__(self, command, opts, runner, sleeper=time.sleep):
        self.command = command
        self.opts = opts
        self.runner = runner
        self.sleeper = sleeper
        self.steps = []
        self.command_log = []
        self.gaps = list(_STATIC_GAPS)
        self.identity = {}          # channel -> {root, manifest, payload, real}
        self.evidence = None
        self.evidence_override = None
        self.state = {"beta_stopped": False, "rc_launched": False,
                      "beta_restored": False, "baseline": None,
                      "merge_head": None, "verified_commit": None}
        self.lock_token = None
        self.lock_released = False

    # ------------------------------------------------------------ plumbing
    def fill(self, template, **values):
        script = template
        for key, value in values.items():
            script = script.replace(f"__{key}__", str(value))
        leftover = re.findall(r"__[A-Z_]+__", script)
        if leftover:
            raise StepError(f"internal: unfilled PS placeholders {leftover}")
        return script

    def ps(self, label, script, timeout=None):
        argv = [self.opts.ssh, encoded_pwsh_command(script, self.opts.pwsh)]
        result = self.runner.run(
            argv, timeout=timeout or self.opts.command_timeout_seconds,
            label=label, powershell=script)
        self.command_log.append({
            "label": label, "argv": argv, "powershell": script,
            "returncode": result.returncode, "dryRun": bool(result.dry_run)})
        return result

    def remote(self, label, script, timeout=None):
        """Run remote PS; return (payload, result). Dry-run: (None, result)."""
        result = self.ps(label, script, timeout=timeout)
        if self.opts.dry_run:
            return None, result
        payload = parse_promote_json(result.stdout)
        if not payload.get("ok") or result.returncode != 0:
            message = payload.get("error") or f"remote step failed rc={result.returncode}"
            tail = (result.stdout or "")[-800:].strip()
            detail = f"{message} | output tail: {tail}" if tail else message
            if payload.get("blocked") or result.returncode == EXIT_BLOCKED:
                raise BlockedError(detail)
            raise StepError(detail)
        return payload, result

    def manifest_of(self, channel):
        entry = self.identity.get(channel)
        return entry["manifest"] if entry else _placeholder_manifest(channel)

    def root_of(self, channel):
        return {"beta": self.opts.beta_root, "rc": self.opts.rc_root,
                "stable": self.opts.stable_root}[channel]

    # -------------------------------------------------------------- identity
    def fetch_identity(self, channel, label):
        root = self.root_of(channel) or f"<{channel}-root>"
        script = self.fill(MANIFEST_PS, ROOT_Q=ps_quote(root),
                           LOG_ROOT_Q=ps_quote(self.opts.log_root or ""))
        if self.opts.dry_run:
            self.ps(label, script)
            self.identity.setdefault(channel, {
                "root": root, "manifest": _placeholder_manifest(channel),
                "payload": None, "real": False})
            return (f"dry-run: would read {win_join(root, 'deployment-manifest.json')}, "
                    "hash the deployed JAR, list java/game processes"
                    + (", read guardian-state.json" if channel == "beta" else ""))
        payload, _ = self.remote(label, script)
        manifest = payload.get("manifest") or {}
        self.identity[channel] = {"root": root, "manifest": manifest,
                                  "payload": payload, "real": True}
        matching = as_list(payload.get("matchingProcesses"))
        version = format_version(manifest_version(manifest)) or "?"
        return (f"{channel} {manifest.get('sourceBranch')}@"
                f"{str(manifest.get('sourceCommit'))[:12]} v{version} "
                f"jar={manifest.get('appJar')} matchingPids="
                f"{[p.get('pid') for p in matching]} "
                f"guardianState={'present' if payload.get('guardianStateRaw') else 'absent'}")

    def _load_local_json(self, path, label):
        try:
            with open(path, encoding="utf-8-sig") as fh:
                return json.load(fh)
        except FileNotFoundError:
            raise BlockedError(f"{label} not found locally: {path}")
        except (OSError, json.JSONDecodeError) as exc:
            raise BlockedError(f"{label} unreadable/invalid JSON: {path}: {exc}")

    def _expected_reasons(self, manifest):
        reasons = []
        opts = self.opts
        if opts.expected_branch and manifest.get("sourceBranch") != opts.expected_branch:
            reasons.append(f"sourceBranch {manifest.get('sourceBranch')!r} != "
                           f"--expected-branch {opts.expected_branch!r}")
        if opts.expected_commit and str(manifest.get("sourceCommit", "")).lower() \
                != opts.expected_commit.lower():
            reasons.append("sourceCommit != --expected-commit")
        if opts.expected_version and manifest_version(manifest) \
                != parse_version(opts.expected_version):
            reasons.append(f"version {format_version(manifest_version(manifest))} != "
                           f"--expected-version {opts.expected_version}")
        return reasons

    def validate_identity(self, channel, local_manifest_path=None):
        if self.opts.dry_run:
            if local_manifest_path:
                manifest = self._load_local_json(local_manifest_path,
                                                 f"{channel} manifest")
                reasons = validate_manifest(manifest, channel)
                if channel == "beta":
                    reasons += self._expected_reasons(manifest)
                if reasons:
                    raise StepError(f"local {channel} manifest invalid: "
                                    + "; ".join(reasons))
                self.identity[channel] = {"root": self.root_of(channel),
                                          "manifest": manifest, "payload": None,
                                          "real": True}
                return (f"dry-run: local {channel} manifest valid "
                        f"({manifest.get('sourceBranch')}@"
                        f"{str(manifest.get('sourceCommit'))[:12]}); remote "
                        "identity/hash comparison not executed")
            return (f"dry-run: would validate {channel} manifest channel/branch/"
                    "commit/version and deployed JAR SHA256 fail-closed")
        entry = self.identity.get(channel)
        if not entry or not entry.get("real"):
            raise StepError(f"{channel} identity not fetched before validation")
        manifest, payload = entry["manifest"], entry["payload"] or {}
        reasons = validate_manifest(manifest, channel)
        if not payload.get("jarExists"):
            reasons.append(f"deployed JAR missing: {payload.get('jarPath')}")
        elif str(payload.get("jarSha256Actual") or "").lower() \
                != str(manifest.get("appJarSha256") or "").lower():
            reasons.append("deployed JAR SHA256 != manifest appJarSha256")
        if channel == "beta":
            reasons += self._expected_reasons(manifest)
        if local_manifest_path:
            local = self._load_local_json(local_manifest_path, f"{channel} manifest")
            for key in ("releaseChannel", "sourceBranch", "sourceCommit",
                        "appJar", "appJarSha256"):
                if str(local.get(key)).lower() != str(manifest.get(key)).lower():
                    reasons.append(f"local manifest {key} != remote manifest {key}")
        if reasons:
            raise StepError(f"{channel} identity validation failed: "
                            + "; ".join(reasons))
        matching = as_list(payload.get("matchingProcesses"))
        others = [p for p in as_list(payload.get("javaProcesses"))
                  if p.get("pid") not in {m.get("pid") for m in matching}]
        note = f"; other java pids={[p.get('pid') for p in others]}" if others else ""
        return (f"{channel} identity OK v{format_version(manifest_version(manifest))} "
                f"hash verified, matchingPids={[p.get('pid') for p in matching]}{note}")

    # -------------------------------------------------------------- evidence
    def step_validate_evidence(self):
        opts = self.opts
        if opts.no_evidence:
            return "SKIPPED", "--no-evidence: evidence gate explicitly skipped by operator"
        evidence = None
        if opts.evidence_json and os.path.isfile(opts.evidence_json):
            evidence = self._load_local_json(opts.evidence_json, "evidence JSON")
        elif opts.evidence_json and opts.evidence_remote_path == opts.evidence_json:
            raise BlockedError(
                f"evidence JSON not found locally: {opts.evidence_json}; if the "
                "path exists only on the laptop, pass --evidence-remote-path "
                "without --evidence-json")
        elif opts.evidence_remote_path:
            script = self.fill(FETCH_FILE_PS, PATH_Q=ps_quote(opts.evidence_remote_path))
            if opts.dry_run:
                self.ps("fetch-evidence-remote", script)
                return ("dry-run: would fetch evidence from laptop "
                        f"{opts.evidence_remote_path} and exact-match it against "
                        "the Beta manifest")
            payload, _ = self.remote("fetch-evidence-remote", script)
            try:
                evidence = json.loads(payload.get("content") or "")
            except json.JSONDecodeError as exc:
                raise StepError(f"remote evidence is not valid JSON: {exc}")
        if evidence is None:
            raise BlockedError("no evidence source configured")
        self.evidence = evidence
        self.evidence_override = evidence_override_record(
            evidence, opts.user_override_evidence)
        override_note = ""
        if self.evidence_override:
            override_note = (
                f" USER_OVERRIDE applied={self.evidence_override['applied']} "
                f"reason={self.evidence_override['reason']!r}")
        beta = self.identity.get("beta")
        if beta and beta.get("real"):
            reasons = validate_evidence(evidence, beta["manifest"],
                                        opts.user_override_evidence)
            if reasons:
                raise StepError("evidence exact-match failed: " + "; ".join(reasons))
            return (f"evidence PASS exact match: games={evidence.get('gamesCompleted')} "
                    f"markers={evidence.get('terminalMarkers')} "
                    f"commit={str(evidence.get('sourceCommit'))[:12]}"
                    f"{override_note}")
        # Dry-run without a real manifest: internal consistency only.
        pseudo = {"sourceBranch": evidence.get("sourceBranch"),
                  "sourceCommit": evidence.get("sourceCommit"),
                  "appJar": evidence.get("artifactName"),
                  "appJarSha256": evidence.get("artifactSha256")}
        reasons = validate_evidence(evidence, pseudo,
                                    opts.user_override_evidence)
        if reasons:
            raise StepError("evidence internally invalid: " + "; ".join(reasons))
        return ("dry-run: evidence internally PASS "
                f"(games={evidence.get('gamesCompleted')}, "
                f"markers={evidence.get('terminalMarkers')}); exact match "
                f"against remote Beta manifest not executed{override_note}")

    def step_verify_evidence_files_remote(self):
        opts = self.opts
        if opts.no_evidence:
            return "SKIPPED", "--no-evidence"
        shot = (self.evidence or {}).get("finalScreenshotPath") \
            or "<evidence-screenshot-path>"
        script = self.fill(EVIDENCE_FILES_PS,
                           EVIDENCE_Q=ps_quote(opts.evidence_remote_path or ""),
                           SCREENSHOT_Q=ps_quote(shot))
        if opts.dry_run:
            self.ps("verify-evidence-files-remote", script)
            return (f"dry-run: would verify evidence {opts.evidence_remote_path} and "
                    f"screenshot {shot} exist on laptop and screenshot is a PNG")
        payload, _ = self.remote("verify-evidence-files-remote", script)
        return (f"evidence + screenshot verified on laptop "
                f"(screenshot {payload.get('screenshotSize')} bytes PNG)")

    # -------------------------------------------------------- promote/deploy
    def _promote_params(self, preflight_only):
        opts = self.opts
        params = [
            f"-ProjectRoot {ps_quote(opts.project_root or '<worktree>')}",
            f"-BetaRuntimeRoot {ps_quote(opts.beta_root or '<beta-root>')}",
            f"-ReleaseCandidateRuntimeRoot {ps_quote(opts.rc_root or '<rc-root>')}",
            f"-ReleaseCandidateBranch {ps_quote(opts.rc_branch)}",
            f"-PromotionWorktree {ps_quote(opts.promotion_worktree or '<worktree>')}",
            f"-BuildScript {ps_quote(opts.build_script)}",
        ]
        if not opts.no_evidence:
            params.append("-VerificationEvidencePath "
                          f"{ps_quote(opts.evidence_remote_path or '<evidence-path>')}")
        if str(getattr(opts, "user_override_evidence", None) or "").strip():
            params.append("-UserOverrideEvidenceReason "
                          f"{ps_quote(str(opts.user_override_evidence).strip())}")
        if opts.shortcut_root:
            params.append(f"-ShortcutRoot {ps_quote(opts.shortcut_root)}")
        if preflight_only:
            params.append("-PreflightOnly")
        if opts.allow_legacy_rc_upgrade:
            params.append("-AllowLegacyRcUpgrade")
        return " ".join(params)

    def _invoke_script(self, label, script_path, params):
        script = self.fill(INVOKE_PS, SCRIPT_Q=ps_quote(script_path),
                           PWSH_Q=ps_quote(self.opts.pwsh), PARAMS=params)
        result = self.ps(label, script)
        if self.opts.dry_run:
            return None, result
        payload = parse_promote_json(result.stdout)
        if not payload.get("ok") or result.returncode != 0:
            message = payload.get("error") or \
                f"{script_path} exited {payload.get('exitCode', result.returncode)}"
            tail = (result.stdout or "")[-800:].strip()
            detail = f"{message} | output tail: {tail}" if tail else message
            if payload.get("blocked") or result.returncode == EXIT_BLOCKED:
                raise BlockedError(detail)
            raise StepError(detail)
        return payload, result

    def step_promote_rc_preflight(self):
        params = self._promote_params(preflight_only=True)
        if self.opts.dry_run:
            self._invoke_script("promote-rc-preflight", self.opts.promote_script, params)
            return ("dry-run: would run promote script -PreflightOnly and "
                    "require PREFLIGHT_OK in output")
        _, result = self._invoke_script("promote-rc-preflight",
                                        self.opts.promote_script, params)
        if "PREFLIGHT_OK" not in (result.stdout or ""):
            raise StepError("promote preflight exited 0 but PREFLIGHT_OK marker "
                            f"missing; output tail: {(result.stdout or '')[-500:]!r}")
        return "promote script preflight OK (PREFLIGHT_OK parsed)"

    def step_deploy_rc(self):
        params = self._promote_params(preflight_only=False)
        if self.opts.dry_run:
            self._invoke_script("deploy-rc", self.opts.promote_script, params)
            return ("dry-run: would run promote script to build/deploy RC "
                    f"from {self.manifest_of('beta').get('sourceBranch')}")
        _, result = self._invoke_script("deploy-rc", self.opts.promote_script, params)
        marker = " (PREFLIGHT_OK seen)" if "PREFLIGHT_OK" in (result.stdout or "") else ""
        return f"RC deployed by promote script{marker}"

    def step_verify_rc_identity(self):
        detail = self.fetch_identity("rc", "verify-rc-identity")
        if self.opts.dry_run:
            return (detail + "; would require RC commit/version == Beta and "
                    f"RC branch in {{{self.opts.rc_branch}, beta branch}}")
        reasons = []
        rc, beta = self.manifest_of("rc"), self.manifest_of("beta")
        entry = self.identity["rc"]
        reasons += validate_manifest(rc, "rc")
        payload = entry["payload"] or {}
        if not payload.get("jarExists") or str(payload.get("jarSha256Actual") or "").lower() \
                != str(rc.get("appJarSha256") or "").lower():
            reasons.append("RC deployed JAR hash does not match RC manifest")
        if str(rc.get("sourceCommit", "")).lower() \
                != str(beta.get("sourceCommit", "")).lower():
            reasons.append("RC sourceCommit != Beta sourceCommit (not the verified build)")
        if manifest_version(rc) != manifest_version(beta):
            reasons.append("RC version != Beta version")
        if rc.get("sourceBranch") not in (self.opts.rc_branch, beta.get("sourceBranch")):
            reasons.append(f"RC sourceBranch {rc.get('sourceBranch')!r} is neither "
                           f"{self.opts.rc_branch!r} nor the Beta branch")
        if reasons:
            raise StepError("RC identity verification failed: " + "; ".join(reasons))
        self.state["verified_commit"] = rc.get("sourceCommit")
        return detail + "; RC == verified Beta build (commit/version/hash)"

    # ------------------------------------------------------------ stop/launch
    def _control_path(self, channel):
        root = self.root_of(channel) or f"<{channel}-root>"
        if channel == "beta":
            script = self.opts.beta_control_script
        else:
            script = self.opts.rc_control_script or "rc-control.ps1"
        if "\\" in script or "/" in script:
            return script
        return win_join(root, script)

    def stop_channel(self, channel, label):
        root = self.root_of(channel) or f"<{channel}-root>"
        manifest = self.manifest_of(channel)
        script = self.fill(
            STOP_PS, ROOT_Q=ps_quote(root), JAR_Q=ps_quote(manifest.get("appJar") or ""),
            DEPLOYMENT_Q=ps_quote(manifest.get("deploymentId") or ""),
            CONTROL_Q=ps_quote(self._control_path(channel)),
            AUTHORIZE_KILL="$true" if self.opts.authorize_kill else "$false",
            AUTHORIZE_KILL_GAME="$true" if self.opts.authorize_kill_game else "$false",
            LABEL_Q=ps_quote(channel))
        if self.opts.dry_run:
            self.ps(label, script)
            kill_note = ("authorized kill of guardian+script"
                         if self.opts.authorize_kill else
                         "NO kill authorized: blocks if still running after pause")
            return f"dry-run: pause-first guardian-aware stop of {channel}; {kill_note}"
        payload, _ = self.remote(label, script)
        if channel == "beta":
            self.state["beta_stopped"] = True
            self.state["beta_restored"] = False
        return (f"{channel} stopped (alreadyStopped={payload.get('alreadyStopped')}, "
                f"paused={payload.get('paused')}, pauseError={payload.get('pauseError')}, "
                f"killed={payload.get('killedPids')}, "
                f"guardianKilled={payload.get('guardianPids')})")

    def launch_channel(self, channel, label):
        opts = self.opts
        root = self.root_of(channel) or f"<{channel}-root>"
        manifest = self.manifest_of(channel)
        command = opts.launch_beta_command if channel == "beta" \
            else opts.launch_rc_command
        shortcut_name = opts.beta_shortcut if channel == "beta" else opts.rc_shortcut
        shortcut = "" if command else win_join(opts.shortcut_root or "<shortcut-root>",
                                               shortcut_name)
        script = self.fill(
            LAUNCH_PS, ROOT_Q=ps_quote(root),
            JAR_Q=ps_quote(manifest.get("appJar") or ""),
            SHORTCUT_Q=ps_quote(shortcut),
            LAUNCH_COMMAND_Q=ps_quote(command or ""),
            TIMEOUT_SEC=int(opts.launch_timeout_seconds),
            LABEL_Q=ps_quote(channel))
        if opts.dry_run:
            self.ps(label, script)
            via = "launch command" if command else f"shortcut {shortcut}"
            return (f"dry-run: would launch {channel} via {via} and verify a "
                    f"process matching {manifest.get('appJar')}")
        payload, _ = self.remote(label, script,
                                 timeout=int(opts.launch_timeout_seconds) + 60)
        if channel == "rc":
            self.state["rc_launched"] = True
        if channel == "beta":
            self.state["beta_restored"] = True
            self.state["beta_stopped"] = False
        return (f"{channel} launched pids={payload.get('pids')} "
                f"alreadyRunning={payload.get('alreadyRunning')}")

    def step_configure_rc_run(self):
        opts = self.opts
        if not opts.rc_control_script:
            detail = (f"no RC control bridge configured; mode={opts.mode} "
                      f"slot={opts.slot} strategy={opts.strategy!r} NOT applied, "
                      "RC saved defaults assumed")
            if opts.require_run_config:
                raise BlockedError(detail + " (--require-run-config)")
            return "SKIPPED", detail
        manifest = self.manifest_of("rc")
        script = self.fill(
            CONTROL_PS, ROOT_Q=ps_quote(opts.rc_root or "<rc-root>"),
            JAR_Q=ps_quote(manifest.get("appJar") or ""),
            CONTROL_Q=ps_quote(self._control_path("rc")),
            STRATEGY_Q=ps_quote(opts.strategy or ""), MODE_Q=ps_quote(opts.mode),
            SLOT=int(opts.slot))
        if opts.dry_run:
            self.ps("configure-rc-run", script)
            return (f"dry-run: would Select mode={opts.mode} slot={opts.slot} "
                    f"strategy={opts.strategy!r} then Start via RC bridge")
        payload, _ = self.remote("configure-rc-run", script)
        return (f"RC run configured selected={payload.get('selected')} "
                f"mode={opts.mode} slot={opts.slot} strategy={opts.strategy!r}, started")

    # --------------------------------------------------------------- observe
    def _observe_script(self):
        manifest = self.manifest_of("rc")
        return self.fill(OBSERVE_PS, POWER_LOG_Q=ps_quote(self.opts.power_log or ""),
                         ROOT_Q=ps_quote(self.opts.rc_root or "<rc-root>"),
                         JAR_Q=ps_quote(manifest.get("appJar") or ""))

    def step_capture_observe_baseline(self):
        if self.opts.skip_observe:
            return "SKIPPED", "--skip-observe"
        if self.opts.dry_run:
            self.ps("capture-observe-baseline", self._observe_script())
            return "dry-run: would baseline Power.log WON/terminal counts"
        payload, _ = self.remote("capture-observe-baseline", self._observe_script())
        self.state["baseline"] = {"won": payload.get("wonTotal", 0),
                                  "terminal": payload.get("terminalTotal", 0)}
        return (f"baseline won={payload.get('wonTotal')} "
                f"terminal={payload.get('terminalTotal')}")

    def step_observe_rc_games(self):
        opts = self.opts
        if opts.skip_observe:
            return "SKIPPED", "--skip-observe: RC games not observed (operator choice)"
        if opts.dry_run:
            self.ps("observe-rc-games", self._observe_script())
            return (f"dry-run: would poll Power.log every {opts.poll_seconds}s up to "
                    f"{opts.timeout_minutes} min until >=3 games, >=3 terminal "
                    "markers, stable single script PID")
        baseline = self.state.get("baseline") or {"won": 0, "terminal": 0}
        deadline = time.monotonic() + float(opts.timeout_minutes) * 60
        samples, games, markers = [], 0, 0
        while True:
            payload, _ = self.remote("observe-rc-games", self._observe_script())
            games = int(payload.get("wonTotal", 0)) - int(baseline["won"])
            markers = int(payload.get("terminalTotal", 0)) - int(baseline["terminal"])
            pids = tuple(sorted(as_list(payload.get("pids"))))
            if not pids:
                raise StepError(f"RC script process disappeared during observe "
                                f"(games={games}, markers={markers})")
            samples.append(pids)
            stable = len(samples) >= 2 and len(set(samples)) == 1 and len(pids) == 1
            if games >= 3 and markers >= 3 and stable:
                return (f"observed games={games} markers={markers} "
                        f"stablePid={pids[0]} samples={len(samples)}")
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise StepError(
                    f"observe timeout after {opts.timeout_minutes} min: "
                    f"games={games} markers={markers} pidSamples={samples[-3:]}")
            self.sleeper(min(float(opts.poll_seconds), remaining))

    def step_screenshot_rc(self):
        opts = self.opts
        if opts.skip_observe or opts.skip_screenshot:
            return "SKIPPED", "--skip-observe/--skip-screenshot"
        stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
        out_png = win_join(opts.artifacts_dir or "<artifacts-dir>",
                           f"rc-window-{stamp}.png")
        script = self.fill(
            CAPTURE_PS,
            REQUEST_Q=ps_quote(win_join(opts.artifacts_dir or "<artifacts-dir>",
                                        "hs-debug-capture-request.txt")),
            RESULT_Q=ps_quote(win_join(opts.artifacts_dir or "<artifacts-dir>",
                                       "hs-debug-capture-result.txt")),
            OUT_PNG_Q=ps_quote(out_png), TASK_Q=ps_quote(opts.capture_task))
        if opts.dry_run:
            self.ps("screenshot-rc", script)
            return f"dry-run: would capture app-window PNG to {out_png} via {opts.capture_task}"
        payload, _ = self.remote("screenshot-rc", script, timeout=120)
        self.state["rc_screenshot"] = payload.get("screenshotPath")
        return (f"screenshot {payload.get('screenshotPath')} "
                f"{payload.get('screenshotSize')} bytes PNG")

    # ------------------------------------------------------------ log parity
    def step_verify_rc_log_parity(self):
        """Fail-closed parity gate; see check_log_parity. Local log
        files are evaluated locally (also in dry-run); laptop paths
        are counted remotely (dry-run: recorded only, SKIPPED)."""
        opts = self.opts
        if not opts.rc_app_log:
            raise BlockedError(check_log_parity(
                None, None, opts.screenshot_reasoning_visible)[0])
        counts, remote_paths = {}, {}
        for channel, path in (("beta", opts.beta_app_log),
                              ("rc", opts.rc_app_log)):
            if not path:
                counts[channel] = None
            elif os.path.isfile(path):
                try:
                    with open(path, encoding="utf-8", errors="replace") as fh:
                        counts[channel] = count_log_markers(fh.read())
                except OSError as exc:
                    raise BlockedError(
                        f"LOG_PARITY_LOG_MISSING: {channel} app log "
                        f"unreadable locally: {path}: {exc}")
            else:
                remote_paths[channel] = path
        if remote_paths:
            script = self.fill(
                LOG_PARITY_PS,
                BETA_LOG_Q=ps_quote(remote_paths.get("beta") or ""),
                RC_LOG_Q=ps_quote(remote_paths.get("rc") or ""))
            if opts.dry_run:
                self.ps("verify-rc-log-parity", script)
                return ("SKIPPED",
                        "dry-run: log parity NOT verified (remote log(s) "
                        f"{remote_paths} not read); would count markers on "
                        "the laptop and require RC reasoning>0, "
                        "screenshotReasoningVisible=true "
                        "(--screenshot-reasoning-visible after viewing the "
                        "RC screenshot), E2E/reasoning <= max(40, 3x Beta "
                        "ratio), SurrenderPolicy <=20/1k; missing RC log "
                        "blocks. Dry-run PASS is plan-only, not a "
                        "parity/PASS/deploy claim")
            payload, _ = self.remote("verify-rc-log-parity", script)
            for channel in remote_paths:
                counts[channel] = payload.get(channel)
        blockers = check_log_parity(counts.get("beta"), counts.get("rc"),
                                    opts.screenshot_reasoning_visible)
        self.state["log_parity"] = {
            "beta": counts.get("beta"), "rc": counts.get("rc"),
            "screenshotReasoningVisible":
                bool(opts.screenshot_reasoning_visible),
            "blockers": blockers}
        if blockers:
            raise BlockedError("log-parity gate BLOCKED (no PASS/deploy "
                               "claim): " + "; ".join(blockers))
        rc, beta = counts["rc"], counts.get("beta") or {}
        return (f"log parity OK: rc reasoning={rc['reasoning']} "
                f"e2e={rc['e2e']} surrender={rc['surrender']} "
                f"lines={rc['lines']}; beta reasoning="
                f"{beta.get('reasoning')} e2e={beta.get('e2e')}; "
                "screenshotReasoningVisible=true"
                + (" (local logs evaluated in dry-run)"
                   if opts.dry_run else ""))

    # --------------------------------------------------------------- restore
    def step_restore_beta(self):
        if self.opts.no_restore_beta:
            return "SKIPPED", "--no-restore-beta: Beta not restored (operator choice)"
        if self.opts.dry_run:
            stop = self.stop_channel("rc", "restore-beta-stop-rc")
            launch = self.launch_channel("beta", "restore-beta-launch-beta")
            return f"dry-run: {stop}; {launch}; would verify Beta process"
        notes = []
        try:
            notes.append(self.fetch_identity("rc", "restore-beta-fetch-rc"))
        except (BlockedError, StepError) as exc:
            notes.append(f"RC identity fetch before restore failed ({exc}); "
                         "stopping by root match only")
        notes.append(self.stop_channel("rc", "restore-beta-stop-rc"))
        notes.append(self.launch_channel("beta", "restore-beta-launch-beta"))
        notes.append(self.fetch_identity("beta", "restore-beta-verify-beta"))
        matching = as_list((self.identity["beta"]["payload"] or {})
                           .get("matchingProcesses"))
        if not matching:
            raise StepError("Beta process not verified running after restore")
        self.state["beta_restored"] = True
        self.state["beta_stopped"] = False
        return "; ".join(notes)

    # ---------------------------------------------------------- rc-to-stable
    def _verified_commit(self):
        """Exact commit RC verified (live), else best known/placeholder."""
        if self.state.get("verified_commit"):
            return self.state["verified_commit"]
        for channel in ("rc", "beta"):
            entry = self.identity.get(channel)
            if entry and entry.get("real"):
                commit = (entry.get("manifest") or {}).get("sourceCommit")
                if commit:
                    return commit
        if self.opts.expected_commit:
            return self.opts.expected_commit
        return self.manifest_of("rc").get("sourceCommit") or "<rc-source-commit>"

    def _git_fill(self, template, **values):
        values.setdefault("GIT_Q", ps_quote(self.opts.git_command))
        values.setdefault("WORKTREE_Q",
                          ps_quote(self.opts.worktree or "<worktree>"))
        return self.fill(template, **values)

    def step_validate_rc_manifest(self):
        detail = self.validate_identity("rc", self.opts.rc_manifest_json)
        entry = self.identity.get("rc")
        if entry and entry.get("real"):
            manifest = entry["manifest"]
            if self.command == "rc-to-stable":
                reasons = self._expected_reasons(manifest)
                if reasons:
                    raise StepError("RC identity validation failed: "
                                    + "; ".join(reasons))
            self.state["verified_commit"] = manifest.get("sourceCommit")
            detail += f"; verifiedCommit={str(manifest.get('sourceCommit'))[:12]}"
        return detail

    def step_git_precheck(self):
        opts = self.opts
        commit = self._verified_commit()
        script = self._git_fill(
            GIT_PRECHECK_PS, COMMIT_Q=ps_quote(commit),
            REMOTE_Q=ps_quote(opts.git_remote),
            FETCH="$true" if opts.fetch else "$false")
        if opts.dry_run:
            self.ps("git-precheck", script)
            return (f"dry-run: would {'fetch ' + opts.git_remote + ', ' if opts.fetch else ''}"
                    f"require clean worktree {opts.worktree}, verified commit "
                    f"{commit} exists and is contained in a branch")
        payload, _ = self.remote("git-precheck", script)
        self.state["git_precheck"] = payload
        reasons = []
        if payload.get("dirty"):
            reasons.append("worktree dirty: "
                           + str(payload.get("statusPorcelain"))[:500])
        if not payload.get("commitExists"):
            reasons.append(f"verified commit {commit} not found in worktree")
        contained = as_list(payload.get("containedIn"))
        if not contained and not payload.get("alreadyAncestorOfHead"):
            reasons.append(f"verified commit {commit} is not contained in any branch")
        if reasons:
            raise BlockedError("git precheck blocked: " + "; ".join(reasons))
        return (f"clean worktree on {payload.get('currentBranch')!r} "
                f"head={str(payload.get('head'))[:12]}, verified commit "
                f"{str(commit)[:12]} contained in {contained}")

    def step_git_merge_to_main(self):
        opts = self.opts
        commit = self._verified_commit()
        version = format_version(manifest_version(self.manifest_of("rc"))) \
            or format_version(manifest_version(self.manifest_of("beta"))) or "?"
        message = (f"Promote RC v{version} ({str(commit)[:12]}) to stable "
                   f"via hs-debug promote")
        script = self._git_fill(
            GIT_MERGE_PS, COMMIT_Q=ps_quote(commit),
            MAIN_Q=ps_quote(opts.main_branch),
            REMOTE_Q=ps_quote(opts.git_remote),
            FETCH="$true" if opts.fetch else "$false",
            MESSAGE_Q=ps_quote(message))
        if opts.dry_run:
            self.ps("git-merge-to-main", script)
            return (f"dry-run: would checkout {opts.main_branch}"
                    f"{', pull --ff-only ' + opts.git_remote if opts.fetch else ''}, "
                    f"merge --no-ff exact verified commit {commit} "
                    "(abort on conflict; no history rewrite)")
        payload, _ = self.remote("git-merge-to-main", script)
        if payload.get("dirtyAfterMerge"):
            raise StepError("worktree dirty after merge into "
                            f"{opts.main_branch}; refusing to deploy")
        self.state["merge_head"] = payload.get("head")
        return (f"merged verified commit {str(commit)[:12]} into "
                f"{opts.main_branch}: head={str(payload.get('head'))[:12]} "
                f"alreadyMerged={payload.get('alreadyMerged')}")

    def step_run_tests(self):
        opts = self.opts
        if opts.skip_tests:
            return "SKIPPED", "--skip-tests: test gate explicitly skipped by operator"
        if not opts.test_command:
            raise BlockedError("--test-command / HS_DEBUG_TEST_COMMAND required "
                               "(or --skip-tests)")
        script = self.fill(TEST_PS,
                           WORKTREE_Q=ps_quote(opts.worktree or "<worktree>"),
                           TEST_COMMAND_Q=ps_quote(opts.test_command))
        if opts.dry_run:
            self.ps("run-tests", script)
            return (f"dry-run: would run test command in {opts.worktree}: "
                    f"{opts.test_command}")
        payload, result = self.remote("run-tests", script)
        tail = (result.stdout or "").strip().splitlines()
        note = f"; output tail: {tail[-1][:200]}" if tail else ""
        return f"tests passed (exit {payload.get('exitCode')}){note}"

    def _stable_deploy_params(self):
        opts = self.opts
        # Verified 2026-12-18 against laptop build-and-deploy.ps1 param
        # block: RuntimeRoot, Channel, ShortcutName, VersionOverride,
        # SkipTests. No -ProjectRoot/-ShortcutRoot exist there.
        params = [
            f"-Channel {ps_quote(opts.stable_channel_name)}",
            f"-RuntimeRoot {ps_quote(opts.stable_root or '<stable-root>')}",
        ]
        if opts.stable_shortcut_name:
            params.append(f"-ShortcutName {ps_quote(opts.stable_shortcut_name)}")
        return " ".join(params)

    def step_deploy_stable(self):
        params = self._stable_deploy_params()
        if self.opts.dry_run:
            self._invoke_script("deploy-stable", self.opts.build_script, params)
            return ("dry-run: would run build-and-deploy.ps1 for Stable "
                    f"(channel={self.opts.stable_channel_name!r}, "
                    f"root={self.opts.stable_root}) from merged "
                    f"{self.opts.main_branch}")
        self._invoke_script("deploy-stable", self.opts.build_script, params)
        return (f"Stable deployed by build-and-deploy.ps1 "
                f"(channel={self.opts.stable_channel_name!r})")

    def step_verify_stable_identity(self):
        detail = self.fetch_identity("stable", "verify-stable-identity")
        if self.opts.dry_run:
            return (detail + "; would require Stable channel, deployed JAR "
                    "hash == manifest, sourceBranch == "
                    f"{self.opts.main_branch!r}, sourceCommit == merge head "
                    "or verified RC commit, version >= RC version")
        entry = self.identity["stable"]
        manifest, payload = entry["manifest"], entry["payload"] or {}
        reasons = validate_manifest(manifest, "stable")
        if not payload.get("jarExists"):
            reasons.append(f"deployed JAR missing: {payload.get('jarPath')}")
        elif str(payload.get("jarSha256Actual") or "").lower() \
                != str(manifest.get("appJarSha256") or "").lower():
            reasons.append("deployed JAR SHA256 != manifest appJarSha256")
        if manifest.get("sourceBranch") != self.opts.main_branch:
            reasons.append(f"Stable sourceBranch {manifest.get('sourceBranch')!r} "
                           f"!= {self.opts.main_branch!r}")
        allowed = {str(c).lower() for c in
                   (self.state.get("merge_head"), self._verified_commit()) if c}
        if allowed and str(manifest.get("sourceCommit", "")).lower() not in allowed:
            reasons.append("Stable sourceCommit is neither the merge head nor "
                           "the verified RC commit")
        rc_version = manifest_version(self.manifest_of("rc"))
        stable_version = manifest_version(manifest)
        if rc_version and stable_version and stable_version < rc_version:
            reasons.append(f"Stable version {format_version(stable_version)} < "
                           f"RC version {format_version(rc_version)}")
        if reasons:
            raise StepError("Stable identity verification failed: "
                            + "; ".join(reasons))
        return detail + "; Stable identity OK (channel/branch/commit/hash)"

    def step_push_main(self):
        opts = self.opts
        if not opts.push:
            return "SKIPPED", "--push not given: main not pushed (opt-in only)"
        script = self._git_fill(GIT_PUSH_PS, REMOTE_Q=ps_quote(opts.git_remote),
                                MAIN_Q=ps_quote(opts.main_branch))
        if opts.dry_run:
            self.ps("push-main", script)
            return f"dry-run: would git push {opts.git_remote} {opts.main_branch}"
        payload, _ = self.remote("push-main", script)
        return (f"pushed {opts.main_branch} to {opts.git_remote}: "
                f"{str(payload.get('output') or '')[:200]}")

    def step_prune_branches(self):
        opts = self.opts
        if not opts.prune:
            return "SKIPPED", "--no-prune: no branches deleted"
        list_script = self._git_fill(GIT_BRANCHES_PS,
                                     MAIN_Q=ps_quote(opts.main_branch))
        if opts.dry_run:
            self.ps("prune-branches-list", list_script)
            delete_script = self._git_fill(
                GIT_DELETE_PS,
                BRANCHES=ps_quote("<eligible-contained-non-canonical-branches>"),
                REMOTE_Q=ps_quote(opts.git_remote),
                PRUNE_REMOTE="$true" if opts.prune_remote else "$false")
            self.ps("prune-branches-delete-template", delete_script)
            return ("dry-run: would list branches merged into "
                    f"{opts.main_branch}, filter with prune_eligible "
                    "(canonical/current/RC/Beta branches always kept), then "
                    "git branch -d each eligible branch (never -D)"
                    + (f" and delete remotes on {opts.git_remote}"
                       if opts.prune_remote else "; local only"))
        payload, _ = self.remote("prune-branches-list", list_script)
        keep = list(opts.canonical_branches) + [opts.main_branch, opts.rc_branch,
                                                payload.get("currentBranch")]
        for channel in ("beta", "rc"):
            branch = self.manifest_of(channel).get("sourceBranch")
            if branch and not str(branch).startswith("<"):
                keep.append(branch)
        eligible = prune_eligible(as_list(payload.get("branches")),
                                  as_list(payload.get("mergedIntoMain")), keep)
        self.state["prune_eligible"] = eligible
        if not eligible:
            return (f"no branches eligible to prune (contained in "
                    f"{opts.main_branch}, non-canonical); nothing deleted")
        delete_script = self._git_fill(
            GIT_DELETE_PS,
            BRANCHES=", ".join(ps_quote(b) for b in eligible),
            REMOTE_Q=ps_quote(opts.git_remote),
            PRUNE_REMOTE="$true" if opts.prune_remote else "$false")
        result, _ = self.remote("prune-branches-delete", delete_script)
        self.state["pruned_branches"] = as_list(result.get("deleted"))
        return (f"pruned contained branches {result.get('deleted')} "
                f"(git branch -d only"
                f"{', remotes deleted' if opts.prune_remote else ', local only'})")

    # -------------------------------------------------------------- rollback
    def step_stop_rc(self):
        if not self.opts.dry_run and "rc" not in self.identity:
            try:
                self.fetch_identity("rc", "rollback-fetch-rc")
            except (BlockedError, StepError):
                pass  # stop by root match; manifest jar is only a hint
        return self.stop_channel("rc", "stop-rc")

    def step_verify_beta_running(self):
        detail = self.fetch_identity("beta", "verify-beta-running")
        if self.opts.dry_run:
            return detail + "; would require a Beta process matching the manifest"
        entry = self.identity["beta"]
        matching = as_list((entry["payload"] or {}).get("matchingProcesses"))
        if not matching:
            raise StepError("Beta process matching manifest is not running")
        self.state["beta_restored"] = True
        self.state["beta_stopped"] = False
        return detail + f"; Beta running pids={[p.get('pid') for p in matching]}"

    def step_report_rollback(self):
        return ("rollback complete: RC stopped, Beta relaunched and verified; "
                "git history untouched (no reset/revert/force-push); "
                f"state={self.state}")

    # ---------------------------------------------------------- orchestration
    def _dispatch(self, name):
        opts = self.opts
        table = {
            "acquire-lock": lambda: self._step_acquire_lock(),
            "validate-config": lambda: self._step_validate_config(),
            "fetch-beta-identity":
                lambda: self.fetch_identity("beta", "fetch-beta-identity"),
            "validate-beta-manifest":
                lambda: self.validate_identity("beta", opts.manifest_json),
            "fetch-rc-identity":
                lambda: self.fetch_identity("rc", "fetch-rc-identity"),
            "validate-rc-manifest": self.step_validate_rc_manifest,
            "validate-evidence": self.step_validate_evidence,
            "verify-evidence-files-remote":
                self.step_verify_evidence_files_remote,
            "promote-rc-preflight": self.step_promote_rc_preflight,
            "deploy-rc": self.step_deploy_rc,
            "verify-rc-identity": self.step_verify_rc_identity,
            "stop-beta": lambda: self.stop_channel("beta", "stop-beta"),
            "capture-observe-baseline": self.step_capture_observe_baseline,
            "launch-rc": lambda: self.launch_channel("rc", "launch-rc"),
            "configure-rc-run": self.step_configure_rc_run,
            "observe-rc-games": self.step_observe_rc_games,
            "screenshot-rc": self.step_screenshot_rc,
            "verify-rc-log-parity": self.step_verify_rc_log_parity,
            "git-precheck": self.step_git_precheck,
            "git-merge-to-main": self.step_git_merge_to_main,
            "run-tests": self.step_run_tests,
            "deploy-stable": self.step_deploy_stable,
            "verify-stable-identity": self.step_verify_stable_identity,
            "push-main": self.step_push_main,
            "prune-branches": self.step_prune_branches,
            "stop-rc": self.step_stop_rc,
            "launch-beta": lambda: self.launch_channel("beta", "launch-beta"),
            "verify-beta-running": self.step_verify_beta_running,
            "restore-beta": self.step_restore_beta,
            "report-rollback": self.step_report_rollback,
        }
        if name not in table:
            raise StepError(f"internal: no implementation for step {name!r}")
        return table[name]()

    def _step_acquire_lock(self):
        self.lock_token, detail = acquire_lock(self.opts, self.command)
        return detail

    def _step_validate_config(self):
        missing = config_missing(self.command, self.opts)
        if missing:
            raise BlockedError("missing/invalid configuration: "
                               + "; ".join(missing))
        return (f"configuration complete for {self.command} "
                f"(dryRun={self.opts.dry_run}, "
                f"authorizeKill={self.opts.authorize_kill}, "
                f"authorizeKillGame={self.opts.authorize_kill_game})")

    @staticmethod
    def _normalize(result):
        if isinstance(result, tuple) and len(result) == 2 \
                and result[0] in ("PASS", "SKIPPED"):
            return result[0], str(result[1])
        return "PASS", str(result)

    def _auto_rollback_needed(self, failed_step):
        opts = self.opts
        if opts.dry_run or opts.no_auto_rollback or opts.no_restore_beta:
            return False
        if self.command == "rollback" or failed_step == "restore-beta":
            return False
        if self.state.get("beta_stopped") or self.state.get("rc_launched"):
            return True
        # Standalone rc-to-stable: Beta was stopped by the earlier
        # beta-to-rc leg, so any failure past lock/config restores it.
        return self.command == "rc-to-stable" and failed_step not in (
            "acquire-lock", "validate-config")

    def run(self):
        """Execute the plan; return the structured report dict (never raises
        for Blocked/Step failures; verdict/exitCode carry the outcome)."""
        started = datetime.datetime.now(datetime.timezone.utc)
        t0 = time.monotonic()
        plan = plan_steps(self.command, skip_stable=self.opts.skip_stable,
                          skip_observe=self.opts.skip_observe)
        verdict, exit_code, error = "PASS", EXIT_PASS, None
        failed_step = None
        try:
            for entry in plan:
                name = entry["name"]
                step = {"name": name, "detail": entry["detail"],
                        "mutating": entry["mutating"], "status": "PASS",
                        "message": None, "durationSeconds": None}
                self.steps.append(step)
                s0 = time.monotonic()
                try:
                    status, message = self._normalize(self._dispatch(name))
                    step["status"], step["message"] = status, message
                except BlockedError as exc:
                    step["status"], step["message"] = "BLOCKED", str(exc)
                    verdict, exit_code, error = "BLOCKED", EXIT_BLOCKED, str(exc)
                    failed_step = name
                except StepError as exc:
                    step["status"], step["message"] = "FAIL", str(exc)
                    verdict, exit_code, error = "FAIL", EXIT_FAIL, str(exc)
                    failed_step = name
                except Exception as exc:  # fail closed, still report
                    step["status"] = "FAIL"
                    step["message"] = f"unexpected {type(exc).__name__}: {exc}"
                    verdict, exit_code = "FAIL", EXIT_FAIL
                    error, failed_step = step["message"], name
                finally:
                    step["durationSeconds"] = round(time.monotonic() - s0, 3)
                if failed_step:
                    break
            if failed_step:
                done = {s["name"] for s in self.steps}
                for entry in plan:
                    if entry["name"] not in done:
                        self.steps.append({
                            "name": entry["name"], "detail": entry["detail"],
                            "mutating": entry["mutating"], "status": "SKIPPED",
                            "message": f"not run: {failed_step} {verdict}",
                            "durationSeconds": 0})
                if self._auto_rollback_needed(failed_step):
                    step = {"name": "auto-rollback-restore-beta",
                            "detail": "Restore Beta after failure",
                            "mutating": True, "status": "PASS",
                            "message": None, "durationSeconds": None}
                    self.steps.append(step)
                    s0 = time.monotonic()
                    try:
                        status, message = self._normalize(
                            self.step_restore_beta())
                        step["status"], step["message"] = status, message
                    except Exception as exc:
                        step["status"] = "BLOCKED" if isinstance(
                            exc, BlockedError) else "FAIL"
                        step["message"] = f"auto-rollback failed: {exc}"
                        error = f"{error}; {step['message']}"
                        if verdict == "BLOCKED" and step["status"] == "FAIL":
                            verdict, exit_code = "FAIL", EXIT_FAIL
                    finally:
                        step["durationSeconds"] = round(
                            time.monotonic() - s0, 3)
        finally:
            self.lock_released = release_lock(self.opts, self.lock_token)
        finished = datetime.datetime.now(datetime.timezone.utc)
        identity = {}
        for channel, entry in self.identity.items():
            identity[channel] = {"root": entry.get("root"),
                                 "real": bool(entry.get("real")),
                                 "manifest": entry.get("manifest")}
        return {
            "schemaVersion": SCHEMA_VERSION,
            "tool": "hs-debug promote",
            "command": self.command,
            "verdict": verdict,
            "exitCode": exit_code,
            "dryRun": self.opts.dry_run,
            "startedAt": started.isoformat(),
            "finishedAt": finished.isoformat(),
            "durationSeconds": round(time.monotonic() - t0, 3),
            "options": self.opts.public_dict(),
            "plan": plan,
            "steps": self.steps,
            "commands": self.command_log,
            "identity": identity,
            "evidence": self.evidence,
            "evidenceOverride": self.evidence_override,
            "state": self.state,
            "lockReleased": self.lock_released,
            "gaps": self.gaps,
            "error": error,
        }


def run_promotion(command, opts, runner=None, sleeper=time.sleep):
    """Run one promotion subcommand; return the report dict.

    Dry-run is the default (``opts.execute`` False): a DryRunRunner
    records every remote command and nothing executes. Live execution
    requires ``opts.execute`` and uses SubprocessRunner (the SSH wrapper
    is argv[0]) unless a runner is injected. Verdict is PASS (exit 0),
    FAIL (exit 2) or BLOCKED (exit 3) in report["verdict"]/["exitCode"].
    """
    cmd = str(command or "").strip().lower().replace("_", "-")
    if cmd not in _COMMANDS:
        raise ValueError(f"unknown command {command!r}; expected one of {_COMMANDS}")
    if runner is None:
        runner = SubprocessRunner() if opts.execute else DryRunRunner()
    return Promoter(cmd, opts, runner, sleeper=sleeper).run()


# ----------------------------------------------------------------------- CLI

def _add_common_arguments(parser):
    """Flags shared by every subcommand (also accepted before it).

    Defaults are SUPPRESS so a flag given before the subcommand is not
    overwritten by the subparser, and vice versa; resolve_options()
    applies env/defaults for anything absent.
    """
    S = argparse.SUPPRESS
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--execute", action="store_true", default=S,
                      help="actually execute remotely (default: dry-run, "
                           "record commands only)")
    mode.add_argument("--dry-run", dest="dry_run_flag", action="store_true",
                      default=S, help="dry-run (the default); record every "
                      "command in the JSON report, execute nothing")
    parser.add_argument("--authorize-kill", action="store_true", default=S,
                        help="authorize killing the channel script JVM and "
                             "its guardian when pause-first stop is not enough")
    parser.add_argument("--authorize-kill-game", action="store_true", default=S,
                        help="also authorize killing Hearthstone.exe itself "
                             "(requires --authorize-kill to take effect)")
    parser.add_argument("--mode", default=S,
                        help="RC run mode (default CASUAL)")
    parser.add_argument("--slot", type=int, default=S,
                        help="RC deck slot 1..30 (default 3)")
    parser.add_argument("--strategy", default=S, help="RC strategy id")
    parser.add_argument("--require-run-config", action="store_true", default=S,
                        help="BLOCKED if mode/slot/strategy cannot be applied "
                             "(no --rc-control-script)")
    parser.add_argument("--evidence-json", default=S,
                        help="local Beta evidence JSON (exact-match gate)")
    parser.add_argument("--evidence-remote-path", default=S,
                        help="evidence JSON path on the laptop "
                             "(default: same as --evidence-json)")
    parser.add_argument("--no-evidence", action="store_true", default=S,
                        help="skip the evidence gate (operator choice)")
    parser.add_argument("--user-override-evidence", default=S, metavar="REASON",
                        help="explicit user override waiving ONLY the >=3 "
                             "games/markers evidence threshold (floor: >=1 "
                             "game, markers >= games); identity fields still "
                             "exact-match; reason is recorded in the report "
                             "and passed to the promote script")
    parser.add_argument("--manifest-json", default=S,
                        help="local Beta deployment-manifest.json to "
                             "cross-check / validate in dry-run")
    parser.add_argument("--rc-manifest-json", default=S,
                        help="local RC deployment-manifest.json to cross-check")
    parser.add_argument("--worktree", default=S,
                        help="laptop git worktree (HS_DEBUG_WORKTREE)")
    parser.add_argument("--project-root", default=S,
                        help="ProjectRoot for promote/build scripts "
                             "(default: worktree)")
    parser.add_argument("--promotion-worktree", default=S,
                        help="PromotionWorktree for the promote script "
                             "(default: worktree)")
    parser.add_argument("--beta-root", default=S,
                        help="Beta runtime root (HS_DEBUG_BETA_ROOT)")
    parser.add_argument("--rc-root", default=S,
                        help="RC runtime root (HS_DEBUG_RC_ROOT)")
    parser.add_argument("--stable-root", default=S,
                        help="Stable runtime root (HS_DEBUG_STABLE_ROOT)")
    parser.add_argument("--promote-script", default=S,
                        help="promote-beta-to-release-candidate.ps1 path "
                             "(default: <worktree>\\promote-beta-to-release-"
                             "candidate.ps1)")
    parser.add_argument("--build-script", default=S,
                        help="build-and-deploy.ps1 path "
                             "(default: <worktree>\\build-and-deploy.ps1)")
    parser.add_argument("--shortcut-root", default=S,
                        help="folder holding channel .lnk shortcuts "
                             "(HS_DEBUG_SHORTCUT_ROOT)")
    parser.add_argument("--beta-shortcut", default=S,
                        help="Beta shortcut file name")
    parser.add_argument("--rc-shortcut", default=S,
                        help="RC shortcut file name")
    parser.add_argument("--stable-shortcut", default=S,
                        help="Stable shortcut file name")
    parser.add_argument("--stable-shortcut-name", default=S,
                        help="Stable shortcut name passed to build script "
                             "(default: --stable-shortcut minus .lnk)")
    parser.add_argument("--stable-channel-name", default=S,
                        help="build-and-deploy -Channel value for Stable "
                             "(default: stable)")
    parser.add_argument("--launch-beta-command", default=S,
                        help="PowerShell command to launch Beta instead of "
                             "the shortcut")
    parser.add_argument("--launch-rc-command", default=S,
                        help="PowerShell command to launch RC instead of "
                             "the shortcut")
    parser.add_argument("--rc-branch", default=S,
                        help="RC branch name (default: release-candidate)")
    parser.add_argument("--main-branch", default=S,
                        help="main branch name (default: main)")
    parser.add_argument("--canonical-branches", default=S,
                        help="comma-separated extra branches never pruned")
    parser.add_argument("--git-remote", default=S,
                        help="git remote (default: origin)")
    parser.add_argument("--git-command", default=S,
                        help="git executable on the laptop (default: git)")
    parser.add_argument("--no-fetch", action="store_true", default=S,
                        help="skip git fetch / pull --ff-only")
    parser.add_argument("--push", action="store_true", default=S,
                        help="push main after Stable verification (opt-in)")
    parser.add_argument("--no-prune", action="store_true", default=S,
                        help="do not prune branches contained in main")
    parser.add_argument("--prune-remote", action="store_true", default=S,
                        help="also delete pruned branches on the remote")
    parser.add_argument("--test-command", default=S,
                        help="test command run in the worktree after merging "
                             "to main (HS_DEBUG_TEST_COMMAND)")
    parser.add_argument("--skip-tests", action="store_true", default=S,
                        help="skip the test gate (operator choice)")
    parser.add_argument("--skip-stable", action="store_true", default=S,
                        help="full: stop after RC verification, skip Stable")
    parser.add_argument("--skip-observe", action="store_true", default=S,
                        help="skip RC game observation and screenshot")
    parser.add_argument("--skip-screenshot", action="store_true", default=S,
                        help="skip the RC window screenshot")
    parser.add_argument("--no-restore-beta", action="store_true", default=S,
                        help="do not restore Beta at the end / on rollback")
    parser.add_argument("--no-auto-rollback", action="store_true", default=S,
                        help="do not auto-restore Beta after a failure")
    parser.add_argument("--allow-legacy-rc-upgrade", action="store_true",
                        default=S, help="pass -AllowLegacyRcUpgrade to the "
                        "promote script")
    parser.add_argument("--locks-dir", default=S,
                        help="local promotion lock directory")
    parser.add_argument("--lock-owner", default=S,
                        help="local lock owner identity "
                             "(default: user@host)")
    parser.add_argument("--timeout-minutes", type=float, default=S,
                        help="RC observe timeout in minutes (default 60)")
    parser.add_argument("--poll-seconds", type=float, default=S,
                        help="RC observe poll interval (default 30)")
    parser.add_argument("--launch-timeout-seconds", type=int, default=S,
                        help="channel launch timeout (default 120)")
    parser.add_argument("--command-timeout-seconds", type=int, default=S,
                        help="per-remote-command timeout (default 1800)")
    parser.add_argument("--report", default=S,
                        help="also write the JSON report to this local path")
    parser.add_argument("--ssh", default=S,
                        help="SSH wrapper command (HS_DEBUG_SSH, default: ssh)")
    parser.add_argument("--pwsh", default=S,
                        help="remote PowerShell 7 path (default: pwsh.exe)")
    parser.add_argument("--power-log", default=S,
                        help="Hearthstone Power.log path on the laptop "
                             "(HS_DEBUG_POWER_LOG)")
    parser.add_argument("--artifacts-dir", default=S,
                        help="capture request/result + PNG dir on the laptop "
                             "(HS_DEBUG_ARTIFACTS_DIR)")
    parser.add_argument("--capture-task", default=S,
                        help="interactive capture scheduled task "
                             "(default: HsDebugCapture)")
    parser.add_argument("--log-root", default=S,
                        help="Beta log root holding guardian-state.json "
                             "(HS_DEBUG_LOG_ROOT)")
    parser.add_argument("--beta-app-log", default=S,
                        help="Beta hs_script.log for the log-parity gate: "
                             "local file or laptop path "
                             "(HS_DEBUG_BETA_APP_LOG; optional, sets the "
                             "E2E/reasoning ratio limit)")
    parser.add_argument("--rc-app-log", default=S,
                        help="RC hs_script.log for the log-parity gate: "
                             "local file or laptop path "
                             "(HS_DEBUG_RC_APP_LOG; required for "
                             "preflight/beta-to-rc/rc-to-stable/full, "
                             "missing RC log blocks PASS/deploy)")
    parser.add_argument("--screenshot-reasoning-visible",
                        action="store_true", default=S,
                        help="attest screenshotReasoningVisible=true: you "
                             "viewed the RC UI screenshot and the card-play "
                             "reasoning panel is visible (not E2E flood). "
                             "Pass only after viewing it; without it the "
                             "log-parity gate BLOCKS PASS/Stable deploy")
    parser.add_argument("--beta-control-script", default=S,
                        help="Beta control bridge script "
                             "(default: beta-control.ps1 in the Beta root)")
    parser.add_argument("--rc-control-script", default=S,
                        help="RC control bridge script; without it "
                             "mode/slot/strategy are not applied")
    parser.add_argument("--expected-version", default=S,
                        help="require this Beta (rc-to-stable: RC) version")
    parser.add_argument("--expected-commit", default=S,
                        help="require this Beta (rc-to-stable: RC) commit")
    parser.add_argument("--expected-branch", default=S,
                        help="require this Beta (rc-to-stable: RC) branch")


def build_parser():
    parser = argparse.ArgumentParser(
        prog="promote.py",
        description="Hearthstone channel promotion: Beta -> RC -> Stable, "
                    "fail-closed. Dry-run is the DEFAULT (commands are "
                    "recorded in the JSON report, nothing executes); pass "
                    "--execute for live promotion. Processes are killed "
                    "only with --authorize-kill. Prints one structured "
                    "JSON report; exit 0 PASS, 2 FAIL, 3 BLOCKED.")
    _add_common_arguments(parser)
    sub = parser.add_subparsers(dest="command", metavar="COMMAND")
    help_text = {
        "preflight": "validate Beta identity + evidence + promote-script "
                     "preflight + RC log-parity gate; no mutation",
        "beta-to-rc": "deploy RC from verified Beta, observe >=3 RC games, "
                      "screenshot, restore Beta",
        "rc-to-stable": "merge verified RC commit to main, run tests, "
                        "deploy + verify Stable, prune contained branches, "
                        "restore Beta",
        "full": "beta-to-rc (incl. log-parity gate) then rc-to-stable in "
                "one run, then restore Beta",
        "rollback": "stop RC, relaunch Beta, verify; git history untouched",
    }
    for name in _COMMANDS:
        child = sub.add_parser(name, help=help_text[name],
                               description=help_text[name] + ". Dry-run by "
                               "default; --execute for live.")
        _add_common_arguments(child)
    return parser


def main(argv=None):
    """CLI entry point. Returns exit code 0 PASS / 2 FAIL / 3 BLOCKED
    (argparse usage errors exit 2 via SystemExit, --help exits 0)."""
    parser = build_parser()
    ns = parser.parse_args(argv)
    if not getattr(ns, "command", None):
        parser.print_help(sys.stderr)
        return EXIT_BLOCKED
    if getattr(ns, "execute", False) and getattr(ns, "dry_run_flag", False):
        parser.error("--execute and --dry-run are mutually exclusive")
    opts = resolve_options(ns)
    report = run_promotion(ns.command, opts)
    if opts.report:
        try:
            parent = os.path.dirname(os.path.abspath(opts.report))
            os.makedirs(parent, exist_ok=True)
            with open(opts.report, "w", encoding="utf-8") as fh:
                json.dump(report, fh, indent=2)
                fh.write("\n")
            report["reportPath"] = opts.report
        except OSError as exc:
            report["reportError"] = f"cannot write report {opts.report}: {exc}"
            if report["verdict"] == "PASS":
                report["verdict"] = "FAIL"
                report["exitCode"] = EXIT_FAIL
                report["error"] = report["reportError"]
    json.dump(report, sys.stdout, indent=2)
    sys.stdout.write("\n")
    return report["exitCode"]


if __name__ == "__main__":
    sys.exit(main())
