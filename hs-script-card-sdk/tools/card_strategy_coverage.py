#!/usr/bin/env python3
"""Card-strategy coverage + warning-reduction replay report.

Parses hs_script logs, classifies card-related WARN/ERROR lines, and
replays the auto-heal rules (identity heal, FILTERED_PLAY downgrade,
parser opaque fallback, mismatch rate-limit) to estimate the reduction
on the same input. Read-only: never writes to the log directory.

Usage:
  py card_strategy_coverage.py <log-dir-or-files...> [--db hs_cards.db]
                               [--date 2026-12-18] [--json]
"""
import argparse, collections, glob, json, os, re, sqlite3, sys
from datetime import datetime

UNSAFE_HINTS = ["目标", "选择", "抉择", "发现", "许愿", "探底",
                "一个敌方", "一个友方", "一个角色", "一个敌人", "一个随从",
                "一个具有", "使一个", "对一个", "抽到时施放", "奥秘："]
CATALOG = {"BE_734": "同化软泥怪", "TOY_330t12": "奇利亚斯豪华版3000型",
           "CAP_104": "炸药工程师", "CAP_105": "钩手拖拽", "CAP_106": "克罗雷船长",
           "CAP_107": "火炮长", "CAP_107t": "火炮手", "SW_028t5": "船长洛卡拉"}

def autoheal_route(row):
    if not row:
        return None
    _name, typ, atk, hp, text = row
    text = (text or "").replace(" ", "").replace("\n", "")
    if any(h in text for h in UNSAFE_HINTS):
        return None
    if "造成" in text and "点伤害" in text and "随机" not in text and "所有" not in text:
        return None
    if typ == "MINION" and (hp or 0) > 0 and atk is not None:
        return "AUTOHEAL_OPAQUE_MINION"
    if typ == "SPELL" and text:
        return "AUTOHEAL_OPAQUE_SPELL"
    return None

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("paths", nargs="+")
    ap.add_argument("--db", default=None)
    ap.add_argument("--date", default=None, help="only hs_script-<date>*.log + hs_script.log")
    ap.add_argument("--json", action="store_true")
    a = ap.parse_args()
    files = []
    for p in a.paths:
        if os.path.isdir(p):
            pat = f"hs_script-{a.date}*.log" if a.date else "hs_script*.log"
            files += sorted(glob.glob(os.path.join(p, pat)))
            cur = os.path.join(p, "hs_script.log")
            if a.date and os.path.exists(cur):
                files.append(cur)
        else:
            files.append(p)
    db = {}
    if a.db and os.path.exists(a.db):
        con = sqlite3.connect(f"file:{a.db}?mode=ro", uri=True)
        for cid, name, typ, atk, hp, text in con.execute(
                "select cardId,name,type,attack,health,text from cards"):
            db[cid] = (name, typ, atk, hp, text)
    lvl, tok, kind, cards = collections.Counter(), collections.Counter(), collections.Counter(), collections.Counter()
    parser_cards, mismatch_keys = collections.Counter(), []
    total = identity_healed = filtered_info = parser_healed = parser_fail = 0
    for f in files:
        for line in open(f, encoding="utf-8", errors="replace"):
            total += 1
            m = re.search(r"\]\s+(WARN|ERROR)\s+(\S+)", line)
            if not m:
                continue
            lvl[m.group(1)] += 1
            tok[m.group(2)] += 1
            if "MCTS_OPERATOR_WARNING" in line:
                mm = re.search(r"name=(\S+) kind=(\S+) reason=(\S+) cardId=(\S*)", line)
                if mm:
                    name, k, _reason, cid = mm.groups()
                    kind[k] += 1
                    cards[cid] += 1
                    if k == "IDENTITY_FILTERED" and cid and not name.startswith("未识别"):
                        identity_healed += 1
                    elif k == "FILTERED_PLAY":
                        filtered_info += 1
            elif "CARD_ACTION_PARSER_UNAVAILABLE" in line:
                mm = re.search(r"cardId=(\S+)", line)
                if mm:
                    cid = mm.group(1)
                    parser_cards[cid] += 1
                    cards[cid] += 1
                    if autoheal_route(db.get(cid)):
                        parser_healed += 1
                    else:
                        parser_fail += 1
            elif "MCTS_LIVE_ROOT_ACTION_MISMATCH" in line:
                mm = re.search(r"^(\S+ \S+).*liveCreators=\[([^\]]*)\].*blockedCreators=\[([^\]]*)\] blockedCardIds=\[([^\]]*)\] mana=(\d+)", line)
                if mm:
                    ts = datetime.strptime(mm.group(1), "%Y-%m-%d %H:%M:%S.%f").timestamp()
                    mismatch_keys.append((ts, mm.group(2), mm.group(3), mm.group(4), mm.group(5)))
    # mismatch replay: 60s rate-limit per identical state key
    last, mismatch_emitted = {}, 0
    for ts, *key in mismatch_keys:
        key = tuple(key)
        if ts - last.get(key, -1e18) >= 60:
            mismatch_emitted += 1
            last[key] = ts
    mismatch_total = tok.get("MCTS_LIVE_ROOT_ACTION_MISMATCH", 0)
    card_warn_before = kind.total() + parser_healed + parser_fail + mismatch_total
    card_warn_after = (kind.total() - identity_healed - filtered_info) + parser_fail + mismatch_emitted
    report = {
        "files": [os.path.basename(f) for f in files], "totalLines": total,
        "levels": dict(lvl), "topTokens": tok.most_common(15),
        "operatorKinds": dict(kind), "distinctWarnedCards": len(cards),
        "topCards": cards.most_common(25),
        "parserCards": parser_cards.most_common(40),
        "replay": {
            "identityHealed": identity_healed, "filteredPlayDowngradedToInfo": filtered_info,
            "parserAutoHealed": parser_healed, "parserFailClosed": parser_fail,
            "mismatchBefore": mismatch_total, "mismatchAfterRateLimit": mismatch_emitted,
            "cardWarnBefore": card_warn_before, "cardWarnAfter": card_warn_after,
            "cardWarnReductionPct": round(100 * (1 - card_warn_after / card_warn_before), 1) if card_warn_before else 0,
        },
    }
    if a.json:
        print(json.dumps(report, ensure_ascii=False, indent=2))
    else:
        print(f"files={len(files)} lines={total} levels={dict(lvl)}")
        print("topTokens:", tok.most_common(10))
        print("operatorKinds:", dict(kind), "distinctCards:", len(cards))
        print("topCards:", cards.most_common(15))
        print("replay:", json.dumps(report["replay"], ensure_ascii=False))
    return 0

if __name__ == "__main__":
    sys.exit(main())
