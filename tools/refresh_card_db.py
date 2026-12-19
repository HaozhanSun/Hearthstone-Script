#!/usr/bin/env python3
"""Refresh hs_cards.db from HearthstoneJSON (zhCN) by union merge.

New upstream cards are inserted, balance-patched cards overwrite, and
legacy cards absent upstream are retained (same semantics as the runtime
CardDatabaseAutoUpdater). Guards fail the run instead of publishing a
shrunk or corrupt DB. Writes card-db-version.json alongside.
"""
import argparse, hashlib, json, shutil, sqlite3, sys, urllib.request
from datetime import datetime, timezone

URL = "https://api.hearthstonejson.com/v1/latest/zhCN/cards.json"
COLS = ("artist,attack,health,cardClass,cost,dbfId,flavor,isMiniSet,name,"
        "rarity,cardSet,spellSchool,text,type,mechanics,race,races")

def row(x):
    return (x.get("artist", ""), x.get("attack", 0), x.get("health", 0),
            x.get("cardClass", ""), x.get("cost", 0), x["dbfId"],
            x.get("flavor", ""), 1 if x.get("isMiniSet") else 0, x["name"],
            x.get("rarity", ""), x["set"], x.get("spellSchool", ""),
            x.get("text", ""), x.get("type", ""),
            ",".join(x.get("mechanics", [])), x.get("race", ""),
            ",".join(x.get("races", [])))

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", default="hs_cards.db")
    ap.add_argument("--version", default="card-db-version.json")
    ap.add_argument("--upstream-file", help="local cards.json (offline test)")
    a = ap.parse_args()

    if a.upstream_file:
        data = open(a.upstream_file, "rb").read()
        etag = lm = None
    else:
        req = urllib.request.Request(URL, headers={"User-Agent": "hs-script card-db refresh"})
        with urllib.request.urlopen(req, timeout=120) as r:
            data = r.read(); etag = r.headers.get("ETag"); lm = r.headers.get("Last-Modified")
    up = json.loads(data)
    if len(up) < 30000:
        sys.exit(f"guard: upstream count {len(up)} < 30000")
    if not any(x.get("id") == "BE_734" for x in up):
        sys.exit("guard: BE_734 missing upstream")

    tmp = a.db + ".new"
    shutil.copy(a.db, tmp)
    c = sqlite3.connect(tmp)
    before = c.execute("select count(*) from cards").fetchone()[0]
    existing = {r[0] for r in c.execute("select cardId from cards")}
    new = sum(1 for x in up if x["id"] not in existing)
    c.executemany(
        f"insert into cards(cardId,{COLS}) values({','.join('?' * 18)}) "
        "on conflict(cardId) do update set " +
        ",".join(f"{col}=excluded.{col}" for col in COLS.split(",")),
        [(x["id"],) + row(x) for x in up])
    c.commit()
    total = c.execute("select count(*) from cards").fetchone()[0]
    integrity = c.execute("pragma integrity_check").fetchone()[0]
    be = c.execute("select cardId from cards where cardId='BE_734'").fetchone()
    if integrity != "ok" or not be or total < before or total < len(up):
        c.close(); sys.exit(f"guard: integrity={integrity} BE_734={be} before={before} total={total}")
    c.execute("vacuum"); c.commit(); c.close()
    shutil.move(tmp, a.db)

    version = {
        "source": URL, "locale": "zhCN", "etag": etag, "lastModified": lm,
        "upstreamSha256": hashlib.sha256(data).hexdigest(),
        "upstreamCount": len(up), "totalCount": total,
        "retainedLegacyCount": total - len(up),
        "refreshedAt": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
    }
    with open(a.version, "w") as f:
        json.dump(version, f, indent=2); f.write("\n")
    print(f"upstream={len(up)} new={new} before={before} total={total} "
          f"legacy={total - len(up)} integrity={integrity} etag={etag}")

if __name__ == "__main__":
    main()
