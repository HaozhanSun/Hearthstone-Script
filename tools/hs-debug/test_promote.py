#!/usr/bin/env python3
"""Offline tests for promote.py (Beta->RC->Stable promotion).

Spec under test:
  subcommands preflight, beta-to-rc, rc-to-stable, full, rollback;
  --dry-run, live requires --execute, --authorize-kill, --mode/--slot,
  --evidence-json, roots/worktree/locks flags, --report.
  Pure functions validate_manifest(m, channel) -> list of reasons,
  validate_evidence(ev, manifest) -> list, parse_version(deploymentId/appJar),
  plan_steps(cmd) -> list of names, prune_eligible(...).
  Structured JSON verdict PASS/FAIL/BLOCKED, exit 0/2/3.
  Fail-closed evidence: games>=3, markers>=3, exact source/artifact/hash.
  Log-parity gate (v986 lesson): RC reasoning>0,
  screenshotReasoningVisible=true, E2E/reasoning <= max(40, 3x Beta),
  SurrenderPolicy <=20/1k, missing RC log blocks; gate runs in
  preflight/beta-to-rc/rc-to-stable/full before PASS/Stable deploy;
  dry-run local logs evaluated, remote logs SKIPPED not-verified.
  Kill refused without --authorize-kill. Dry-run executes nothing.

Tolerant to exact internal names (getattr fallbacks, signature inspection,
help-driven CLI flag discovery); if the interface differs, tests fail with a
clear message instead of crashing collection. No live mutation: every CLI
run points roots/worktree/locks/report at a temp dir (when such flags exist)
and --execute is only ever invoked with those overrides in place, or
in-process with the runner/subprocess mocked out.

Run: python3 -m unittest test_promote -v
"""
import contextlib
import copy
import hashlib
import io
import inspect
import json
import os
import re
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
PROMOTE_PY = HERE / "promote.py"

try:
    import promote
    IMPORT_ERROR = None
except Exception as exc:  # missing / broken module: fail tests, not collection
    promote = None
    IMPORT_ERROR = f"{type(exc).__name__}: {exc}"

# ---------------------------------------------------------------- fixtures

COMMIT = "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2"  # 40 hex
OTHER_COMMIT = "f6e5d4c3b2a1f6e5d4c3b2a1f6e5d4c3b2a1f6e5"
BRANCH = "beta/mcts-root-decision-telemetry-20261129"
JAR_NAME = "hs-script_v4.16.985-local-20261218-153157PST.jar"
JAR_BYTES = b"fake-jar-bytes-for-promote-tests"
JAR_SHA = hashlib.sha256(JAR_BYTES).hexdigest()
VERSION = "4.16.985"
DEPLOYMENT_ID = JAR_NAME + "|" + COMMIT[:12]
PNG_BYTES = b"\x89PNG\r\n\x1a\n" + b"rest-of-png"


def manifest(channel="beta", **over):
    m = {
        "releaseChannel": channel,
        "sourceBranch": BRANCH,
        "sourceCommit": COMMIT,
        "promotionSourceCommit": COMMIT,
        "appJar": JAR_NAME,
        "appJarSha256": JAR_SHA,
        "deploymentId": DEPLOYMENT_ID,
        "version": VERSION,
    }
    m.update(over)
    return m


def evidence(screenshot="", **over):
    ev = {
        "status": "PASS",
        "releaseChannel": "beta",
        "sourceBranch": BRANCH,
        "sourceCommit": COMMIT,
        "artifactName": JAR_NAME,
        "artifactSha256": JAR_SHA,
        "deploymentId": DEPLOYMENT_ID,
        "gamesCompleted": 3,      # boundary: exactly the minimum
        "terminalMarkers": 3,     # boundary: exactly the minimum
        "scriptProcessStable": True,
        "finalScreenshotPath": screenshot,
    }
    ev.update(over)
    return ev


# ---------------------------------------------------------------- helpers

def require_promote(test):
    if promote is None:
        test.fail(f"promote.py missing or unimportable at {PROMOTE_PY}: "
                  f"{IMPORT_ERROR}")
    return promote


def get_fn(test, *names):
    mod = require_promote(test)
    for name in names:
        fn = getattr(mod, name, None)
        if callable(fn):
            return fn
    test.fail(f"promote.py exposes none of {names}; "
              f"public callables: {sorted(n for n in dir(mod) if not n.startswith('_'))}")


def as_reasons(test, result, what):
    """Normalize a validator return value to a list of reason strings."""
    if result is None:
        test.fail(f"{what} returned None; spec is a list of reasons ([] = valid)")
    if isinstance(result, bool):
        return [] if result else [f"{what} returned False"]
    if isinstance(result, str):
        return [result] if result.strip() else []
    if isinstance(result, dict):
        for key in ("reasons", "blockers", "errors", "problems"):
            if key in result:
                return as_reasons(test, result[key], what)
        if result.get("ok") is True or result.get("valid") is True:
            return []
        return [json.dumps(result, default=str)] if result else []
    if isinstance(result, (list, tuple, set)):
        out = []
        for item in result:
            if isinstance(item, dict):
                out.append(str(item.get("detail") or item.get("reason")
                               or item.get("code") or json.dumps(item, default=str)))
            else:
                out.append(str(item))
        return out
    test.fail(f"{what} returned {type(result).__name__} {result!r}; "
              "spec is a list of reasons")


def call_two(test, fn, first, second, first_names, what):
    """Call fn(a, b) in spec order, swapping only if parameter names say so."""
    try:
        params = [p.name.lower() for p in inspect.signature(fn).parameters.values()
                  if p.kind in (p.POSITIONAL_ONLY, p.POSITIONAL_OR_KEYWORD)]
    except (TypeError, ValueError):
        params = []
    if len(params) >= 2 and any(n in params[0] for n in first_names) \
            and not any(n in params[1] for n in first_names):
        return fn(second, first)
    return fn(first, second)


def validate_manifest(test, m, channel):
    fn = get_fn(test, "validate_manifest", "manifest_reasons",
                "check_manifest", "manifest_errors")
    return as_reasons(test, call_two(test, fn, m, channel,
                                     ("channel",), "validate_manifest"),
                      "validate_manifest")


def validate_evidence(test, ev, m):
    fn = get_fn(test, "validate_evidence", "evidence_reasons",
                "check_evidence", "evidence_errors")
    return as_reasons(test, call_two(test, fn, ev, m,
                                     ("manifest",), "validate_evidence"),
                      "validate_evidence")


def step_names(test, steps, what):
    if steps is None:
        test.fail(f"{what} returned None; spec is a list of step names")
    if isinstance(steps, dict):
        for key in ("steps", "plan", "actions"):
            if key in steps:
                steps = steps[key]
                break
    if isinstance(steps, (str, bytes)) or not hasattr(steps, "__iter__"):
        test.fail(f"{what} returned {type(steps).__name__} {steps!r}; "
                  "spec is a list of step names")
    names = []
    for step in steps:
        if isinstance(step, str):
            names.append(step)
        elif isinstance(step, dict):
            names.append(str(step.get("name") or step.get("id")
                             or step.get("step") or step.get("title")
                             or step.get("command") or step))
        elif isinstance(step, (list, tuple)) and step:
            names.append(str(step[0]))
        else:
            names.append(str(getattr(step, "name", None)
                             or getattr(step, "id", None)
                             or getattr(step, "step", None)
                             or getattr(step, "title", None) or step))
    return names


