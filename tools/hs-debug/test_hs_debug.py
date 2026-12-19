import argparse, base64, json, sys, unittest
sys.path.insert(0, __file__.rsplit('/',1)[0] if '/' in __file__ else '.')
import hs_debug as h

def decoded(cmd):
    return base64.b64decode(cmd.split()[-1]).decode('utf-16-le')

def preflight_json(params, deployment_id='dep-1', exists=True, parse_errors=None):
    return json.dumps({"exists": exists, "deploymentId": deployment_id,
                       "params": params, "parseErrors": parse_errors or []})

NEW_PARAMS = ["Operation", "Channel", "ProcessId", "DeploymentId", "RuntimeRoot", "AsJson"]
OLD_PARAMS = ["Operation", "ProcessId", "DeploymentId", "RuntimeRoot"]

class ChannelTest(unittest.TestCase):
    def test_runtime_key_beta_matches_known(self):
        self.assertEqual(h.runtime_key('beta'), 'FD3DED65832A61AFA24A40FC')
    def test_alias_and_roots(self):
        self.assertEqual(h.normalize_channel('rc'), 'release-candidate')
        self.assertTrue(h.runtime_root('stable').endswith('Hearthstone Script'))
        self.assertIn('\\Stable\\', h.log_root('stable'))
        self.assertIn('\\ReleaseCandidate\\', h.art_root('rc'))
    def test_bridge_uses_marker_not_first_javaw(self):
        inner = h.bridge_inner('stable', 'beta-control.ps1', 'GetState', caps={'Channel'})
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
        seen = []
        orig_ps, orig_state = h.ps, h.get_state
        def fake_ps(cmd):
            seen.append(cmd)
            return preflight_json(NEW_PARAMS) if 'ParseFile' in decoded(cmd) else '{}'
        h.ps = fake_ps
        h.get_state = lambda ch='beta': (_ for _ in ()).throw(AssertionError('refetch'))
        h.clear_capability_cache()
        try:
            h.control_op('beta', 'schedule-rule', '-PresetId p1', state=self.state())
        finally:
            h.ps, h.get_state = orig_ps, orig_state
            h.clear_capability_cache()
        invocation = decoded([c for c in seen if 'ParseFile' not in decoded(c)][0])
        self.assertIn("-ExpectedStateToken 'tok123'", invocation)
        self.assertEqual(invocation.count('ExpectedStateToken'), 1)
        self.assertIn('-Channel beta', invocation)

class GenericOpsTest(unittest.TestCase):
    def test_all_named_ops_present(self):
        for op in ("resume","check-update","reset-stats","open-version","clear-log",
                   "open-settings-tab","get-config","set-config","statistics",
                   "time-preset-create","time-rule-delete"):
            self.assertIn(op, h.CONTROL_OPS)
    def test_debug_run_beta_only(self):
        with self.assertRaises(SystemExit):
            h.cmd_control(argparse.Namespace(channel='stable', op='debug-run',
                                             enabled=True, minutes=1))
    def test_selector_lease_inner(self):
        a = argparse.Namespace(action='lease', mode='CASUAL',
                               strategy='PirateWarriorMcts', minutes=15)
        inner = h.selector_inner('beta', a, caps={'Channel', 'AsJson'})
        self.assertIn('-ManualTestLease', inner); self.assertIn('-AsJson', inner)
        self.assertIn('-Channel beta', inner)

