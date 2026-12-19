package club.xiaojiawei.hsscriptcardsdk.mcts

import club.xiaojiawei.hsscriptcardsdk.bean.Action
import club.xiaojiawei.hsscriptcardsdk.bean.AttackAction
import club.xiaojiawei.hsscriptcardsdk.bean.Card
import club.xiaojiawei.hsscriptcardsdk.bean.PlayAction
import club.xiaojiawei.hsscriptcardsdk.bean.PowerAction
import club.xiaojiawei.hsscriptcardsdk.bean.War
import club.xiaojiawei.hsscriptcardsdk.enums.CardTypeEnum

/**
 * Coarse phases for the live/receding-horizon action order. Card-specific
 * priorities still choose among actions in the same phase; this fence keeps a
 * later phase from winning the current live root.
 */
enum class MctsActionOrderPhase(val monotonicRank: Int) {
    /** A generated removal spell that can kill a visible enemy minion. */
    TACTICAL_SPELL(-1),
    /** Explicit Pirate DH exception after a hero attack. */
    POST_HERO_ATTACK_LOCATION(7),
    /** Explicit Pirate DH exception between two Cliffside activations. */
    CLIFFSIDE_HERO_ATTACK(6),
    MINION_PLAY(0),
    SPELL_PLAY(1),
    /** Hero power/attack may precede minion attacks when the deck allows it. */
    EARLY_HERO_ACTION(2),
    MINION_ATTACK(3),
    HERO_POWER(4),
    HERO_ATTACK(5),
}

/** Shared classifier for decks that explicitly opt into this action order. */
fun defaultMctsActionOrderPhase(action: Action): MctsActionOrderPhase? = when {
    action is PlayAction && action.creator?.cardType === CardTypeEnum.MINION ->
        MctsActionOrderPhase.MINION_PLAY
    action is AttackAction && action.creator?.cardType === CardTypeEnum.MINION ->
        MctsActionOrderPhase.MINION_ATTACK
    action is PowerAction && action.creator?.cardType === CardTypeEnum.HERO_POWER ->
        MctsActionOrderPhase.HERO_POWER
    action is AttackAction && action.creator?.cardType === CardTypeEnum.HERO ->
        MctsActionOrderPhase.HERO_ATTACK
    else -> null
}
/**
 * Optional, deck-specific hooks for MCTS.
 *
 * The legacy search path does not install a model.  Implementations must only
 * mutate the cloned simulation war supplied by the searcher; the live WAR is
 * never exposed here.
 */
interface MctsDecisionModel {
    data class SimulationResult(
        val expectedReward: Double = 0.0,
        val stopRollout: Boolean = false,
    )

    /** A soft timing rule. Returning true removes a card from this node. */
    fun shouldDefer(card: Card, war: War): Boolean = false

    /**
     * Optional stable diagnostic for a card that [shouldDefer] removes.
     * Implementations must return null unless they also return true from
     * [shouldDefer]; the value is telemetry only and never changes legality.
     */
    fun cardDeferralReason(card: Card, war: War): String? = null

    /** Whether a card with no parsed action may use the generic opaque action. */
    fun canCreateOpaqueAction(card: Card, war: War): Boolean = false

    /**
     * Whether a playable board card with no parsed power action may use the
     * generic opaque power action. This is primarily for locations whose
     * database entry identifies the card but has no bespoke parser plugin.
     */
    fun canCreateOpaquePowerAction(card: Card, war: War): Boolean = false

    /**
     * Whether a location played from hand must be powered immediately after
     * the live board confirms the play.  The generic MCTS harness does not
     * assume that every location has an immediate activation chain.
     */
    fun shouldImmediatelyPowerLocation(card: Card, war: War): Boolean = false

    /**
     * Whether an empty/EndTurn search result should be retried briefly because
     * the live parser is expected to publish a just-completed action's state.
     *
     * This is a perception-latency hook, not a way to keep searching forever:
     * the caller applies its normal bounded retry count.  A deck model may use
     * it for transitions such as a hero attack that unlocks a location after
     * the cooldown flag has caught up in Power.log.
     */
    fun shouldRetryAfterEmptySearch(war: War): Boolean = false

