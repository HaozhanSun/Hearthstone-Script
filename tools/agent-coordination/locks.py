#!/usr/bin/env python3
"""Single-writer lock registry for parallel sub-agents.

Atomic claim via O_CREAT|O_EXCL file creation in locks/ directory.
Each lock file is JSON: resource, owner, task, lane, note,
claimed_at, expires_at (epoch + ISO). Stale (expired) locks may be
taken over; takeover is reported. Same owner+task re-claim renews.

Usage:
  locks.py claim <resource> --owner <id> --task <name> [--lane L]
                 [--ttl-minutes N] [--note TEXT]
  locks.py release <resource> --owner <id> [--force]
  locks.py list [--json]
  locks.py check <resource>
Exit codes: 0 ok, 2 conflict/not-owner, 3 not-found (check/release).
"""
import argparse, hashlib, json, os, re, sys, time
from datetime import datetime, timezone
from pathlib import Path

DEFAULT_DIR = Path(__file__).resolve().parent / "locks"

def lock_path(directory: Path, resource: str) -> Path:
    safe = re.sub(r"[^A-Za-z0-9._-]+", "_", resource)[:80]
    digest = hashlib.sha256(resource.encode()).hexdigest()[:12]
    return directory / f"{safe}--{digest}.lock.json"

def iso(epoch: float) -> str:
    return datetime.fromtimestamp(epoch, timezone.utc).isoformat()

def read_lock(path: Path):
    try:
        return json.loads(path.read_text())
    except (OSError, json.JSONDecodeError):
        return None

def write_new(path: Path, data: dict) -> bool:
    """Atomically create; False if already exists."""
    try:
        fd = os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o644)
    except FileExistsError:
        return False
    with os.fdopen(fd, "w") as f:
        json.dump(data, f, indent=2, ensure_ascii=False)
        f.write("\n")
    return True

def claim(directory, resource, owner, task, lane="", ttl_minutes=240, note="", now=None):
    directory = Path(directory); directory.mkdir(parents=True, exist_ok=True)
    now = time.time() if now is None else now
    data = {"resource": resource, "owner": owner, "task": task, "lane": lane,
            "note": note, "claimed_at": iso(now), "claimed_epoch": now,
            "expires_at": iso(now + ttl_minutes * 60),
            "expires_epoch": now + ttl_minutes * 60}
    path = lock_path(directory, resource)
    if write_new(path, data):
        return {"status": "claimed", **data}
    existing = read_lock(path)
    if existing is None:  # corrupt/partial: treat as stale after grace via mtime
        if now - path.stat().st_mtime < 60:
            return {"status": "conflict", "resource": resource, "holder": None,
                    "reason": "lock file being written"}
        existing = {"owner": "?", "expires_epoch": 0}
    if existing.get("owner") == owner and existing.get("task") == task:
        # renew: atomic replace via temp + rename
        tmp = path.with_suffix(".tmp")
        tmp.write_text(json.dumps(data, indent=2, ensure_ascii=False) + "\n")
        os.replace(tmp, path)
        return {"status": "renewed", **data}
    if existing.get("expires_epoch", 0) <= now:
        # stale takeover: rename old aside atomically; loser of race sees missing
        aside = path.with_name(path.name + f".stale-{int(now*1000)}")
        try:
            os.rename(path, aside)
        except OSError:
            return {"status": "conflict", "resource": resource, "holder": existing,
                    "reason": "stale takeover race lost"}
        if write_new(path, data):
            aside.unlink(missing_ok=True)
            return {"status": "claimed-stale-takeover", "previous": existing, **data}
        aside.unlink(missing_ok=True)
        return {"status": "conflict", "resource": resource,
                "holder": read_lock(path), "reason": "stale takeover race lost"}
    return {"status": "conflict", "resource": resource, "holder": existing,
            "reason": "held and unexpired"}

def release(directory, resource, owner, force=False):
    path = lock_path(Path(directory), resource)
    existing = read_lock(path)
    if existing is None and not path.exists():
        return {"status": "not-found", "resource": resource}
    if not force and existing and existing.get("owner") != owner:
        return {"status": "not-owner", "resource": resource, "holder": existing}
    path.unlink(missing_ok=True)
    return {"status": "released", "resource": resource, "holder": existing}

def list_locks(directory, now=None):
    directory = Path(directory); now = time.time() if now is None else now
    out = []
    if directory.exists():
        for p in sorted(directory.glob("*.lock.json")):
            d = read_lock(p)
            if d:
                d = {**d, "expired": d.get("expires_epoch", 0) <= now,
                     "remaining_minutes": round((d.get("expires_epoch", 0) - now) / 60, 1)}
                out.append(d)
    return out

def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--dir", default=os.environ.get("HS_LOCKS_DIR", str(DEFAULT_DIR)))
    sub = ap.add_subparsers(dest="cmd", required=True)
    c = sub.add_parser("claim"); c.add_argument("resource")
    c.add_argument("--owner", required=True); c.add_argument("--task", required=True)
    c.add_argument("--lane", default=""); c.add_argument("--ttl-minutes", type=float, default=240)
    c.add_argument("--note", default="")
    r = sub.add_parser("release"); r.add_argument("resource")
    r.add_argument("--owner", required=True); r.add_argument("--force", action="store_true")
    sub.add_parser("list").add_argument("--json", action="store_true")
    k = sub.add_parser("check"); k.add_argument("resource")
    a = ap.parse_args(argv)
    if a.cmd == "claim":
        res = claim(a.dir, a.resource, a.owner, a.task, a.lane, a.ttl_minutes, a.note)
        print(json.dumps(res, indent=2, ensure_ascii=False))
        return 0 if res["status"].startswith(("claimed", "renewed")) else 2
    if a.cmd == "release":
        res = release(a.dir, a.resource, a.owner, a.force)
        print(json.dumps(res, indent=2, ensure_ascii=False))
        return {"released": 0, "not-owner": 2, "not-found": 3}[res["status"]]
    if a.cmd == "list":
        locks = list_locks(a.dir)
        if a.json:
            print(json.dumps(locks, indent=2, ensure_ascii=False))
        else:
            for l in locks:
                state = "EXPIRED" if l["expired"] else f"{l['remaining_minutes']}m left"
                print(f"{l['resource']:<45} {l['owner']:<28} {l['task']:<35} [{l['lane']}] {state}")
            if not locks: print("(no locks)")
        return 0
    if a.cmd == "check":
        locks = [l for l in list_locks(a.dir) if l["resource"] == a.resource]
        print(json.dumps(locks[0] if locks else {"resource": a.resource, "status": "free"},
                         indent=2, ensure_ascii=False))
        return 0 if locks and not locks[0]["expired"] else 3

if __name__ == "__main__":
    sys.exit(main())