class CapabilityPreflightTest(unittest.TestCase):
    """Channel skew: -Channel/-AsJson emitted only if the deployed ps1
    declares them (AST preflight, mocked SSH); missing bridge = clear error."""
    def setUp(self):
        self.orig_ps = h.ps
        self.calls = []
        h.clear_capability_cache()
    def tearDown(self):
        h.ps = self.orig_ps
        h.clear_capability_cache()
    def mock_ps(self, response):
        """response: preflight JSON string, or callable(decoded_cmd)->str."""
        def fake(cmd):
            self.calls.append(cmd)
            return response(decoded(cmd)) if callable(response) else response
        h.ps = fake
    def selector_args(self):
        return argparse.Namespace(action='lease', mode='CASUAL',
                                  strategy='PirateWarriorMcts', minutes=15)

    def test_new_bridge_emits_channel_and_asjson(self):
        self.mock_ps(preflight_json(NEW_PARAMS))
        inner = h.bridge_inner('beta', 'beta-control.ps1', 'GetState')
        self.assertIn('-Channel beta', inner)
        # Preflight read the AST param block, did not execute the bridge.
        probe = decoded(self.calls[0])
        self.assertIn('Parser]::ParseFile', probe); self.assertIn('ParamBlock', probe)
        self.assertIn('beta-control.ps1', probe); self.assertNotIn('-Operation', probe)
        sel = h.selector_inner('beta', self.selector_args())
        self.assertIn('-Channel beta', sel); self.assertIn('-AsJson', sel)

    def test_old_bridge_omits_undeclared_flags(self):
        self.mock_ps(preflight_json(OLD_PARAMS, deployment_id='dep-old'))
        inner = h.bridge_inner('stable', 'beta-control.ps1', 'GetState')
        self.assertNotIn('-Channel', inner)
        self.assertIn('hs-script.pid.json', inner)  # identity binding kept
        self.assertIn('-RuntimeRoot', inner)
        sel = h.selector_inner('stable', self.selector_args())
        self.assertNotIn('-Channel', sel); self.assertNotIn('-AsJson', sel)
        self.assertIn('-ManualTestLease', sel)

    def test_mixed_declarations_gate_independently(self):
        sel = h.selector_inner('rc', self.selector_args(), caps={'Channel'})
        self.assertIn('-Channel release-candidate', sel); self.assertNotIn('-AsJson', sel)
        sel = h.selector_inner('rc', self.selector_args(), caps={'AsJson'})
        self.assertNotIn('-Channel', sel); self.assertIn('-AsJson', sel)
        inner = h.bridge_inner('rc', 'beta-control.ps1', 'GetState', caps=set())
        self.assertNotIn('-Channel', inner)

    def test_param_names_case_insensitive(self):
        self.mock_ps(preflight_json(['channel', 'ASJSON']))
        sel = h.selector_inner('beta', self.selector_args())
        self.assertIn('-Channel beta', sel); self.assertIn('-AsJson', sel)

    def test_missing_bridge_stable_clear_error(self):
        self.mock_ps(preflight_json([], deployment_id='dep-stable', exists=False))
        with self.assertRaises(h.BridgeMissingError) as cm:
            h.bridge_inner('stable', 'beta-control.ps1', 'GetState')
        msg = str(cm.exception)
        self.assertIn('missing bridge', msg); self.assertIn('channel=stable', msg)
        self.assertIn('beta-control.ps1', msg); self.assertIn('dep-stable', msg)
        self.assertIn(h.runtime_root('stable'), msg)
        self.assertIn('refusing to fall back', msg)

    def test_missing_selector_rc_clear_error_and_cached(self):
        self.mock_ps(preflight_json([], deployment_id=None, exists=False))
        for _ in range(2):
            with self.assertRaises(h.BridgeMissingError) as cm:
                h.selector_inner('rc', self.selector_args())
        self.assertIn('channel=release-candidate', str(cm.exception))
        self.assertIn('set-beta-selector.ps1', str(cm.exception))
        self.assertEqual(len(self.calls), 1)  # missing result cached

    def test_cache_per_channel_script_deployment(self):
        self.mock_ps(preflight_json(NEW_PARAMS, deployment_id='dep-1'))
        h.bridge_inner('beta', 'beta-control.ps1', 'GetState')
        h.bridge_inner('beta', 'beta-control.ps1', 'Pause')
        self.assertEqual(len(self.calls), 1)  # repeat call: cache hit
        h.selector_inner('beta', self.selector_args())
        self.assertEqual(len(self.calls), 2)  # different script: new probe
        h.bridge_capabilities('beta', 'beta-control.ps1', deployment_id='dep-1')
        self.assertEqual(len(self.calls), 2)  # known deploymentId: hit
        h.bridge_capabilities('beta', 'beta-control.ps1', deployment_id='dep-2')
        self.assertEqual(len(self.calls), 3)  # new deploymentId: re-probe
        h.bridge_capabilities('beta', 'beta-control.ps1', refresh=True)
        self.assertEqual(len(self.calls), 4)  # explicit refresh
        h.bridge_inner('stable', 'beta-control.ps1', 'GetState')
        self.assertEqual(len(self.calls), 5)  # different channel: new probe

    def test_preflight_garbage_fails_closed_not_cached(self):
        responses = iter(['ssh noise, no json', preflight_json(NEW_PARAMS)])
        self.mock_ps(lambda cmd: next(responses))
        with self.assertRaises(RuntimeError):
            h.bridge_inner('beta', 'beta-control.ps1', 'GetState')
        inner = h.bridge_inner('beta', 'beta-control.ps1', 'GetState')  # retried
        self.assertIn('-Channel beta', inner)
        self.assertEqual(len(self.calls), 2)

    def test_ast_parse_error_fails_closed(self):
        self.mock_ps(preflight_json([], parse_errors=['Missing closing )']))
        with self.assertRaises(RuntimeError) as cm:
            h.bridge_capabilities('beta', 'beta-control.ps1')
        self.assertIn('AST parse', str(cm.exception))

    def test_extra_cannot_smuggle_owned_flags(self):
        with self.assertRaises(ValueError):
            h.bridge_inner('beta', 'beta-control.ps1', 'GetState',
                           extra='-Channel stable', caps={'Channel'})
        with self.assertRaises(ValueError):
            h.bridge_inner('beta', 'beta-control.ps1', 'GetState',
                           extra='-AsJson', caps=set())

    def test_control_op_old_bridge_no_channel(self):
        seen = []
        def fake(cmd):
            seen.append(decoded(cmd))
            return preflight_json(OLD_PARAMS) if 'ParseFile' in seen[-1] else '{}'
        h.ps = fake
        h.control_op('stable', 'pause')
        invocation = [c for c in seen if 'ParseFile' not in c][0]
        self.assertIn('-Operation Pause', invocation)
        self.assertNotIn('-Channel', invocation)

