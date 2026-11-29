# Beta deck-selection safety

The Beta strategy defaults are slot bindings, not deck-identity bindings:

- Pirate Demon Hunter MCTS: slot 1
- Pirate Warrior MCTS: slot 2
- Elemental Mage MCTS: slot 3

The current Hearthstone `Decks.log` listener does not provide a reliable
pre-queue slot-to-deck identity. In particular, the observed v4.16.847 run had
an empty `Decks.log` at startup, while the resulting Power.log proved a Hunter
hero (`HERO_08a`) after the configured Elemental Mage slot-3 click. Therefore
the safe operator prerequisite remains: slot 3 must actually contain the
Elemental Mage deck in the Hearthstone client. The script must not infer that
from the slot number alone.

The source-level prevention is fail-closed for the input race that produced the
incident. The deck-page click and the explicit slot click now return their real
dispatch result; queue start is skipped unless both are accepted. A
`DECK_POSITION_SELECTION ... accepted=true` line and a
`DECK_SELECTION_INPUT ... decision=ALLOW_START permitIssued=true` line are
required before a matching attempt. The permit is bound to the exact strategy,
slot, PID, and HWND and is consumed once at the first Start dispatch. A
rejected click (including terminal-result cleanup, pause, focus, or
stale-window denial) cannot leave the prior deck selected and still continue to
queue; a recovery caller without the permit is also blocked.

The generic `STARTUP_INPUT_READINESS_CONFIRMED ... proof=MATCHMAKING_START_ONLY`
observation is deliberately insufficient by itself. It proves only that a
fresh Start control was visible on the exact client; it does not prove that the
configured deck transaction was accepted. Every production queue consumer now
passes through the same one-use selection permit before any Start click. The
permit also does not claim to prove the deck's class, because the current
client-side pre-queue feed exposes no reliable slot identity.

This does not claim that a successful Windows click proves the deck's class.
After deployment, verify the configured slot in the Hearthstone deck screen and
verify the first authoritative Power.log hero/class before counting a Casual
game. A Hunter hero is invalid for the Elemental Mage run and must remain
excluded from the three-game acceptance count.