def plan(test, cmd):
    fn = get_fn(test, "plan_steps", "steps_for", "plan_for", "build_plan",
                "promotion_plan")
    try:
        steps = fn(cmd)
    except TypeError:
        if cmd != "full":
            raise
        steps = fn()  # a no-arg full-plan builder is an acceptable fallback
    return step_names(test, steps, f"plan_steps({cmd!r})"), steps


def find_step(names, *token_groups):
    """Index of first step containing all tokens of any group, else -1."""
    lowered = [n.lower() for n in names]
    for i, name in enumerate(lowered):
        if any(all(tok in name for tok in group) for group in token_groups):
            return i
    return -1


# ---------------------------------------------------------------- manifest

class ValidateManifestTest(unittest.TestCase):
    def test_good_beta_manifest_has_no_reasons(self):
        self.assertEqual(validate_manifest(self, manifest("beta"), "beta"), [])

    def test_good_rc_and_stable_manifests(self):
        for channel in ("release-candidate", "stable"):
            with self.subTest(channel=channel):
                self.assertEqual(
                    validate_manifest(self, manifest(channel), channel), [])

    def test_channel_mismatch_fails_closed(self):
        for m_channel, asked in (("beta", "stable"),
                                 ("beta", "release-candidate"),
                                 ("stable", "beta"),
                                 ("release-candidate", "beta")):
            with self.subTest(manifest=m_channel, asked=asked):
                reasons = validate_manifest(self, manifest(m_channel), asked)
                self.assertTrue(reasons, "channel mismatch must produce reasons")
                self.assertTrue(any("channel" in r.lower() for r in reasons),
                                f"reason should name the channel: {reasons}")

    def test_bad_commit_rejected(self):
        for bad in ("abc", COMMIT[:39], COMMIT + "0", "z" * 40, "", None):
            with self.subTest(commit=bad):
                reasons = validate_manifest(
                    self, manifest(sourceCommit=bad,
                                   promotionSourceCommit=bad), "beta")
                self.assertTrue(reasons)
                self.assertTrue(any("commit" in r.lower() for r in reasons),
                                f"reason should name the commit: {reasons}")

    def test_bad_hash_rejected(self):
        for bad in ("abc", JAR_SHA[:63], "z" * 64, "", None):
            with self.subTest(sha=bad):
                reasons = validate_manifest(
                    self, manifest(appJarSha256=bad), "beta")
                self.assertTrue(reasons)
                self.assertTrue(
                    any(t in r.lower() for r in reasons
                        for t in ("sha", "hash", "jar")),
                    f"reason should name the hash/jar: {reasons}")

    def test_missing_fields_rejected(self):
        for field in ("releaseChannel", "sourceBranch", "sourceCommit",
                      "appJar", "appJarSha256"):
            with self.subTest(missing=field):
                m = manifest()
                del m[field]
                if field == "sourceCommit":
                    m.pop("promotionSourceCommit", None)
                self.assertTrue(validate_manifest(self, m, "beta"),
                                f"manifest without {field} must not validate")

    def test_app_jar_must_be_local_name(self):
        for bad in ("../evil.jar", "sub/dir.jar", "sub\\dir.jar", ""):
            with self.subTest(appJar=bad):
                self.assertTrue(validate_manifest(
                    self, manifest(appJar=bad), "beta"))

    def test_empty_and_none_manifest_fail_closed(self):
        self.assertTrue(validate_manifest(self, {}, "beta"))
        # None must yield reasons, not crash / not silently pass.
        self.assertTrue(validate_manifest(self, None, "beta"))


# ---------------------------------------------------------------- evidence

class ValidateEvidenceTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.shot = str(Path(self.tmp.name) / "final.png")
        Path(self.shot).write_bytes(PNG_BYTES)

    def tearDown(self):
        self.tmp.cleanup()

    def good(self, **over):
        return evidence(self.shot, **over)

    def test_good_evidence_at_boundary_has_no_reasons(self):
        # games == 3 and markers == 3 is exactly enough.
        self.assertEqual(validate_evidence(self, self.good(), manifest()), [])

    def test_more_games_also_pass(self):
        ev = self.good(gamesCompleted=5, terminalMarkers=9)
        self.assertEqual(validate_evidence(self, ev, manifest()), [])

    def test_too_few_games_or_markers_fail_closed(self):
        for over in ({"gamesCompleted": 2}, {"gamesCompleted": 0},
                     {"terminalMarkers": 2}, {"terminalMarkers": 0},
                     {"gamesCompleted": 2, "terminalMarkers": 2}):
            with self.subTest(**over):
                reasons = validate_evidence(self, self.good(**over), manifest())
                self.assertTrue(reasons, f"{over} must not validate")
        for field in ("gamesCompleted", "terminalMarkers"):
            with self.subTest(missing=field):
                ev = self.good()
                del ev[field]
                self.assertTrue(validate_evidence(self, ev, manifest()))

    def test_non_pass_status_and_unstable_process_rejected(self):
        for over in ({"status": "FAIL"}, {"status": "BLOCKED"},
                     {"status": ""}, {"scriptProcessStable": False}):
            with self.subTest(**over):
                self.assertTrue(validate_evidence(
                    self, self.good(**over), manifest()))
        for field in ("status", "scriptProcessStable"):
            with self.subTest(missing=field):
                ev = self.good()
                del ev[field]
                self.assertTrue(validate_evidence(self, ev, manifest()))

    def test_exact_source_artifact_hash_required(self):
        cases = {
            "sourceCommit": OTHER_COMMIT,
            "sourceBranch": "beta/some-other-branch",
            "artifactName": "hs-script_v4.16.986-local-20261218-153157PST.jar",
            "artifactSha256": "0" * 64,
            "releaseChannel": "stable",
        }
        for field, bad in cases.items():
            with self.subTest(mismatch=field):
                reasons = validate_evidence(
                    self, self.good(**{field: bad}), manifest())
                self.assertTrue(reasons, f"evidence {field} mismatch must fail")

    def test_prefix_is_not_exact_match(self):
        # Truncated commit / hash must not pass as an exact match.
        for over in ({"sourceCommit": COMMIT[:12]},
                     {"artifactSha256": JAR_SHA[:16]},
                     {"artifactName": JAR_NAME[:-4]}):
            with self.subTest(**over):
                self.assertTrue(validate_evidence(
                    self, self.good(**over), manifest()))

    def test_evidence_against_wrong_manifest_rejected(self):
        other = manifest(sourceCommit=OTHER_COMMIT,
                         promotionSourceCommit=OTHER_COMMIT)
        self.assertTrue(validate_evidence(self, self.good(), other))

    def test_empty_evidence_fail_closed(self):
        self.assertTrue(validate_evidence(self, {}, manifest()))
        self.assertTrue(validate_evidence(self, None, manifest()))


