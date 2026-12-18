#!/usr/bin/env python3
import tempfile, unittest
from pathlib import Path
import locks

class TestLocks(unittest.TestCase):
    def setUp(self):
        self.dir = Path(tempfile.mkdtemp())
    def test_claim_conflict_release(self):
        r = locks.claim(self.dir, "beta-runtime", "a1", "promotion", "live", 60)
        self.assertEqual(r["status"], "claimed")
        r2 = locks.claim(self.dir, "beta-runtime", "a2", "other", "live", 60)
        self.assertEqual(r2["status"], "conflict")
        self.assertEqual(r2["holder"]["owner"], "a1")
        self.assertEqual(locks.release(self.dir, "beta-runtime", "a2")["status"], "not-owner")
        self.assertEqual(locks.release(self.dir, "beta-runtime", "a1")["status"], "released")
        self.assertEqual(locks.claim(self.dir, "beta-runtime", "a2", "other")["status"], "claimed")
    def test_renew_same_owner(self):
        locks.claim(self.dir, "git-main-merge", "a1", "merge", now=1000)
        r = locks.claim(self.dir, "git-main-merge", "a1", "merge", ttl_minutes=10, now=2000)
        self.assertEqual(r["status"], "renewed")
        self.assertEqual(r["expires_epoch"], 2000 + 600)
    def test_stale_takeover(self):
        locks.claim(self.dir, "laptop-ui", "a1", "old", ttl_minutes=1, now=1000)
        r = locks.claim(self.dir, "laptop-ui", "a2", "new", now=1000 + 61)
        self.assertEqual(r["status"], "claimed-stale-takeover")
        self.assertEqual(r["previous"]["owner"], "a1")
    def test_list_expiry_and_namespaces(self):
        locks.claim(self.dir, "branch:codex/x", "a1", "t", ttl_minutes=1, now=1000)
        locks.claim(self.dir, "files:tools/hs-debug", "a2", "t2", ttl_minutes=999, now=1000)
        listed = locks.list_locks(self.dir, now=2000)
        self.assertEqual(len(listed), 2)
        by = {l["resource"]: l for l in listed}
        self.assertTrue(by["branch:codex/x"]["expired"])
        self.assertFalse(by["files:tools/hs-debug"]["expired"])
    def test_release_missing(self):
        self.assertEqual(locks.release(self.dir, "nope", "a1")["status"], "not-found")

if __name__ == "__main__":
    unittest.main()