class RemainingOpsTest(unittest.TestCase):
    def test_remaining_ops_present(self):
        for op in ("stats-snapshot", "restore-stats", "update-status",
                   "download-update", "launch-game", "launch-platform",
                   "inject-game", "inject-status", "card-group-list",
                   "card-group-create", "card-group-delete",
                   "card-group-import", "card-group-export",
                   "plugin-list", "plugin-set-enabled",
                   "plugin-control-list", "plugin-control-invoke"):
            self.assertIn(op, h.CONTROL_OPS)
    def test_confirm_ops_refused_without_confirm(self):
        for op in sorted(h.CONFIRM_OPS):
            with self.assertRaises(SystemExit, msg=op):
                h.cmd_control(argparse.Namespace(
                    channel='beta', op=op, confirm=False))
    def test_generic_params_card_group_and_plugin(self):
        a = argparse.Namespace(
            params=None, tab=None, key=None, value=None, preset=None,
            name=None, rule=None, confirm=True, group='cli-temp',
            new_group=None, plugin_id='p1', control_index=2,
            control_value=False, enabled=True, overwrite=True,
            cards_file=None, cards_json='[{"cardId":"CS2_231"}]',
            import_file=None, backup_file=None, op='card-group-import')
        params = h.generic_params(a)
        self.assertEqual(params['groupName'], 'cli-temp')
        self.assertEqual(params['cards'], [{"cardId": "CS2_231"}])
        self.assertTrue(params['confirm']); self.assertTrue(params['overwrite'])
        self.assertEqual(params['pluginId'], 'p1')
        self.assertEqual(params['controlIndex'], 2)
    def test_decode_payload(self):
        payload = base64.b64encode(json.dumps({"a": 1}).encode()).decode()
        out = 'noise\n' + json.dumps({"accepted": "true", "payload": payload})
        self.assertEqual(h.decode_payload(out), {"a": 1})
        self.assertIsNone(h.decode_payload('no json here'))
    def test_readiness_command_registered(self):
        parser = h.build_parser()
        args = parser.parse_args(['readiness'])
        self.assertEqual(args.fn, h.cmd_readiness)
        args = parser.parse_args(
            ['control', 'card-group-delete', '--group', 'x', '--confirm'])
        self.assertTrue(args.confirm); self.assertEqual(args.group, 'x')

if __name__ == '__main__':
    unittest.main()