class UserOverrideEvidenceTest(unittest.TestCase):
    """Explicit user override: waives only the >=3 count threshold."""

    def setUp(self):
        require_promote(self)
        self.tmp = tempfile.TemporaryDirectory()
        self.shot = str(Path(self.tmp.name) / "final.png")
        Path(self.shot).write_bytes(PNG_BYTES)

    def tearDown(self):
        self.tmp.cleanup()

    def good(self, **over):
        return evidence(self.shot, **over)

    def test_two_games_pass_only_with_explicit_reason(self):
        ev = self.good(gamesCompleted=2, terminalMarkers=2)
        self.assertTrue(promote.validate_evidence(ev, manifest()))
        self.assertTrue(promote.validate_evidence(ev, manifest(), ""))
        self.assertTrue(promote.validate_evidence(ev, manifest(), "   "))
        self.assertEqual(
            promote.validate_evidence(ev, manifest(), "user: 2 games parity OK"),
            [])

    def test_override_floor_is_one_game_markers_ge_games(self):
        for over in ({"gamesCompleted": 0, "terminalMarkers": 0},
                     {"gamesCompleted": 2, "terminalMarkers": 1},
                     {"gamesCompleted": "2", "terminalMarkers": 2}):
            with self.subTest(**over):
                self.assertTrue(promote.validate_evidence(
                    self.good(**over), manifest(), "user override"))

    def test_override_never_waives_identity(self):
        for over in ({"sourceCommit": OTHER_COMMIT},
                     {"artifactSha256": "0" * 64},
                     {"status": "FAIL"},
                     {"scriptProcessStable": False},
                     {"finalScreenshotPath": ""}):
            with self.subTest(**over):
                ev = self.good(gamesCompleted=2, terminalMarkers=2, **over)
                self.assertTrue(promote.validate_evidence(
                    ev, manifest(), "user override"))

    def test_override_record_applied_only_when_threshold_waived(self):
        rec = promote.evidence_override_record(
            self.good(gamesCompleted=2, terminalMarkers=2), " user said ok ")
        self.assertTrue(rec["userOverride"])
        self.assertTrue(rec["applied"])
        self.assertEqual(rec["reason"], "user said ok")
        self.assertEqual(rec["gamesCompleted"], 2)
        full = promote.evidence_override_record(self.good(), "user said ok")
        self.assertFalse(full["applied"])
        self.assertIsNone(promote.evidence_override_record(self.good(), ""))
        self.assertIsNone(promote.evidence_override_record(self.good(), None))

    def test_override_config_fail_closed(self):
        base = dict(beta_root="B", rc_root="R", worktree="W",
                    rc_app_log="rc.log", evidence_json="ev.json")
        ok = promote.Options(user_override_evidence="user ok", **base)
        self.assertFalse(any("user-override" in m for m in
                             promote.config_missing("beta-to-rc", ok)))
        for opts, cmd in (
                (promote.Options(user_override_evidence="  ", **base),
                 "beta-to-rc"),
                (promote.Options(user_override_evidence="user ok",
                                 no_evidence=True, **base), "beta-to-rc"),
                (promote.Options(user_override_evidence="user ok",
                                 stable_root="S", **base), "rc-to-stable")):
            with self.subTest(cmd=cmd, opts=opts.user_override_evidence):
                self.assertTrue(any("user-override" in m for m in
                                    promote.config_missing(cmd, opts)))

    def test_override_recorded_in_report_and_promote_params(self):
        ev_path = Path(self.tmp.name) / "evidence.json"
        ev_path.write_text(json.dumps(
            self.good(gamesCompleted=2, terminalMarkers=2)))
        beta_log = Path(self.tmp.name) / "beta.log"
        rc_log = Path(self.tmp.name) / "rc.log"
        beta_log.write_text(GOOD_RC_LOG)
        rc_log.write_text(GOOD_RC_LOG)
        opts = promote.Options(
            beta_root="C:\\beta", rc_root="C:\\rc", worktree="D:\\wt",
            shortcut_root="C:\\Desktop", power_log="D:\\Power.log",
            artifacts_dir="D:\\art", evidence_json=str(ev_path),
            beta_app_log=str(beta_log), rc_app_log=str(rc_log),
            screenshot_reasoning_visible=True,
            locks_dir=str(Path(self.tmp.name) / "locks"),
            lock_owner="test-override",
            user_override_evidence="user: accept 2-game parity")
        report = promote.run_promotion("preflight", opts)
        self.assertEqual(report["verdict"], "PASS", report.get("error"))
        self.assertTrue(report["evidenceOverride"]["applied"])
        self.assertEqual(report["evidenceOverride"]["reason"],
                         "user: accept 2-game parity")
        self.assertTrue(any("USER_OVERRIDE" in (s.get("message") or "")
                            for s in report["steps"]))
        promoter = promote.Promoter("beta-to-rc", opts,
                                    promote.DryRunRunner())
        self.assertIn("-UserOverrideEvidenceReason 'user: accept 2-game parity'",
                      promoter._promote_params(preflight_only=True))


# ---------------------------------------------------------------- version

class ParseVersionTest(unittest.TestCase):
    def parse(self, value):
        fn = get_fn(self, "parse_version", "version_from",
                    "extract_version", "deployment_version")
        return fn(value)

    @staticmethod
    def normalize(result):
        if result is None:
            return ""
        if isinstance(result, dict):
            for key in ("version", "appVersion", "releaseVersion"):
                if result.get(key):
                    return str(result[key]).lstrip("vV")
            parts = [result.get(k) for k in ("major", "minor", "patch")]
            if all(p is not None for p in parts):
                return ".".join(str(p) for p in parts)
            return json.dumps(result, default=str)
        if isinstance(result, (list, tuple)):
            return ".".join(str(p) for p in result)
        return str(result).strip().lstrip("vV")

    def test_parse_from_deployment_id(self):
        self.assertEqual(self.normalize(self.parse(DEPLOYMENT_ID)), VERSION)

    def test_parse_from_app_jar(self):
        self.assertEqual(self.normalize(self.parse(JAR_NAME)), VERSION)

    def test_parse_distinguishes_versions(self):
        other = JAR_NAME.replace(VERSION, "4.16.986")
        self.assertEqual(self.normalize(self.parse(other)), "4.16.986")
        self.assertNotEqual(self.normalize(self.parse(other)),
                            self.normalize(self.parse(JAR_NAME)))

    def test_unparseable_input_fabricates_nothing(self):
        for bad in ("", "no-version-here", "hs-script.jar", None):
            with self.subTest(value=bad):
                try:
                    result = self.parse(bad)
                except (ValueError, TypeError, AttributeError):
                    continue  # raising on garbage is fail-closed
                self.assertIn(self.normalize(result), ("", "None"),
                              f"parse_version({bad!r}) invented {result!r}")


# ---------------------------------------------------------------- plan

