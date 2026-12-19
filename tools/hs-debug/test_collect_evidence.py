import hashlib, json, tempfile, unittest
from pathlib import Path
import collect_evidence as ce

JAR = b"fake-jar-bytes"
MANIFEST = {
    "releaseChannel": "beta",
    "sourceBranch": "beta/mcts-root-decision-telemetry-20261129",
    "sourceCommit": "5" * 40,
    "appJar": "hs-script_v4.16.971-local-20261217-185907PST.jar",
    "appJarSha256": hashlib.sha256(JAR).hexdigest(),
    "deploymentId": "hs-script_v4.16.971-local-20261217-185907PST.jar|abc",
}
POWER_OK = "\n".join(
    f"GameEntity PLAYSTATE={s}" for s in ["WON", "LOST"] * 3)
APP_OK = "\n".join(
    f"2026-12-18 12:0{i}:00.000 [Lifecycle Monitor] INFO  LIFECYCLE_STATE pid=24568 scriptPid=24568 warCount={i}"
    for i in range(4))

class Collect(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        d = Path(self.dir.name)
        self.jar = d / MANIFEST["appJar"]; self.jar.write_bytes(JAR)
        self.shot = d / "final.png"; self.shot.write_bytes(b"\x89PNG\r\n\x1a\nrest")

    def tearDown(self):
        self.dir.cleanup()

    def run_collect(self, manifest=None, jar="default", app=APP_OK, power=POWER_OK, shot="default"):
        return ce.collect(manifest or dict(MANIFEST),
                          self.jar if jar == "default" else jar,
                          app, power,
                          self.shot if shot == "default" else shot)

    def test_pass_schema(self):
        ev = self.run_collect()
        self.assertEqual(ev["status"], "PASS")
        self.assertEqual(ev["releaseChannel"], "beta")
        self.assertEqual(ev["gamesCompleted"], 3)
        self.assertEqual(ev["terminalMarkers"], 6)
        self.assertTrue(ev["scriptProcessStable"])
        for k in ["sourceBranch", "sourceCommit", "artifactName", "artifactSha256", "finalScreenshotPath"]:
            self.assertTrue(ev[k], k)

    def test_real_power_log_tag_form_deduplicated(self):
        # Real Power.log: tag=PLAYSTATE value= form, each TAG_CHANGE repeated
        # under GameState and PowerTaskList. 3 games, 7 GameState markers
        # (concede game emits CONCEDED + LOST + WON).
        games = [[("laz#1", "LOST"), ("opp#2", "WON")],
                 [("laz#1", "WON"), ("opp#3", "LOST")],
                 [("opp#4", "CONCEDED"), ("laz#1", "WON"), ("opp#4", "LOST")]]
        lines = []
        for game in games:
            for section in ["GameState", "PowerTaskList"]:
                for entity, value in game:
                    lines.append(f"D 15:48:29.6840299 {section}.DebugPrintPower() - "
                                 f"TAG_CHANGE Entity={entity} tag=PLAYSTATE value={value}")
        ev = self.run_collect(power="\n".join(lines))
        self.assertEqual(ev["status"], "PASS")
        self.assertEqual(ev["gamesCompleted"], 3)
        self.assertEqual(ev["terminalMarkers"], 7)

    def test_tag_form_without_duplication_not_halved(self):
        power = "\n".join(
            f"GameState.DebugPrintPower() - TAG_CHANGE Entity=e{i} tag=PLAYSTATE value={s}"
            for i, s in enumerate(["WON", "LOST"] * 3))
        ev = self.run_collect(power=power)
        self.assertEqual(ev["status"], "PASS")
        self.assertEqual(ev["gamesCompleted"], 3)
        self.assertEqual(ev["terminalMarkers"], 6)

    def test_two_games_fail_closed(self):
        power = "\n".join(f"PLAYSTATE={s}" for s in ["WON", "LOST"] * 2)
        ev = self.run_collect(power=power)
        self.assertEqual(ev["status"], "FAIL")
        self.assertFalse(ev["scriptProcessStable"])
        self.assertTrue(any("gamesCompleted" in r for r in ev["reasons"]))

    def test_pid_change_not_stable(self):
        app = APP_OK + "\n2026-12-18 12:09:00.000 INFO LIFECYCLE_STATE scriptPid=99999"
        ev = self.run_collect(app=app)
        self.assertEqual(ev["status"], "FAIL")

    def test_jar_hash_mismatch(self):
        bad = Path(self.dir.name) / MANIFEST["appJar"]
        ev = self.run_collect(manifest={**MANIFEST, "appJarSha256": "0" * 64})
        self.assertEqual(ev["status"], "FAIL")
        self.assertTrue(any("SHA256" in r for r in ev["reasons"]))

    def test_missing_jar_and_screenshot(self):
        ev = self.run_collect(jar=None, shot="/nonexistent/final.png")
        self.assertEqual(ev["status"], "FAIL")
        self.assertGreaterEqual(len(ev["reasons"]), 2)

    def test_wrong_channel_and_commit(self):
        ev = self.run_collect(manifest={**MANIFEST, "releaseChannel": "stable", "sourceCommit": "abc"})
        self.assertEqual(ev["status"], "FAIL")

    def test_since_filters_old_pid(self):
        app = ("2026-12-18 11:00:00.000 INFO LIFECYCLE_STATE scriptPid=11111\n" + APP_OK)
        ev = ce.collect(dict(MANIFEST), self.jar, app, POWER_OK, self.shot,
                        since="2026-12-18T12:00:00")
        self.assertEqual(ev["status"], "PASS")

    def test_cli_exit_codes(self):
        d = Path(self.dir.name)
        (d / "manifest.json").write_text(json.dumps(MANIFEST))
        (d / "app.log").write_text(APP_OK)
        (d / "Power.log").write_text(POWER_OK)
        rc = ce.main(["--manifest", str(d / "manifest.json"), "--jar", str(self.jar),
                      "--app-log", str(d / "app.log"), "--power-log", str(d / "Power.log"),
                      "--screenshot", str(self.shot), "--out", str(d / "evidence.json")])
        self.assertEqual(rc, 0)
        self.assertEqual(json.loads((d / "evidence.json").read_text())["status"], "PASS")
        (d / "Power.log").write_text("PLAYSTATE=WON\nPLAYSTATE=LOST\n")
        rc = ce.main(["--manifest", str(d / "manifest.json"), "--jar", str(self.jar),
                      "--app-log", str(d / "app.log"), "--power-log", str(d / "Power.log"),
                      "--screenshot", str(self.shot), "--out", str(d / "evidence2.json")])
        self.assertEqual(rc, 2)
        self.assertEqual(json.loads((d / "evidence2.json").read_text())["status"], "FAIL")

if __name__ == "__main__":
    unittest.main()
