import base64, json, sys, unittest
sys.path.insert(0, __file__.rsplit('/',1)[0] if '/' in __file__ else '.')
import hs_debug as h

class ChannelTest(unittest.TestCase):
    def test_runtime_key_beta_matches_known(self):
        self.assertEqual(h.runtime_key('beta'), 'FD3DED65832A61AFA24A40FC')
    def test_alias_and_roots(self):
        self.assertEqual(h.normalize_channel('rc'), 'release-candidate')
        self.assertTrue(h.runtime_root('stable').endswith('Hearthstone Script'))
        self.assertIn('\\Stable\\', h.log_root('stable'))
        self.assertIn('\\ReleaseCandidate\\', h.art_root('rc'))
    def test_bridge_uses_marker_not_first_javaw(self):
        inner = h.bridge_inner('stable', 'beta-control.ps1', 'GetState')
        self.assertIn('hs-script.pid.json', inner); self.assertIn('-Channel stable', inner)
        self.assertNotIn('Get-Process javaw', inner)

class ScheduleTest(unittest.TestCase):
    def state(self):
        rule = {"presetId":"p1","ruleIndex":2,"runMode":"WILD","strategyId":"s1",
                "startTime":"01:00","endTime":"02:00","enabled":True,
                "expectedRuleToken":"p1|2|WILD|s1|01:00|02:00|true"}
        return {"stateToken":"tok123",
                "scheduleSnapshot": base64.b64encode(json.dumps([rule]).encode()).decode()}
    def test_full_fields_merged(self):
        extra = h.build_schedule_rule_extra(self.state(), 'p1', 2, {"runMode":"CASUAL"})
        for frag in ("-RunMode CASUAL","-StrategyId 's1'","-StartTime '01:00'",
                     "-EndTime '02:00'","-Enabled true","-ExpectedRuleToken 'p1|2|"):
            self.assertIn(frag, extra)
    def test_missing_rule_rejected(self):
        with self.assertRaises(SystemExit):
            h.build_schedule_rule_extra(self.state(), 'nope', 0, {})
    def test_control_op_attaches_snapshot_token_once(self):
        seen = {}
        orig_ps, orig_state = h.ps, h.get_state
        h.ps = lambda cmd: seen.setdefault('cmd', cmd) or '{}'
        h.get_state = lambda ch='beta': (_ for _ in ()).throw(AssertionError('refetch'))
        try:
            h.control_op('beta', 'schedule-rule', '-PresetId p1', state=self.state())
        finally:
            h.ps, h.get_state = orig_ps, orig_state
        decoded = base64.b64decode(seen['cmd'].split()[-1]).decode('utf-16-le')
        self.assertIn("-ExpectedStateToken 'tok123'", decoded)
        self.assertEqual(decoded.count('ExpectedStateToken'), 1)

class GenericOpsTest(unittest.TestCase):
    def test_all_named_ops_present(self):
        for op in ("resume","check-update","reset-stats","open-version","clear-log",
                   "open-settings-tab","get-config","set-config","statistics",
                   "time-preset-create","time-rule-delete"):
            self.assertIn(op, h.CONTROL_OPS)
    def test_debug_run_beta_only(self):
        import argparse
        with self.assertRaises(SystemExit):
            h.cmd_control(argparse.Namespace(channel='stable', op='debug-run',
                                             enabled=True, minutes=1))
    def test_selector_lease_inner(self):
        import argparse
        a = argparse.Namespace(action='lease', mode='CASUAL',
                               strategy='PirateWarriorMcts', minutes=15)
        inner = h.selector_inner('beta', a)
        self.assertIn('-ManualTestLease', inner); self.assertIn('-AsJson', inner)
        self.assertIn('-Channel beta', inner)

if __name__ == '__main__':
    unittest.main()