class PlanStepsTest(unittest.TestCase):
    BETA_TO_RC = (("beta", "rc"), ("beta", "release-candidate"),
                  ("promote-beta",), ("beta-to-rc",),
                  ("deploy-rc",), ("promote-rc",))
    RC_TO_STABLE = (("rc", "stable"), ("release-candidate", "stable"),
                    ("rc-to-stable",), ("merge", "main"), ("promote", "stable"),
                    ("deploy-stable",), ("merge-to-main",))
    RESTORE = (("restore",), ("launch-beta",), ("relaunch-beta",),
               ("restore-beta",))

    def test_each_subcommand_has_a_plan(self):
        for cmd in ("preflight", "beta-to-rc", "rc-to-stable", "full",
                    "rollback"):
            with self.subTest(cmd=cmd):
                names, _ = plan(self, cmd)
                self.assertTrue(names, f"plan_steps({cmd!r}) is empty")

    def test_full_order_beta_then_rc_then_stable_and_restore(self):
        names, _ = plan(self, "full")
        beta = find_step(names, *self.BETA_TO_RC)
        stable = find_step(names, *self.RC_TO_STABLE)
        restore = find_step(names, *self.RESTORE)
        self.assertGreaterEqual(beta, 0, f"no beta->rc step in {names}")
        self.assertGreaterEqual(stable, 0, f"no rc->stable step in {names}")
        self.assertGreaterEqual(restore, 0, f"no restore step in {names}")
        self.assertLess(beta, stable,
                        f"beta->rc must precede rc->stable: {names}")
        self.assertLess(beta, restore,
                        f"restore must come after beta->rc starts: {names}")

    def test_beta_to_rc_plan_does_not_promote_stable(self):
        names, _ = plan(self, "beta-to-rc")
        self.assertGreaterEqual(find_step(names, *self.BETA_TO_RC), 0,
                                f"no beta->rc step in {names}")
        self.assertEqual(find_step(names, ("rc-to-stable",),
                                   ("promote", "stable"),
                                   ("deploy-stable",),
                                   ("merge", "main")), -1,
                         f"beta-to-rc must not touch stable: {names}")

    def test_rc_to_stable_plan_does_not_promote_beta(self):
        names, _ = plan(self, "rc-to-stable")
        self.assertGreaterEqual(find_step(names, *self.RC_TO_STABLE), 0,
                                f"no rc->stable step in {names}")
        self.assertEqual(find_step(names, ("beta-to-rc",),
                                   ("deploy-rc",),
                                   ("promote-beta",)), -1,
                         f"rc-to-stable must not redo beta->rc: {names}")

    def test_rollback_plan_restores(self):
        names, _ = plan(self, "rollback")
        restore = find_step(names, *self.RESTORE)
        self.assertGreaterEqual(restore, 0, f"no restore step in {names}")
        verify = find_step(names, ("verify",), ("observe",), ("check",))
        if verify >= 0 and verify != restore:
            self.assertLess(restore, verify,
                            f"restore should precede verification: {names}")

    def test_preflight_plan_is_not_mutating(self):
        names, raw = plan(self, "preflight")
        self.assertTrue(names)
        # If steps expose a mutating flag, preflight may at most claim its
        # lock; deploy/kill/launch/merge steps must never be mutating here.
        if isinstance(raw, (list, tuple)):
            for step, name in zip(raw, names):
                flag = None
                if isinstance(step, dict):
                    flag = step.get("mutating", step.get("mutates"))
                else:
                    flag = getattr(step, "mutating", getattr(step, "mutates", None))
                if flag and "lock" not in name.lower():
                    self.fail(f"preflight step {step!r} is mutating")

    def test_unknown_command_has_no_plan(self):
        fn = get_fn(self, "plan_steps", "steps_for", "plan_for",
                    "build_plan", "promotion_plan")
        try:
            steps = fn("definitely-not-a-command")
        except (ValueError, KeyError, TypeError):
            return  # refusing unknown commands is correct
        self.assertFalse(steps,
                         f"unknown command produced a plan: {steps!r}")


# ---------------------------------------------------------------- prune

CANONICAL = {"main", "master", BRANCH, "release-candidate", "rc", "beta"}


def prune_result(test, branch, contained):
    fn = get_fn(test, "prune_eligible", "is_prune_eligible", "can_prune",
                "branch_prune_eligible", "eligible_for_prune")
    info = {"name": branch, "branch": branch,
            "contained": contained, "containedInCanon": contained,
            "contained_in_canon": contained, "merged": contained,
            "canonical": branch in CANONICAL,
            "isCanonical": branch in CANONICAL,
            "head": COMMIT, "parent": COMMIT}
    candidates = []
    try:
        params = [p for p in inspect.signature(fn).parameters.values()
                  if p.kind in (p.POSITIONAL_ONLY, p.POSITIONAL_OR_KEYWORD,
                                p.KEYWORD_ONLY)]
    except (TypeError, ValueError):
        params = []
    if params:
        args, kwargs, ok = [], {}, True
        plural = bool(params) and params[0].name.lower() in (
            "branches", "branch_names", "refs", "candidates")
        for p in params:
            name = p.name.lower()
            if plural and name in ("branches", "branch_names", "refs",
                                   "candidates"):
                value = [branch] if branch else []
            elif "contain" in name or "merged" in name or "ancestor" in name \
                    or "cherry" in name:
                # Collection-style signature: contained is a set of names.
                value = ({branch} if contained and branch else set()) \
                    if plural else contained
            elif name in ("is_canonical", "canonical", "protected", "keep"):
                value = set(CANONICAL) if plural else branch in CANONICAL
            elif "canonical" in name or "protected" in name or "keep" in name:
                value = sorted(CANONICAL)
            elif name in ("branch_info", "info", "entry", "record", "br",
                          "branch_record"):
                value = info
            elif name in ("branch", "name", "branch_name", "ref", "branch_ref"):
                value = branch
            elif "beta_branch" in name:
                value = BRANCH
            elif "canon" in name or name in ("head", "parent", "commit"):
                value = COMMIT
            elif any(t in name for t in ("current", "checked", "in_use",
                                         "worktree", "active", "locked")):
                value = False
            elif p.default is not inspect.Parameter.empty:
                continue
            else:
                ok = False
                break
            if p.kind == p.KEYWORD_ONLY:
                kwargs[p.name] = value
            else:
                args.append(value)
        if ok and (args or kwargs):
            candidates.append((tuple(args), kwargs))
    candidates += [((info,), {}), ((branch, contained), {}),
                   ((branch, contained, sorted(CANONICAL)), {}),
                   ((info, COMMIT), {}), ((branch,), {})]
    errors = []
    for args, kwargs in candidates:
        try:
            return fn(*args, **kwargs)
        except TypeError as exc:
            errors.append(f"{args!r} {kwargs!r}: {exc}")
    test.fail(f"could not call prune_eligible({branch!r}, contained="
              f"{contained}) with any tolerant signature; tried: {errors}")


def as_eligible(test, result, branch=None):
    if isinstance(result, bool):
        return result
    if isinstance(result, (list, tuple)):
        if result and isinstance(result[0], bool):
            return result[0]  # (eligible, reason) pair
        # Collection-style: list/set of the branch names eligible to prune.
        names = [str(x.get("name") or x.get("branch") or x)
                 if isinstance(x, dict) else str(x) for x in result]
        return branch in names if branch is not None else bool(names)
    if isinstance(result, (set, frozenset)):
        return branch in result if branch is not None else bool(result)
    if isinstance(result, dict):
        for key in ("eligible", "prune", "canPrune", "can_prune", "ok"):
            if key in result:
                return bool(result[key])
        action = str(result.get("action", "")).lower()
        if action:
            return action.startswith("prune") or "delete" in action
    if isinstance(result, str):
        low = result.lower()
        if low.startswith(("prune", "delete")):
            return True
        if low.startswith(("keep", "do-not", "retain")):
            return False
    test.fail(f"prune_eligible returned uninterpretable {result!r}")


class PruneEligibleTest(unittest.TestCase):
    def eligible(self, branch, contained):
        return as_eligible(self, prune_result(self, branch, contained), branch)

    def test_contained_noncanonical_branch_is_eligible(self):
        self.assertTrue(self.eligible("codex/old-topic", True))

    def test_uncontained_branch_is_never_eligible(self):
        self.assertFalse(self.eligible("codex/unmerged-topic", False))

    def test_canonical_branch_is_never_eligible_even_if_contained(self):
        self.assertFalse(self.eligible("main", True))

    def test_beta_branch_is_never_eligible_even_if_contained(self):
        self.assertFalse(self.eligible(BRANCH, True))

    def test_empty_branch_name_is_not_eligible(self):
        self.assertFalse(self.eligible("", True))


# ---------------------------------------------------------------- CLI

def flag_in_help(flag, help_text):
    """Exact flag match: --manifest must not match --manifest-json."""
    return re.search(re.escape(flag) + r"(?![\w-])", help_text) is not None


