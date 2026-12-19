# Card database auto-update

- Source: HearthstoneJSON zhCN full list, `https://api.hearthstonejson.com/v1/latest/zhCN/cards.json` (same locale as shipped `hs_cards.db`; no credentials).
- Schedule: check 30s after startup, then every 24h. Conditional ETag/Last-Modified request; 304 = no download.
- Merge: upstream rows overwrite by `cardId` (new cards + balance patches: cost/attack/health/text/mechanics/etc.); local-only legacy/token rows retained.
- Safety: count floor 30,000, unique ids, required id/name/set/dbfId, >5% shrink rejected, SQLite integrity check, backup (keep 3), atomic swap. Any failure keeps old DB. Locked DB stages `.pending`, applied next startup.
- State: `hs_cards.db.update.json` beside DB (last check/update, ETag, Last-Modified, SHA256, counts). Logs: `CARD_DB_AUTO_UPDATE ...`.
- Manual button in Developer settings only forces a check now; no manual update needed.
- Repo snapshot: `hs_cards.db` + `card-db-version.json` (source version/counts at refresh time). Runtime DB may be newer than repo snapshot between releases; that is expected.