    /**
     * Some cards are created by a long game animation (for example a quest
     * reward).  The live executor may need to wait before sending the click,
     * even though the parser has already published the card in hand.
     */
    fun preDispatchWaitMillis(action: Action, war: War): Long = 0L

    /**
     * A dispatch can be valid but temporarily unconfirmed while that card's
     * creation animation is still settling.  Return true for one bounded
     * retry instead of quarantining the creator immediately.
     */
    fun shouldRetryAfterUnconfirmedDispatch(action: Action, war: War, attempt: Int): Boolean = false

    /**
     * Classify an action for the live/receding-horizon phase fence. The
     * default is deliberately opt-in: only a deck model that understands the
     * semantics of its cards should install a hard action-order fence.
     */
    fun actionOrderPhase(action: Action, war: War): MctsActionOrderPhase? = null

    /**
     * Hard legality after the generic parser has produced an action.
     *
     * This is intentionally separate from [isDeferredAction].  A deferred
     * action may become a valid last-resort choice, while an action rejected
     * here must never be resurrected when every other candidate is filtered.
     */
    fun isActionLegal(action: Action, war: War): Boolean = CardTimingPolicy.isActionLegal(action, war)

    /**
     * Allow a deck model to reopen an earlier action-order phase when a
     * resource-bridge action (for example Coin) has made that action newly
     * payable. The normal phase fence remains monotonic unless a model opts
     * into this narrow, state-backed exception.
     */
    fun allowsActionOrderReopen(action: Action, war: War): Boolean = false

    /**
     * A hard sequencing hook for actions whose timing is part of the card's
     * meaning. Returning true restricts the current node to these actions.
     */
    fun isMandatoryAction(action: Action, war: War): Boolean = false

    /**
     * Whether this candidate should be removed while another useful action
     * exists. Unlike [isMandatoryAction], this does not turn every other
     * candidate into a single forced chain.
     */
    fun isDeferredAction(action: Action, war: War): Boolean = false

    /**
     * Optional machine-readable explanation for a model-specific candidate
     * filter. The MCTS scanner calls this only for actions that the model has
     * already rejected or deferred, so an explanation cannot change legality.
     */
    fun actionFilterReason(action: Action, war: War): String? = null

    /**
     * Hard first-pass lethal gate. When the root contains one or more actions
     * that are part of a currently legal face-lethal route, the tree exposes
     * that route before applying the ordinary phase fence or soft priors.
     */
    fun isLethalAction(action: Action, war: War): Boolean = false

    /** Non-binding action prior used by the experimental expander/rollout. */
    fun actionPrior(action: Action, war: War): Double = 0.0

    /** Optional human-readable explanation for a candidate's numeric prior. */
    fun actionPriorReason(action: Action, war: War): String? = null

    /** Apply deterministic effects that happen before the action resolves. */
    fun beforeSimulatedAction(war: War, action: Action): SimulationResult = SimulationResult()

    /** Allow a deck model to veto a card-specific simulated turn-start trigger. */
    fun shouldSimulateTurnStart(card: Card, war: War): Boolean = true

    /** Allow a deck model to keep an illegal/stale action out of simulation. */
    fun shouldSimulateAction(action: Action, war: War): Boolean = true

    /** Apply deterministic effects and expected-only rewards after resolution. */
    fun afterSimulatedAction(before: War, after: War, action: Action): SimulationResult = SimulationResult()

    /** State features that are not represented by the generic score calculator. */
    fun scoreAdjustment(war: War): Double = 0.0

    /**
     * Additional score for a discovered complete turn plan. The default is
     * zero so existing strategies retain their current root selection. This
     * hook is intentionally plan-level rather than card-ID-specific: it can
     * reward resource-efficient plans without forcing a particular card order.
     */
    fun turnPlanAdjustment(root: War, terminal: War, path: List<Action>): Double = 0.0
}