EXIT_FOR_VERDICT = {"PASS": 0, "FAIL": 2, "BLOCKED": 3}
SUBCOMMANDS = ("preflight", "beta-to-rc", "rc-to-stable", "full", "rollback")


class CliFixture:
    """Temp roots/worktree/locks/evidence/manifests; snapshot for mutation."""

    def __init__(self, test):
        self.tmp = tempfile.TemporaryDirectory()
        test.addCleanup(self.tmp.cleanup)
        root = Path(self.tmp.name)
        self.root = root
        self.roots = {}
        for channel, dirname in (("beta", "beta"),
                                 ("release-candidate", "rc"),
                                 ("stable", "stable")):
            d = root / dirname
            d.mkdir(parents=True)
            (d / "deployment-manifest.json").write_text(
                json.dumps(manifest(channel), indent=2))
            (d / JAR_NAME).write_bytes(JAR_BYTES)
            self.roots[channel] = d
        self.worktree = root / "worktree"
        self.worktree.mkdir()
        (self.worktree / "README.txt").write_text("fixture worktree\n")
        for script in ("promote-beta-to-release-candidate.ps1",
                       "build-and-deploy.ps1"):
            (self.worktree / script).write_text("# fixture script\n")
        self.shortcuts = root / "shortcuts"
        self.shortcuts.mkdir()
        for name in ("Beta.lnk", "RC.lnk", "Stable.lnk"):
            (self.shortcuts / name).write_bytes(b"fixture shortcut")
        self.artifacts = root / "artifacts"
        self.artifacts.mkdir()
        self.power_log = root / "Power.log"
        self.power_log.write_text(
            "\n".join("PLAYSTATE=WON" for _ in range(3)) + "\n")
        self.locks = root / "locks"
        self.locks.mkdir()
        (root / "locks.json").write_text("[]")
        self.beta_app_log = root / "beta-hs_script.log"
        self.beta_app_log.write_text(
            "currentSessionReady=true\n"
            + "MCTS_DECISION_EXPLANATION play\n" * 10
            + "E2E_MARKER\n" * 20)
        self.rc_app_log = root / "rc-hs_script.log"
        self.rc_app_log.write_text(
            "currentSessionReady=true\n"
            + "MCTS_DECISION_EXPLANATION play\n" * 10
            + "E2E_MARKER\n" * 20)
        self.shot = root / "final.png"
        self.shot.write_bytes(PNG_BYTES)
        self.evidence_path = root / "evidence.json"
        self.write_evidence(evidence(str(self.shot)))
        self.report = root / "out" / "promote-report.json"

    def write_evidence(self, ev):
        self.evidence_path.write_text(json.dumps(ev, indent=2))

    def env(self):
        # Scrub any real HS_* config so a test can never reach live roots;
        # ssh is /bin/false so even a refused --execute cannot go remote.
        env = {k: v for k, v in os.environ.items()
               if not k.startswith(("HS_DEBUG_", "HS_PROMOTE_"))}
        env.update({
            "HS_DEBUG_BETA_ROOT": str(self.roots["beta"]),
            "HS_DEBUG_RC_ROOT": str(self.roots["release-candidate"]),
            "HS_DEBUG_STABLE_ROOT": str(self.roots["stable"]),
            "HS_DEBUG_WORKTREE": str(self.worktree),
            "HS_DEBUG_SHORTCUT_ROOT": str(self.shortcuts),
            "HS_DEBUG_POWER_LOG": str(self.power_log),
            "HS_DEBUG_ARTIFACTS_DIR": str(self.artifacts),
            "HS_DEBUG_LOG_ROOT": str(self.roots["beta"]),
            "HS_DEBUG_BETA_APP_LOG": str(self.beta_app_log),
            "HS_DEBUG_RC_APP_LOG": str(self.rc_app_log),
            "HS_DEBUG_SCREENSHOT_REASONING_VISIBLE": "1",
            "HS_DEBUG_TEST_COMMAND": "true",
            "HS_DEBUG_SSH": "/bin/false",
            "HS_PROMOTE_BETA_ROOT": str(self.roots["beta"]),
            "HS_PROMOTE_RC_ROOT": str(self.roots["release-candidate"]),
            "HS_PROMOTE_STABLE_ROOT": str(self.roots["stable"]),
            "HS_PROMOTE_WORKTREE": str(self.worktree),
            "HS_PROMOTE_LOCKS": str(self.locks),
            "HS_PROMOTE_EVIDENCE_JSON": str(self.evidence_path),
        })
        return env

    def flag_values(self):
        beta = str(self.roots["beta"])
        rc = str(self.roots["release-candidate"])
        stable = str(self.roots["stable"])
        return {
            "--evidence-json": str(self.evidence_path),
            "--evidence": str(self.evidence_path),
            "--verification-evidence": str(self.evidence_path),
            "--verification-evidence-path": str(self.evidence_path),
            "--report": str(self.report),
            "--report-json": str(self.report),
            "--out": str(self.report),
            "--output": str(self.report),
            "--beta-root": beta, "--rc-root": rc,
            "--release-candidate-root": rc, "--stable-root": stable,
            "--root": str(self.root), "--runtime-root": str(self.root),
            "--roots": str(self.root),
            "--beta-manifest": str(self.roots["beta"] / "deployment-manifest.json"),
            "--manifest": str(self.roots["beta"] / "deployment-manifest.json"),
            "--rc-manifest": str(self.roots["release-candidate"] / "deployment-manifest.json"),
            "--stable-manifest": str(self.roots["stable"] / "deployment-manifest.json"),
            "--worktree": str(self.worktree),
            "--promotion-worktree": str(self.worktree),
            "--repo": str(self.worktree), "--repo-root": str(self.worktree),
            "--git-root": str(self.worktree),
            "--locks": str(self.locks), "--lock-dir": str(self.locks),
            "--locks-dir": str(self.locks), "--lock-root": str(self.locks),
            "--locks-root": str(self.locks),
            "--locks-json": str(self.root / "locks.json"),
            "--lock-file": str(self.root / "locks.json"),
            "--manifest-json": str(
                self.roots["beta"] / "deployment-manifest.json"),
            "--rc-manifest-json": str(
                self.roots["release-candidate"] / "deployment-manifest.json"),
            "--project-root": str(self.worktree),
            "--shortcut-root": str(self.shortcuts),
            "--power-log": str(self.power_log),
            "--artifacts-dir": str(self.artifacts),
            "--log-root": str(self.roots["beta"]),
            "--beta-app-log": str(self.beta_app_log),
            "--rc-app-log": str(self.rc_app_log),
            "--promote-script": str(
                self.worktree / "promote-beta-to-release-candidate.ps1"),
            "--build-script": str(self.worktree / "build-and-deploy.ps1"),
            "--test-command": "true",
            "--ssh": "/bin/false",
            "--mode": "CASUAL", "--slot": "3",
        }

    def snapshot(self):
        snap = {}
        for path in sorted(self.root.rglob("*")):
            if path.is_file() and "__pycache__" not in path.parts \
                    and path != self.report:
                snap[str(path.relative_to(self.root))] = \
                    hashlib.sha256(path.read_bytes()).hexdigest()
        return snap


