import base64, os, unittest
os.environ.setdefault("HS_DEBUG_BETA_ROOT", r"C:\Beta")
os.environ.setdefault("HS_DEBUG_LOG_ROOT", r"D:\Logs\Beta")
os.environ.setdefault("HS_DEBUG_ARTIFACT_ROOT", r"D:\Artifacts\Beta")
import hs_debug

class PureHelpers(unittest.TestCase):
    def test_bridge_inner_binds_identity(self):
        s = hs_debug.bridge_inner("beta-control.ps1", "GetState")
        self.assertIn("beta-control.ps1", s)
        self.assertIn("-Operation GetState", s)
        self.assertIn("deploymentId", s)
        self.assertIn("-RuntimeRoot", s)

    def test_pwsh_encoded_roundtrip(self):
        enc = hs_debug.pwsh_encoded("hello world").split()[-1]
        self.assertEqual(base64.b64decode(enc).decode("utf-16-le"), "hello world")

    def test_no_machine_paths_baked_in(self):
        src = open(os.path.join(os.path.dirname(__file__), "hs_debug.py")).read()
        for needle in ("yz"+"jsh", "100"+".69.", "FD3DED"+"65832A61AFA24A40FC"):
            self.assertNotIn(needle, src)

if __name__ == "__main__":
    unittest.main()