class CliTest(unittest.TestCase):
    def setUp(self):
        if not PROMOTE_PY.is_file():
            self.fail(f"promote.py missing at {PROMOTE_PY} ({IMPORT_ERROR})")
        self.fx = CliFixture(self)
        self._help_cache = {}

    # -- plumbing ------------------------------------------------------
    def run_cli(self, argv, timeout=25, env_overrides=None):
        env = self.fx.env()
        for key, value in (env_overrides or {}).items():
            if value is None:
                env.pop(key, None)
            else:
                env[key] = value
        try:
            return subprocess.run(
                [sys.executable, str(PROMOTE_PY), *argv],
                capture_output=True, text=True, timeout=timeout,
                cwd=str(self.fx.root), env=env)
        except subprocess.TimeoutExpired:
            self.fail(f"promote.py {argv} timed out after {timeout}s "
                      "(dry-run/preflight must not block on live hosts)")

    def help_text(self, cmd=None):
        if cmd not in self._help_cache:
            argv = ([cmd] if cmd else []) + ["--help"]
            proc = self.run_cli(argv)
            self._help_cache[cmd] = (proc.returncode,
                                     proc.stdout + proc.stderr)
        return self._help_cache[cmd]

    def fixture_args(self, cmd):
        """Flags from the spec that this subcommand's --help actually offers,
        each pointed at the temp fixture. Returns (args, flags_used)."""
        _, text = self.help_text(cmd)
        args, used = [], []
        for flag, value in self.fx.flag_values().items():
            if flag_in_help(flag, text):
                args += [flag, value]
                used.append(flag)
        return args, used

    def verdict_of(self, proc):
        """(verdict, report_dict) from --report file, else stdout JSON."""
        report = None
        if self.fx.report.is_file():
            try:
                report = json.loads(self.fx.report.read_text())
            except json.JSONDecodeError as exc:
                self.fail(f"--report file is not valid JSON: {exc}")
        if report is None and proc.stdout.strip():
            try:
                report = json.loads(proc.stdout)
            except json.JSONDecodeError:
                report = None
        if not isinstance(report, dict):
            self.fail("no structured JSON report found (--report file or "
                      f"stdout); exit={proc.returncode} "
                      f"stdout={proc.stdout[:500]!r} stderr={proc.stderr[:500]!r}")
        verdict = None
        for key in ("verdict", "status", "result", "outcome"):
            value = report.get(key)
            if isinstance(value, str) and value.upper() in EXIT_FOR_VERDICT:
                verdict = value.upper()
                break
        if verdict is None and isinstance(report.get("summary"), dict):
            for key in ("verdict", "status", "result", "outcome"):
                value = report["summary"].get(key)
                if isinstance(value, str) and value.upper() in EXIT_FOR_VERDICT:
                    verdict = value.upper()
                    break
        self.assertIsNotNone(
            verdict, f"report JSON has no PASS/FAIL/BLOCKED verdict: {report}")
        self.assertEqual(
            proc.returncode, EXIT_FOR_VERDICT[verdict],
            f"verdict {verdict} must exit {EXIT_FOR_VERDICT[verdict]}, "
            f"got {proc.returncode}; report={report}")
        return verdict, report

    def assert_no_mutation(self, before, what):
        self.assertEqual(self.fx.snapshot(), before,
                         f"{what} mutated fixture files (dry-run / refused "
                         "runs must execute nothing)")

    # -- help / interface ----------------------------------------------
    def test_top_level_help_lists_subcommands(self):
        rc, text = self.help_text()
        self.assertEqual(rc, 0, f"--help exited {rc}: {text[:500]}")
        for cmd in SUBCOMMANDS:
            self.assertIn(cmd, text, f"--help does not mention {cmd!r}")

    def test_subcommand_help_and_spec_flags(self):
        combined = self.help_text()[1]
        for cmd in SUBCOMMANDS:
            with self.subTest(cmd=cmd):
                rc, text = self.help_text(cmd)
                self.assertEqual(rc, 0, f"{cmd} --help exited {rc}")
                combined += text
        for flag in ("--dry-run", "--execute", "--authorize-kill",
                     "--mode", "--slot", "--evidence-json", "--report"):
            self.assertIn(flag, combined,
                          f"no help text mentions spec flag {flag}")
        root_flags = [f for f in self.fx.flag_values()
                      if "root" in f or "worktree" in f or "lock" in f]
        self.assertTrue(any(flag_in_help(f, combined) for f in root_flags),
                        "no roots/worktree/locks override flag in help; "
                        "tests/live runs cannot be pointed at fixtures")

    def test_unknown_subcommand_rejected(self):
        proc = self.run_cli(["definitely-not-a-command"])
        self.assertNotEqual(proc.returncode, 0)

    # -- dry-run ---------------------------------------------------------
    def test_dry_run_full_good_fixtures_passes_and_mutates_nothing(self):
        args, used = self.fixture_args("full")
        self.assertIn("--evidence-json", used,
                      "full --help offers no --evidence-json flag")
        before = self.fx.snapshot()
        proc = self.run_cli(["full", "--dry-run", *args])
        verdict, report = self.verdict_of(proc)
        self.assertEqual(
            verdict, "PASS",
            f"dry-run full with exact-match PASS evidence and matching "
            f"manifests should PASS, got {verdict}: {report}")
        if "--report" in used:
            self.assertTrue(self.fx.report.is_file(),
                            "--report path was not written")
        steps = None
        for key in ("steps", "plan", "actions"):
            if isinstance(report.get(key), list) and report[key]:
                steps = report[key]
                break
        self.assertIsNotNone(steps,
                             f"dry-run report has no step plan: {report}")
        names = step_names(self, steps, "dry-run report steps")
        beta = find_step(names, *PlanStepsTest.BETA_TO_RC)
        stable = find_step(names, *PlanStepsTest.RC_TO_STABLE)
        self.assertGreaterEqual(beta, 0, f"no beta->rc step in report {names}")
        self.assertGreaterEqual(stable, 0, f"no rc->stable step in {names}")
        self.assertLess(beta, stable, f"plan order wrong: {names}")
        for key in ("dry_run", "dryRun", "dry-run"):
            if key in report:
                self.assertTrue(report[key], f"report {key} should be true")
        self.assert_no_mutation(before, "dry-run full")

    def test_dry_run_bad_evidence_fails_closed(self):
        for over in ({"gamesCompleted": 2}, {"terminalMarkers": 1},
                     {"artifactSha256": "0" * 64},
                     {"sourceCommit": OTHER_COMMIT}, {"status": "FAIL"}):
            with self.subTest(**over):
                self.fx.write_evidence(
                    evidence(str(self.fx.shot), **over))
                if self.fx.report.exists():
                    self.fx.report.unlink()
                args, _ = self.fixture_args("full")
                before = self.fx.snapshot()
                proc = self.run_cli(["full", "--dry-run", *args])
                verdict, report = self.verdict_of(proc)
                self.assertIn(verdict, ("FAIL", "BLOCKED"),
                              f"bad evidence {over} must not PASS: {report}")
                self.assert_no_mutation(before, "dry-run with bad evidence")

    def test_dry_run_each_subcommand_reports_json(self):
        for cmd in SUBCOMMANDS:
            with self.subTest(cmd=cmd):
                if self.fx.report.exists():
                    self.fx.report.unlink()
                args, _ = self.fixture_args(cmd)
                before = self.fx.snapshot()
                proc = self.run_cli([cmd, "--dry-run", *args])
                self.verdict_of(proc)  # verdict/exit mapping must hold
                self.assert_no_mutation(before, f"dry-run {cmd}")

    def test_preflight_is_read_only_and_reports_json(self):
        args, _ = self.fixture_args("preflight")
        before = self.fx.snapshot()
        proc = self.run_cli(["preflight", *args])
        self.verdict_of(proc)
        self.assert_no_mutation(before, "preflight")

    # -- authorization gates ---------------------------------------------
    def test_without_execute_nothing_runs_live(self):
        # Live requires --execute: with neither flag the run must be a
        # dry-run (recorded commands only) or an outright refusal -- never
        # a live execution.
        for cmd in ("full", "beta-to-rc", "rollback"):
            with self.subTest(cmd=cmd):
                if self.fx.report.exists():
                    self.fx.report.unlink()
                args, used = self.fixture_args(cmd)
                if not any("root" in f or "worktree" in f for f in used):
                    self.fail(f"{cmd} has no roots/worktree override flag; "
                              "refusing to invoke it against live defaults")
                before = self.fx.snapshot()
                proc = self.run_cli([cmd, *args])  # no --dry-run, no --execute
                verdict, report = self.verdict_of(proc)
                dry = next((report[k] for k in ("dryRun", "dry_run", "dry-run")
                            if k in report), None)
                if dry is not None:
                    self.assertTrue(
                        dry, f"{cmd} without --execute reported dryRun="
                             f"{dry!r} (live!): {report}")
                else:
                    self.assertIn(
                        verdict, ("FAIL", "BLOCKED"),
                        f"{cmd} without --execute neither dry-ran nor "
                        f"refused: {report}")
                for command in report.get("commands") or []:
                    if isinstance(command, dict) and "dryRun" in command:
                        self.assertTrue(
                            command["dryRun"],
                            f"command executed without --execute: {command}")
                self.assert_no_mutation(before, f"{cmd} without --execute")

    def test_execute_without_authorize_kill_is_refused(self):
        args, used = self.fixture_args("full")
        if not any("root" in f or "worktree" in f for f in used):
            self.fail("full has no roots/worktree override flag; refusing "
                      "to invoke --execute against live defaults")
        before = self.fx.snapshot()
        proc = self.run_cli(["full", "--execute", *args])  # no --authorize-kill
        verdict, report = self.verdict_of(proc)
        self.assertIn(verdict, ("FAIL", "BLOCKED"),
                      f"--execute without --authorize-kill must refuse the "
                      f"kill step, got {verdict}: {report}")
        blob = json.dumps(report).lower() + proc.stdout.lower() \
            + proc.stderr.lower()
        self.assertTrue(any(t in blob for t in ("kill", "authorize")),
                        f"refusal should name kill authorization: {report}")
        # No recorded command may be a kill, authorized or not: without
        # --authorize-kill the kill must be refused, not merely fail later.
        for command in report.get("commands") or []:
            text = json.dumps(command, default=str).lower()
            if isinstance(command, dict) and command.get("dryRun"):
                continue
            self.assertFalse(
                any(t in text for t in ("stop-process", "taskkill",
                                        "kill -", "killall")),
                f"kill command attempted without --authorize-kill: {command}")
        self.assert_no_mutation(before, "--execute without --authorize-kill")


# ---------------------------------------------------------------- log parity

GOOD_RC_LOG = ("currentSessionReady=true\n"
               + "MCTS_DECISION_EXPLANATION play\n" * 10
               + "E2E_MARKER\n" * 20)


class LogParityTest(unittest.TestCase):
    def setUp(self):
        require_promote(self)
        self.fx = CliFixture(self)

    def codes(self, blockers):
        return {b.split(":")[0] for b in blockers}

    def test_good_parity_passes(self):
        self.assertEqual(
            promote.check_log_parity(GOOD_RC_LOG, GOOD_RC_LOG, True), [])

    def test_missing_rc_log_is_blocker_never_pass(self):
        blockers = promote.check_log_parity(GOOD_RC_LOG, None, True)
        self.assertEqual(self.codes(blockers), {"LOG_PARITY_LOG_MISSING"})

    def test_reasoning_absent_blocks(self):
        blockers = promote.check_log_parity(
            GOOD_RC_LOG, "currentSessionReady=true\n", True)
        self.assertIn("RC_REASONING_ABSENT", self.codes(blockers))

    def test_screenshot_reasoning_must_be_true(self):
        for shot in (False, None, "true", 1):
            with self.subTest(shot=shot):
                blockers = promote.check_log_parity(
                    GOOD_RC_LOG, GOOD_RC_LOG, shot)
                self.assertIn("RC_REASONING_SCREENSHOT_UNVERIFIED",
                              self.codes(blockers))

    def test_v986_e2e_and_surrender_flood_blocks(self):
        rc = ("currentSessionReady=true\n"
              + "MCTS_DECISION_EXPLANATION play\n" * 42
              + "E2E_WARN\n" * 7979
              + "[SurrenderPolicy.kt:1] INFO spam\n" * 56797)
        blockers = promote.check_log_parity(GOOD_RC_LOG, rc, False)
        self.assertTrue({"RC_E2E_FLOOD", "RC_SURRENDER_SPAM",
                         "RC_REASONING_SCREENSHOT_UNVERIFIED"}
                        <= self.codes(blockers))

    def test_beta_ratio_raises_e2e_limit(self):
        beta = ("MCTS_DECISION_EXPLANATION play\n" * 29
                + "E2E_MARKER\n" * 448)  # beta ratio ~15.4, limit ~46
        rc = ("MCTS_DECISION_EXPLANATION play\n" * 10
              + "E2E_MARKER\n" * 440)  # ratio 44 <= 46, > 40 floor
        self.assertEqual(promote.check_log_parity(beta, rc, True), [])
        # Without Beta log the 40 floor applies and the same RC blocks.
        self.assertIn("RC_E2E_FLOOD",
                      self.codes(promote.check_log_parity(None, rc, True)))

    def test_surrender_boundary_20_per_1k(self):
        at_limit = ("MCTS_DECISION_EXPLANATION play\n"
                    + "SurrenderPolicy spam\n" * 20
                    + "filler\n" * 979)  # 1000 lines, exactly 20/1k
        self.assertEqual(
            promote.check_log_parity(None, at_limit, True), [])
        over = at_limit + "SurrenderPolicy spam\n"
        self.assertIn("RC_SURRENDER_SPAM",
                      self.codes(promote.check_log_parity(None, over, True)))

    def test_count_log_markers(self):
        counts = promote.count_log_markers(
            "a MCTS_DECISION_EXPLANATION\nE2E_X WARN \nSurrenderPolicy\n")
        self.assertEqual(counts["reasoning"], 1)
        self.assertEqual(counts["e2e"], 1)
        self.assertEqual(counts["surrender"], 1)
        self.assertEqual(counts["warn"], 1)

    def test_parity_step_in_plans_before_pass_and_deploy(self):
        for cmd in ("preflight", "beta-to-rc", "rc-to-stable", "full"):
            with self.subTest(cmd=cmd):
                names, _ = plan(self, cmd)
                self.assertIn("verify-rc-log-parity", names)
        names, _ = plan(self, "rollback")
        self.assertNotIn("verify-rc-log-parity", names)
        names, _ = plan(self, "full")
        self.assertLess(names.index("verify-rc-log-parity"),
                        names.index("git-merge-to-main"))
        self.assertLess(names.index("verify-rc-log-parity"),
                        names.index("deploy-stable"))
        self.assertEqual(names.count("verify-rc-log-parity"), 1)
        names, _ = plan(self, "preflight")
        self.assertEqual(names[-1], "verify-rc-log-parity")

    def test_missing_rc_app_log_config_blocks_preflight_and_full(self):
        for cmd in ("preflight", "full"):
            with self.subTest(cmd=cmd):
                opts = promote.Options(
                    beta_root="b", rc_root="r", stable_root="s",
                    worktree="w", shortcut_root="sc", power_log="p",
                    artifacts_dir="a", test_command="true",
                    evidence_json="e.json", locks_dir=str(self.fx.locks))
                report = promote.run_promotion(cmd, opts)
                self.assertEqual(report["verdict"], "BLOCKED")
                self.assertIn("--rc-app-log", report["error"])

    def test_cli_preflight_bad_rc_log_blocks(self):
        self.fx.rc_app_log.write_text(
            "MCTS_DECISION_EXPLANATION play\n" + "E2E_WARN\n" * 500)
        cli = CliTest("test_preflight_is_read_only_and_reports_json")
        cli.fx = self.fx
        cli._help_cache = {}
        args, _ = cli.fixture_args("preflight")
        proc = cli.run_cli(["preflight", "--dry-run", *args])
        verdict, report = cli.verdict_of(proc)
        self.assertEqual(verdict, "BLOCKED")
        self.assertIn("RC_E2E_FLOOD", json.dumps(report))

    def test_cli_preflight_screenshot_unattested_blocks(self):
        cli = CliTest("test_preflight_is_read_only_and_reports_json")
        cli.fx = self.fx
        cli._help_cache = {}
        args, _ = cli.fixture_args("preflight")
        proc = cli.run_cli(
            ["preflight", "--dry-run", *args],
            env_overrides={"HS_DEBUG_SCREENSHOT_REASONING_VISIBLE": None})
        verdict, report = cli.verdict_of(proc)
        self.assertEqual(verdict, "BLOCKED")
        self.assertIn("RC_REASONING_SCREENSHOT_UNVERIFIED",
                      json.dumps(report))

    def test_dry_run_remote_rc_log_parity_skipped_not_verified(self):
        argv = ["full", "--dry-run",
                "--beta-root", "B", "--rc-root", "R", "--stable-root", "S",
                "--worktree", "W", "--shortcut-root", "SC",
                "--power-log", "P", "--artifacts-dir", "A",
                "--test-command", "true", "--no-evidence",
                "--locks-dir", str(self.fx.locks),
                "--rc-app-log", r"D:\HearthstoneScriptLogs\release-candidate\X\app\hs_script.log"]
        ns = promote.build_parser().parse_args(argv)
        with mock.patch.dict(os.environ, {}, clear=True):
            opts = promote.resolve_options(ns)
        report = promote.run_promotion("full", opts)
        self.assertEqual(report["verdict"], "PASS")  # plan-only dry-run
        self.assertTrue(report["dryRun"])
        step = next(st for st in report["steps"]
                    if st["name"] == "verify-rc-log-parity")
        self.assertEqual(step["status"], "SKIPPED")
        self.assertIn("NOT verified", step["message"])
        self.assertIn("not a parity/PASS/deploy claim", step["message"])


# ---------------------------------------------------------------- in-process

class MockedRunnerTest(unittest.TestCase):
    """Dry-run / refused runs must not reach any runner/subprocess at all."""

    def setUp(self):
        require_promote(self)
        self.fx = CliFixture(self)

    def patch_targets(self):
        targets = []
        for name in ("run_command", "runner", "run_step", "execute_step",
                     "run", "_run", "shell", "ssh", "run_remote"):
            if callable(getattr(promote, name, None)):
                targets.append((promote, name))
        sub = getattr(promote, "subprocess", None)
        if sub is not None:
            for name in ("run", "Popen", "call", "check_call", "check_output"):
                if callable(getattr(sub, name, None)):
                    targets.append((sub, name))
        return targets

    def call_main(self, argv):
        main = get_fn(self, "main", "cli", "run_cli")
        # Reuse the CLI fixture flag discovery via a throwaway CliTest helper
        # is overkill; build args from --help text directly.
        proc = subprocess.run([sys.executable, str(PROMOTE_PY),
                               argv[0], "--help"],
                              capture_output=True, text=True, timeout=25,
                              cwd=str(self.fx.root), env=self.fx.env())
        help_text = proc.stdout + proc.stderr
        args = []
        for flag, value in self.fx.flag_values().items():
            if flag_in_help(flag, help_text):
                args += [flag, value]
        full_argv = [argv[0], *argv[1:], *args]
        targets = self.patch_targets()
        if not targets:
            self.fail("promote.py exposes no patchable runner/subprocess; "
                      "cannot prove dry-run executes nothing in-process")
        # Realistic fakes: a bare MagicMock return leaks into the JSON
        # report (returncode/stdout) and crashes serialization, masking
        # the behavior under test. Every fake fails the command, so an
        # --execute flow can never proceed to a real kill/deploy.
        def fake_run(argv=None, *a, **k):
            return subprocess.CompletedProcess(
                argv or [], 1, stdout="",
                stderr="mocked runner: not executed in tests")

        def fake_call(argv=None, *a, **k):
            return 1

        def fake_check_output(argv=None, *a, **k):
            raise subprocess.CalledProcessError(1, argv or [])

        class FakePopen:
            returncode = 1

            def __init__(self, argv=None, *a, **k):
                self.args = argv

            def communicate(self, *a, **k):
                return "", "mocked runner: not executed in tests"

            def poll(self):
                return 1

            def wait(self, *a, **k):
                return 1

            def __enter__(self):
                return self

            def __exit__(self, *exc):
                return False

        fakes = {"run": fake_run, "call": fake_call,
                 "check_call": fake_call, "check_output": fake_check_output,
                 "Popen": FakePopen}
        mocks = []
        patches = []
        for obj, name in targets:
            fake = mock.Mock(side_effect=fakes.get(name, fake_run))
            patcher = mock.patch.object(obj, name, fake)
            mocks.append((name, patcher.start()))
            patches.append(patcher)
        old_env = dict(os.environ)
        os.environ.clear()
        os.environ.update(self.fx.env())
        try:
            try:
                with contextlib.redirect_stdout(io.StringIO()):
                    rc = main(full_argv)
            except SystemExit as exc:
                rc = exc.code if isinstance(exc.code, int) else 0
        finally:
            os.environ.clear()
            os.environ.update(old_env)
            for patcher in patches:
                patcher.stop()
        return rc, mocks, full_argv

    def test_dry_run_executes_no_runner(self):
        before = self.fx.snapshot()
        rc, mocks, argv = self.call_main(["full", "--dry-run"])
        called = [name for name, m in mocks if m.called]
        self.assertEqual(called, [],
                         f"dry-run {argv} invoked runner(s) {called}; "
                         "dry-run must execute nothing")
        self.assertIn(rc, (0, 2, 3), f"main returned {rc!r}")
        self.assertEqual(self.fx.snapshot(), before,
                         "in-process dry-run mutated fixture files")

    def test_execute_without_authorize_kill_runs_no_kill(self):
        before = self.fx.snapshot()
        rc, mocks, argv = self.call_main(["full", "--execute"])
        kill_calls = []
        for name, m in mocks:
            for call in m.call_args_list:
                blob = repr(call).lower()
                if any(t in blob for t in ("kill", "stop-process",
                                           "taskkill", "close-game",
                                           "closegame")):
                    kill_calls.append((name, blob))
        self.assertEqual(kill_calls, [],
                         f"--execute without --authorize-kill attempted "
                         f"kill via runner: {kill_calls}")
        self.assertIn(rc, (2, 3),
                      f"--execute without --authorize-kill must be "
                      f"FAIL/BLOCKED (2/3), main returned {rc!r}")
        self.assertEqual(self.fx.snapshot(), before,
                         "refused kill run mutated fixture files")


if __name__ == "__main__":
    unittest.main()
