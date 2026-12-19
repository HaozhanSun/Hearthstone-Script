package club.xiaojiawei.hsscriptstrategysdk.deck

import club.xiaojiawei.hsscriptstrategysdk.DeckStrategy
import club.xiaojiawei.hsscriptcardsdk.bean.EmptyAction
import club.xiaojiawei.hsscriptcardsdk.bean.Action
import club.xiaojiawei.hsscriptcardsdk.bean.AttackAction
import club.xiaojiawei.hsscriptcardsdk.bean.InitAction
import club.xiaojiawei.hsscriptcardsdk.bean.MCTSArg
import club.xiaojiawei.hsscriptcardsdk.mcts.MonteCarloTreeNode
import club.xiaojiawei.hsscriptcardsdk.bean.PlayAction
import club.xiaojiawei.hsscriptcardsdk.bean.PowerAction
import club.xiaojiawei.hsscriptcardsdk.bean.TurnOverAction
import club.xiaojiawei.hsscriptcardsdk.bean.War
import club.xiaojiawei.hsscriptcardsdk.bean.Card
import club.xiaojiawei.hsscriptcardsdk.CardAction
import club.xiaojiawei.hsscriptbase.config.log
import club.xiaojiawei.hsscriptbase.const.BuildInfo
import club.xiaojiawei.hsscriptbase.util.DiagnosticLogChannelPolicy
import club.xiaojiawei.hsscriptbase.util.DiagnosticLogRateLimiter
import club.xiaojiawei.hsscriptbase.util.RandomUtil
import club.xiaojiawei.hsscriptcardsdk.mcts.MonteCarloTreeSearch
import club.xiaojiawei.hsscriptcardsdk.mcts.CardTimingPolicy
import club.xiaojiawei.hsscriptcardsdk.mcts.CoinActionPolicy
import club.xiaojiawei.hsscriptcardsdk.mcts.MctsDecisionModel
import club.xiaojiawei.hsscriptcardsdk.mcts.MctsDecisionExplanation
import club.xiaojiawei.hsscriptcardsdk.mcts.MctsActionUiText
import club.xiaojiawei.hsscriptcardsdk.mcts.MctsReplayTrace
import club.xiaojiawei.hsscriptcardsdk.mcts.MctsLethalTelemetry
import club.xiaojiawei.hsscriptcardsdk.mcts.MctsActionOrderPhase
import club.xiaojiawei.hsscriptcardsdk.mcts.MctsTurnPhaseFence
import club.xiaojiawei.hsscriptcardsdk.mcts.MctsActionAvailability
import club.xiaojiawei.hsscriptcardsdk.mcts.MctsCardDiagnostics
import club.xiaojiawei.hsscriptcardsdk.mcts.MctsOperatorWarningDeduper
import club.xiaojiawei.hsscriptcardsdk.status.WAR
import club.xiaojiawei.hsscriptcardsdk.enums.CardTypeEnum

private const val BLINDEYE_JUDGE_CARD_ID = "MAW_008"
private const val BLINDEYE_JUDGE_ANIMATION_WAIT_MILLIS = 5_000L

/**
 * Blindeye Judge draws cards for both players and its board transition is
 * longer than an ordinary card play. Keep this check at the executor layer
 * so both normal and receding-horizon MCTS paths receive the same guard.
 */
internal fun requiresBlindeyeJudgeAnimationWait(action: Action): Boolean {
    if (action !is PlayAction) return false
    val cardId = action.creator?.cardId ?: return false
    return cardId == BLINDEYE_JUDGE_CARD_ID ||
        cardId == "CORE_$BLINDEYE_JUDGE_CARD_ID" ||
        cardId.startsWith("${BLINDEYE_JUDGE_CARD_ID}t") ||
        cardId.startsWith("CORE_${BLINDEYE_JUDGE_CARD_ID}t")
}

internal class ImmediateLocationFenceState {
    var pendingCreatorId: String? = null
        private set

    fun observeConfirmedPlay(
        action: Action,
        decisionModel: MctsDecisionModel?,
        war: War,
    ): String? {
        if (action !is PlayAction) return null
        val creatorId = action.creator
            ?.takeIf { decisionModel?.shouldImmediatelyPowerLocation(it, war) == true }
            ?.entityId
            ?.takeIf { it.isNotBlank() }
            ?: return null
        pendingCreatorId = creatorId
        return creatorId
    }

    fun observeConfirmedPower(action: Action): String? {
        if (action !is PowerAction || action.creator?.entityId != pendingCreatorId) return null
        val creatorId = pendingCreatorId
        pendingCreatorId = null
        return creatorId
    }
}

/**
 * 蒙特卡洛树搜索算法
 * @author 肖嘉威
 * @date 2025/1/22 17:04
 */
abstract class MCTSDeckStrategy : DeckStrategy() {
    private val actionSkipLogRateLimiter = DiagnosticLogRateLimiter(intervalMs = 60_000L)
    private val mismatchLogRateLimiter = DiagnosticLogRateLimiter(intervalMs = 60_000L)
    private val operatorWarningDeduper = MctsOperatorWarningDeduper()
    @Volatile private var filteredPlayInfoCount: Long = 0L
    private val maxEmptySearchRescans = 3
    // Power.log can lag the hero-attack confirmation by roughly 700ms in a
    // real Cliffside turn. Keep this retry budget separate from ordinary MCTS
    // replans so a parser transition cannot be mistaken for EndTurn.
    private val maxPerceptionRescans = 8
    private val perceptionRescanDelayMillis = 120L
    private val lateConfirmationWindowMillis = 900L
    @Volatile
    private var lastExperimentalTurnHadUnconfirmedDispatch = false

    @Volatile
    private var lastExperimentalTurnProducedAction = false

    @Volatile
    private var activeDecisionModel: MctsDecisionModel? = null

    private fun logSkippedAction(action: Action, step: Int, reason: String, warning: Boolean) {
        val beta = DiagnosticLogChannelPolicy.betaNoiseReductionEnabled(BuildInfo.RELEASE_CHANNEL)
        val actionKey = listOf(reason, action.javaClass.simpleName, action.creator?.cardId.orEmpty()).joinToString("|")
        val repeat = if (beta) actionSkipLogRateLimiter.observe(actionKey) else null
        if (repeat?.emit == false) return
        val suppressed = repeat?.suppressedSinceLastEmission ?: 0
        val message = "MCTS_EXPERIMENT_ACTION_SKIPPED strategy=${name()} " +
            "action=${describeAction(action)} step=$step reason=$reason suppressedRepeats=$suppressed"
        if (warning) log.warn { message } else log.info { message }
    }

    private fun observeDecisionExplanation(war: War, explanation: MctsDecisionExplanation) {
        if (!hasDecisionExplanationUi()) return
        val gameKey = war.startTime.takeIf { it > 0L }?.toString()
            ?: "war-${System.identityHashCode(war)}"
        explanation.operatorWarnings.forEach { warning ->
            if (!operatorWarningDeduper.shouldEmit(gameKey, warning)) return@forEach
            val kind = when {
                warning.identityIncomplete && warning.reasonCodes.isNotEmpty() -> "IDENTITY_FILTERED"
                warning.identityIncomplete -> "IDENTITY"
                else -> "FILTERED_PLAY"
            }
            val message = "MCTS_OPERATOR_WARNING name=${warning.cardName} kind=$kind " +
                "reason=${warning.reasonCodes.joinToString(",")} " +
                "cardId=${warning.cardId} entityId=${warning.entityId} " +
                "decisionId=${explanation.decisionId}"
            // FILTERED_PLAY is the decision model deliberately holding a
            // known card (Dec 18, 2026: 89/99 decision-model-illegal-action,
            // 10 hook timing). That is policy, not an error: INFO + summary
            // counter. Only unresolved identity stays WARN.
            if (kind == "FILTERED_PLAY") {
                filteredPlayInfoCount++
                log.info { "$message filteredPlayTotal=$filteredPlayInfoCount" }
            } else {
                log.warn { message }
            }
        }
    }

    private val experimentalTurnState = MctsTurnSessionState()

    /** Deck-specific Discover rules narrow offered choices before shared ranking. */
    open fun discoverCandidateOverride(
        cards: List<Card>,
        hand: List<Card>,
        nextTurnMana: Int,
        nextTurnNumber: Int,
    ): MctsDiscoverCandidateOverride? = null

    fun hasUnconfirmedExperimentalDispatch(): Boolean =
        lastExperimentalTurnHadUnconfirmedDispatch

    /**
     * The app-side turn-end guard must not resurrect stale residual creators
     * after a fresh MCTS pass returned only EndTurn/no action.  In that case
     * the strategy has already reconciled the live state and the guard may
     * safely finish the turn.
     */
    fun hasLastExperimentalTurnProducedAction(): Boolean =
        lastExperimentalTurnProducedAction

    fun currentExperimentalTurnCycle(): Int = experimentalTurnState.cycle

    /**
     * Creators whose last live dispatch produced no observable confirmation
     * in this turn.  The app-side MCTS end-turn observer uses this set to
     * avoid re-planning an action that this strategy has already quarantined.
     */
    fun suppressedExperimentalCreatorIds(): Set<String> = experimentalTurnState.suppressedCreatorIds()

    /** Card-id fallback quarantines for entities whose live id is unavailable. */
    fun suppressedExperimentalCardIds(): Set<String> = experimentalTurnState.suppressedCardIds()

    /**
     * Return only creators for which the same live action model used by MCTS
     * can currently expose an executable action.  This prevents the app-side
     * end-turn check from treating a partially parsed card with a fitting
     * printed cost as actionable when MCTS has no action to dispatch.
     */
    fun actionableCreatorIds(
        war: War,
        purpose: String = "mcts-live-scan",
        blockWeaponPlays: Boolean = false,
    ): Set<String> {
        val me = war.me
        val model = activeDecisionModel
        if (model != null) {
            // The app-side end-turn scan can run before the next experimental
            // planning pass. Refresh the session identity here as well so a
            // stale model cannot carry suppression/weapon state into a new
            // game that starts on the same turn number.
            experimentalTurnState.begin(experimentalSessionKey(war))
        }
        val suppressed = suppressedExperimentalCreatorIds()
        val suppressedCardIds = suppressedExperimentalCardIds()
        val weaponAlreadyPlayedThisTurn = blockWeaponPlays || experimentalTurnState.weaponPlayed
        val result = linkedSetOf<String>()
        val decisions = mutableListOf<Map<String, Any?>>()
        fun decision(details: Map<String, Any?>) {
            decisions += details
        }
        fun isLiveActionLegal(action: Action): Boolean =
            CardTimingPolicy.isActionLegal(action, war) && model?.isActionLegal(action, war) != false
        me.handArea.cards.forEach { card ->
            if (weaponAlreadyPlayedThisTurn && card.cardType === CardTypeEnum.WEAPON) {
                decision(mapOf("kind" to "HAND_CARD", "cardId" to card.cardId, "entityId" to card.entityId, "outcome" to "FILTERED", "reason" to "weapon-already-played-this-turn"))
                return@forEach
            }
            if (card.entityId in suppressed) {
                decision(mapOf("kind" to "HAND_CARD", "cardId" to card.cardId, "entityId" to card.entityId, "outcome" to "FILTERED", "reason" to "suppressed-after-unconfirmed-dispatch"))
                return@forEach
            }
            if (card.entityId.isBlank() && card.cardId in suppressedCardIds) {
                decision(mapOf("kind" to "HAND_CARD", "cardId" to card.cardId, "entityId" to card.entityId, "outcome" to "FILTERED", "reason" to "suppressed-card-after-unconfirmed-dispatch"))
                return@forEach
            }
            val snapshotStatus = MctsCardDiagnostics.snapshotStatus(card)
            if (MctsCardDiagnostics.isFatalSnapshot(snapshotStatus)) {
                decision(
                    mapOf(
                        "kind" to "HAND_CARD",
                        "cardId" to card.cardId,
                        "entityId" to card.entityId,
                        "outcome" to "FILTERED",
                        "reason" to "invalid-entity-snapshot:${snapshotStatus.name}",
                    ),
                )
                return@forEach
            }
            if (!MctsActionAvailability.isCostPayable(card.cost, me.usableResource)) {
                decision(mapOf("kind" to "HAND_CARD", "cardId" to card.cardId, "entityId" to card.entityId, "cost" to card.cost, "mana" to me.usableResource, "outcome" to "FILTERED", "reason" to "insufficient-mana"))
                return@forEach
            }
            if (card.isCoinCard && !CoinActionPolicy.hasImmediatePayoff(war)) {
                decision(mapOf("kind" to "HAND_CARD", "cardId" to card.cardId, "entityId" to card.entityId, "outcome" to "FILTERED", "reason" to "coin-has-no-immediate-payoff"))
                return@forEach
            }
            if (MctsActionAvailability.isPermanentPlayBlockedByFullBoard(card.cardType, me.playArea.isFull)) {
                decision(mapOf("kind" to "HAND_CARD", "cardId" to card.cardId, "entityId" to card.entityId, "outcome" to "FILTERED", "reason" to "board-full-for-permanent"))
                return@forEach
            }
            // Mirror MonteCarloTreeNode exactly: timing deferral is not a
            // legality bypass, and the default timing policy must also apply
            // when a strategy has no deck-specific model.
            val shouldDefer = model?.shouldDefer(card, war)
                ?: CardTimingPolicy.shouldDefer(card, war)
            if (shouldDefer) {
                val deferralReason = model?.cardDeferralReason(card, war)
                    ?: if (CardTimingPolicy.isEndOfTurnCostReductionCard(card)) {
                        "dynamic-cost-reduction-deferred"
                    } else {
                        "decision-model-should-defer"
                    }
                decision(mapOf("kind" to "HAND_CARD", "cardId" to card.cardId, "entityId" to card.entityId, "outcome" to "FILTERED", "reason" to deferralReason))
                return@forEach
            }
            val parsedResult = runCatching { card.action.generatePlayActions(war, me) }
            val parsedActions = parsedResult.getOrElse {
                decision(mapOf("kind" to "HAND_CARD", "cardId" to card.cardId, "entityId" to card.entityId, "outcome" to "FILTERED", "reason" to "play-action-generation-error:${it::class.java.simpleName}"))
                emptyList()
            }
            if (parsedResult.isFailure) return@forEach
            val requiresDescriptionAction = MctsCardDiagnostics.requiresDescriptionAction(card)
            val parserSensitiveGenericAction = card.action.common && requiresDescriptionAction &&
                (model != null || card.isUncertain)
            val braveOpaqueFallback = MctsCardDiagnostics.braveOpaqueFallbackAllowed(card)
            val opaqueAllowed = (model?.canCreateOpaqueAction(card, war) == true || braveOpaqueFallback) &&
                (parsedActions.isEmpty() || parserSensitiveGenericAction)
            val actionRoute = MctsCardDiagnostics.actionRoute(
                snapshotStatus = snapshotStatus,
                requiresDescriptionAction = requiresDescriptionAction,
                actionIsCommon = card.action.common,
                parsedActionCount = parsedActions.size,
                opaqueFallbackAllowed = opaqueAllowed,
                decisionModelInstalled = model != null,
                opaqueFallbackBlockReason = if (opaqueAllowed) null else MctsCardDiagnostics.opaqueFallbackBlockReason(card),
            )
            val hasLegalParsedAction = parsedActions.any {
                isLiveActionLegal(it) && model?.isDeferredAction(it, war) != true
            }
            val routeIsLiveActionable = MctsCardDiagnostics.isLiveActionableRoute(
                actionRoute,
                hasLegalParsedAction,
            )
            val parsed = routeIsLiveActionable && actionRoute != "OPAQUE_FALLBACK"
            val deferredParsed = parsedActions.count {
                !isLiveActionLegal(it) || model?.isDeferredAction(it, war) == true
            }
            val opaque = routeIsLiveActionable && actionRoute == "OPAQUE_FALLBACK"
            // Match MonteCarloTreeNode exactly: an opaque action is only a
            // fallback when the parser produced no action at all.  A parsed
            // action that the model deliberately deferred (for example
            // Blindeye Judge) must not be reintroduced by this fallback.
            if (parsed || opaque) {
                result += card.entityId
            }
            decision(
                mapOf(
                    "kind" to "HAND_CARD",
                    "cardId" to card.cardId,
                    "name" to MctsCardDiagnostics.displayName(card),
                    "entityId" to card.entityId,
                    "sourceZone" to "HAND",
                    "snapshotStatus" to snapshotStatus.name,
                    "cost" to card.cost,
                    "mana" to me.usableResource,
                    "rawPlayActions" to parsedActions.size,
                    "modelDeferredActions" to deferredParsed,
                    "opaqueFallback" to opaque,
                    "route" to actionRoute,
                    "safeAction" to MctsCardDiagnostics.safeAction(actionRoute),
                    "outcome" to if (parsed || opaque) "ACTIONABLE" else "FILTERED",
                    "reason" to when {
                        parsed -> "parsed-play-action"
                        opaque && braveOpaqueFallback -> "brave-opaque-fallback"
                        opaque -> "opaque-fallback"
                        else -> "no-live-play-action"
                    },
                ),
            )
        }
        me.playArea.cards.forEach { card ->
            if (card.entityId in suppressed) {
                decision(mapOf("kind" to "BOARD_CARD", "cardId" to card.cardId, "entityId" to card.entityId, "outcome" to "FILTERED", "reason" to "suppressed-after-unconfirmed-dispatch"))
                return@forEach
            }
            if (card.canAttack()) {
                val attackResult = runCatching { card.action.generateAttackActions(war, me) }
                val attackActions = attackResult.getOrElse { emptyList() }
                if (attackActions.any {
                        isLiveActionLegal(it) && model?.isDeferredAction(it, war) != true
                    }) {
                    result += card.entityId
                }
                decision(mapOf("kind" to "BOARD_CARD", "cardId" to card.cardId, "entityId" to card.entityId, "rawAttackActions" to attackActions.size, "outcome" to if (attackActions.any { isLiveActionLegal(it) && model?.isDeferredAction(it, war) != true }) "ACTIONABLE" else "FILTERED", "reason" to if (attackResult.isFailure) "attack-action-generation-error:${attackResult.exceptionOrNull()!!::class.java.simpleName}" else "attack-actions"))
            }
            if (card.canPower()) {
                val powerResult = runCatching { card.action.generatePowerActions(war, me) }
                val powerActions = powerResult.getOrElse { emptyList() }
                if (powerActions.any {
                        isLiveActionLegal(it) && model?.isDeferredAction(it, war) != true
                    }) {
                    result += card.entityId
                }
                decision(mapOf("kind" to "BOARD_CARD", "cardId" to card.cardId, "entityId" to card.entityId, "rawPowerActions" to powerActions.size, "outcome" to if (powerActions.any { isLiveActionLegal(it) && model?.isDeferredAction(it, war) != true }) "ACTIONABLE" else "FILTERED", "reason" to if (powerResult.isFailure) "power-action-generation-error:${powerResult.exceptionOrNull()!!::class.java.simpleName}" else "power-actions"))
            }
            val opaquePower = model?.canCreateOpaquePowerAction(card, war) == true
            if (opaquePower) result += card.entityId
            if (opaquePower) decision(mapOf("kind" to "BOARD_CARD", "cardId" to card.cardId, "entityId" to card.entityId, "outcome" to "ACTIONABLE", "reason" to "opaque-power-fallback"))
            if (card.cardType === CardTypeEnum.LOCATION && card.entityId !in result) {
                decision(
                    mapOf(
                        "kind" to "LOCATION",
                        "cardId" to card.cardId,
                        "entityId" to card.entityId,
                        "outcome" to "FILTERED",
                        "reason" to when {
                            !card.isAlive() -> "not-alive"
                            card.isLocationActionCooldown -> "location-cooldown"
                            !card.canPower() -> "not-powerable"
                            else -> "power-action-filtered"
                        },
                        "cooldown" to card.isLocationActionCooldown,
                        "canPower" to card.canPower(),
                    ),
                )
            }
        }
        me.playArea.hero?.let { hero ->
            if (hero.entityId in suppressed) {
                decision(mapOf("kind" to "HERO", "entityId" to hero.entityId, "outcome" to "FILTERED", "reason" to "suppressed-after-unconfirmed-dispatch"))
                return@let
            }
            val weaponAttack = me.playArea.weapon?.atc ?: 0
            val heroCanAttackIgnoringAttack = hero.canAttack(ignoreAtc = true)
            val weaponBackedAttack = weaponAttack > 0 && heroCanAttackIgnoringAttack
            val attackableByState = hero.canAttack() || weaponBackedAttack
            val attackResult = if (attackableByState) {
                runCatching { hero.action.generateAttackActions(war, me) }
            } else null
            val attackActions = attackResult?.getOrElse { emptyList() }.orEmpty()
            val generatedHeroAttack = attackActions.any { isLiveActionLegal(it) }
            // A weapon-backed attack can be visible in the parsed state one
            // poll before the target action generator catches up. Keep the
            // hero creator actionable in that narrow case so the end-turn
            // guard blocks a premature click and the next live replan can
            // recover the attack action. This is deliberately not applied to
            // an ordinary hero attack with no generated target action.
            val staleWeaponBackedSignal = weaponBackedAttack && attackActions.isEmpty()
            if (generatedHeroAttack || staleWeaponBackedSignal) result += hero.entityId
            decision(
                mapOf(
                    "kind" to "HERO",
                    "entityId" to hero.entityId,
                    "outcome" to if (hero.entityId in result) "ACTIONABLE" else "FILTERED",
                    "reason" to when {
                        attackResult?.isFailure == true -> "attack-action-generation-error:${attackResult.exceptionOrNull()!!::class.java.simpleName}"
                        hero.entityId in result && staleWeaponBackedSignal -> "weapon-backed-no-generated-attack-actions"
                        hero.entityId in result && weaponBackedAttack && !hero.canAttack() -> "weapon-backed-attack-actions"
                        hero.entityId in result -> "attack-actions"
                        weaponBackedAttack -> "weapon-backed-no-generated-attack-actions"
                        else -> "no-attack-actions-or-not-attackable"
                    },
                    "heroAttack" to hero.atc,
                    "weaponAttack" to weaponAttack,
                    "heroCanAttackIgnoringAttack" to heroCanAttackIgnoringAttack,
                    "rawAttackActions" to attackActions.size,
                ),
            )
        }
        me.playArea.power?.let { power ->
            if (power.entityId in suppressed) {
                decision(mapOf("kind" to "HERO_POWER", "entityId" to power.entityId, "outcome" to "FILTERED", "reason" to "suppressed-after-unconfirmed-dispatch"))
                return@let
            }
            if (MctsActionAvailability.isHeroPowerPlayable(power.cost, me.usableResource, power.canPower()) && runCatching {
                    power.action.generatePowerActions(war, me)
                        .any { isLiveActionLegal(it) && model?.isDeferredAction(it, war) != true }
                }.getOrDefault(false)
            ) result += power.entityId
            val opaquePower = model?.canCreateOpaquePowerAction(power, war) == true
            if (opaquePower) result += power.entityId
            decision(mapOf("kind" to "HERO_POWER", "entityId" to power.entityId, "outcome" to if (power.entityId in result) "ACTIONABLE" else "FILTERED", "reason" to if (opaquePower) "opaque-power-fallback" else "power-actions-or-not-powerable"))
        }
        MctsReplayTrace.record(
            war,
            "live_actionability_scan",
            "full live action scan completed before end-turn decision",
            mapOf(
                "strategy" to name(),
                "purpose" to purpose,
                "mana" to me.usableResource,
                "resources" to me.resources,
                "usedResources" to me.usedResources,
                "boardSlotsFree" to (me.playArea.maxSize - me.playArea.cards.size).coerceAtLeast(0),
                "actionableCreatorIds" to result,
                "clickableLocations" to me.playArea.cards
                    .filter { it.cardType === CardTypeEnum.LOCATION }
                    .map {
                        val actionable = it.entityId in result
                        mapOf(
                            "cardId" to it.cardId,
                            "entityId" to it.entityId,
                            "cooldown" to it.isLocationActionCooldown,
                            "canPower" to it.canPower(),
                            "actionable" to actionable,
                            "freeSlots" to (me.playArea.maxSize - me.playArea.cards.size).coerceAtLeast(0),
                            "reason" to when {
                                !it.isAlive() -> "not-alive"
                                actionable -> "parsed-or-opaque-power-action"
                                it.isLocationActionCooldown -> "location-cooldown"
                                !it.canPower() -> "not-powerable"
                                else -> "power-action-filtered"
                            },
                        )
                    },
                "decisions" to decisions,
            ),
        )
        return result
    }

    override fun executeOutCard() {
        val war = WAR
        val mctsArgList = executeMCTSOutCard(war)
        MctsReplayTrace.record(
            war,
            "turn_controller_started",
            "MCTS began planning from the live turn state",
            mapOf("strategy" to name(), "argumentCount" to mctsArgList.size),
        )
        val experimentalArg = mctsArgList.firstOrNull { it.experimentalSearch }
        if (experimentalArg != null) {
            activeDecisionModel = experimentalArg.decisionModel
            executeExperimentalTurn(war, experimentalArg)
            return
        }
        // A strategy instance can be reused after an experimental strategy or
        // after a strategy switch. Do not let the previous model/session
        // influence the legacy path or its end-turn scan.
        activeDecisionModel = null
        experimentalTurnState.clear()
        val monteCarloTreeSearch = MonteCarloTreeSearch()
        var execTime = 0L
        val size = mctsArgList.size
        var i = 0
        while (i < size) {
            val start = System.currentTimeMillis()
            try {
                val mctsArg = mctsArgList[i]
                var currentDecisionExplanation: MctsDecisionExplanation? = null
                val arg =
                    MCTSArg(
                        mctsArg.endMillisTime + execTime,
                        mctsArg.turnCount,
                        mctsArg.turnFactor,
                        mctsArg.countPerTurn,
                        mctsArg.scoreCalculator,
                        mctsArg.enableMultiThread,
                        mctsArg.debugName,
                        mctsArg.decisionModel,
                        mctsArg.experimentalSearch,
                        mctsArg.experimentalTurnBudgetMillis,
                        mctsArg.experimentalActionBudgetMillis,
                        mctsArg.rootSelectionPolicy,
                        {
                            currentDecisionExplanation = it
                            observeDecisionExplanation(war, it)
                        },
                    )
                if (arg.debugName.isNotBlank()) {
                    log.info {
                        "MCTS_DEBUG_DECISION strategy=${name()} phase=${i + 1}/$size " +
                            "turn=${war.me.turn} mana=${war.me.usableResource}/${war.me.resources} " +
                            "hand=${war.me.handArea.cards.joinToString(prefix = "[", postfix = "]") { describeActionCard(it) }} " +
                            "priority=合法动作→MCTS模拟→完整路径最终状态评分；" +
                                "专用动作时序模型=${if (arg.decisionModel != null) "开启" else "关闭"}"
                    }
                }
                val bestNodes = monteCarloTreeSearch.searchBestNode(war, arg).filter { it.applyAction !is EmptyAction }
                log.info { "思考耗时：${System.currentTimeMillis() - start}ms，执行动作数：${bestNodes.size}，得分：${bestNodes.lastOrNull()?.state?.score?:"--"}" }
                if (bestNodes.isEmpty()) {
                    MctsReplayTrace.record(
                        war,
                        "turn_end_candidate",
                        "the search returned an empty executable path",
                        mapOf(
                            "strategy" to name(),
                            "phase" to i + 1,
                            "mana" to war.me.usableResource,
                            "handSize" to war.me.handArea.cards.size,
                        ),
                    )
                }
                if (arg.debugName.isNotBlank()) {
                    log.info {
                        "MCTS_DEBUG_SELECTED strategy=${name()} phase=${i + 1}/$size " +
                            "path=${bestNodes.mapIndexed { index, node ->
                                val triggers = node.simulatedFreeSummons.joinToString { summon ->
                                    "免费召唤${summon.card.entityName.ifBlank { summon.card.cardId }}"
                                }
                                "${index + 1}.${describeAction(node.applyAction)}" +
                                    triggers.takeIf { it.isNotBlank() }?.let { "[$it]" }.orEmpty()
                            }.joinToString(" -> ").ifBlank { "(无可执行动作，仅结束回合)" }} " +
                            "reason=搜索返回的最佳完整模拟路径；最终节点状态评分最高"
                    }
                }
                var continueCurrent = false
                for (action in bestNodes) {
                    val applyAction = action.applyAction
                    if (!CardTimingPolicy.isActionLegal(applyAction, war) ||
                        arg.decisionModel?.isActionLegal(applyAction, war) == false
                    ) {
                        log.warn {
                            "MCTS_LEGACY_ACTION_SKIPPED strategy=${name()} " +
                                "action=${describeAction(applyAction)} phase=${i + 1} " +
                                "reason=live-legality-changed-before-dispatch"
                        }
                        MctsReplayTrace.record(
                            war,
                            "controller_branch",
                            "legacy MCTS action rejected by live legality recheck",
                            mapOf(
                                "strategy" to name(),
                                "phase" to i + 1,
                                "action" to describeAction(applyAction),
                                "reason" to "live-legality-changed-before-dispatch",
                                "decisionExplanation" to currentDecisionExplanation?.toRecord(),
                            ),
                        )
                        continueCurrent = true
                        break
                    }
                    val before = stateFingerprint(war)
                    MctsReplayTrace.record(
                        war,
                        "action_dispatched",
                        "live executor dispatched the selected MCTS path action",
                        MctsReplayTrace.actionOutcomeDetails(action, "DISPATCHED") + mapOf(
                            "strategy" to name(),
                            "phase" to i + 1,
                            "action" to describeAction(applyAction),
                            "pathLength" to bestNodes.size,
                            "pathIndex" to bestNodes.indexOf(action) + 1,
                            "decisionExplanation" to explanationForActualAction(applyAction, currentDecisionExplanation)?.toRecord(),
                            "stateBefore" to before,
                        ),
                    )
                    waitForPreDispatchAnimation(arg.decisionModel, applyAction, war, "legacy")
                    applyAction.exec.accept(war)
                    if (shouldShowUserFacingExplanation(applyAction) &&
                        stateFingerprint(war) != before
                    ) {
                        val explanation = explanationForActualAction(applyAction, currentDecisionExplanation)
                        log.info {
                            if (hasDecisionExplanationUi()) {
                                "MCTS_DECISION_EXPLANATION " +
                                    (explanation?.toUiLine() ?: "${MctsActionUiText.describe(applyAction)}\n备选：没有可验证的备选")
                            } else {
                                (explanation?.toLegacyUiLine() ?: "MCTS决策说明不可用") + "；已派发出牌=${describeAction(applyAction)}"
                            }
                        }
                    }
                    MctsReplayTrace.record(
                        war,
                        "action_dispatch_returned",
                        "live action callback returned; the next search will re-read state",
                        MctsReplayTrace.actionOutcomeDetails(action, "CALLBACK_RETURNED") + mapOf(
                            "strategy" to name(),
                            "phase" to i + 1,
                            "action" to describeAction(applyAction),
                            "stateChangedImmediately" to (stateFingerprint(war) != before),
                            "stateBefore" to before,
                            "stateAfter" to stateFingerprint(war),
                        ),
                    )
                    waitForBlindeyeJudgeAnimation(applyAction)
                    if (applyAction.recalculate) {
                        Thread.sleep(RandomUtil.getActionInterval(1500).toLong())
                        continueCurrent = true
                        break
                    }
                }
                if (continueCurrent) continue
                if (i < size - 1) {
                    Thread.sleep(RandomUtil.getActionInterval(1500).toLong())
                }
                i++
            } finally {
                execTime += (System.currentTimeMillis() - start)
                System.gc()
            }

        }
    }

    /**
     * Experimental strategies use receding-horizon control: search one
     * action, execute only that action, wait for the live state to change,
     * then search again. This keeps random cannon shots, Discover, draws and
     * board-space changes from invalidating a long simulated path.
     */
    private fun executeExperimentalTurn(war: War, template: MCTSArg) {
        lastExperimentalTurnHadUnconfirmedDispatch = false
        lastExperimentalTurnProducedAction = false
        experimentalTurnState.begin(experimentalSessionKey(war))
        var cycle = experimentalTurnState.nextCycle()
        var weaponPlayedThisTurn = experimentalTurnState.weaponPlayed
        val phaseFence = MctsTurnPhaseFence(cycle)
        val turnDeadline = System.currentTimeMillis() + template.experimentalTurnBudgetMillis
        val search = MonteCarloTreeSearch()
        var actionCount = 0
        val unconfirmedRetryCounts = mutableMapOf<String, Int>()
        var emptySearchRescans = 0
        var immediateLocationRetries = 0
        var currentDecisionExplanation: MctsDecisionExplanation? = null
        val immediateLocationFence = ImmediateLocationFenceState()
        val blockedCreatorIds = suppressedExperimentalCreatorIds().toMutableSet()
        val blockedCardIds = suppressedExperimentalCardIds().toMutableSet()
        while (war.isMyTurn && System.currentTimeMillis() < turnDeadline && actionCount < 16) {
            val searchStart = System.currentTimeMillis()
            // Record the lethal snapshot before searching for an action as
            // well as at the dispatch boundary.  A search may return an
            // empty/EndTurn result, and that must not hide a state in which
            // the visible friendly attack already reaches the enemy hero.
            MctsLethalTelemetry.recordSafely(
                war,
                name(),
                actionCount + 1,
                null,
            )
            val actionDeadline = minOf(
                turnDeadline,
                searchStart + template.experimentalActionBudgetMillis,
            )
            val phaseDecisionModel = template.decisionModel?.let { model ->
                if (blockedCreatorIds.isEmpty() && !weaponPlayedThisTurn && !phaseFence.isActive()) model
                else TemporarilyBlockedActionModel(model, blockedCreatorIds, blockedCardIds, weaponPlayedThisTurn, phaseFence)
            }
            val freeSlotsForImmediateLocation =
                (war.me.playArea.maxSize - war.me.playArea.cards.size).coerceAtLeast(0)
            val immediateLocationFenceId = immediateLocationFence.pendingCreatorId?.takeIf { creatorId ->
                freeSlotsForImmediateLocation >= 2 &&
                    war.me.playArea.cards.any { card ->
                        card.entityId == creatorId &&
                            card.cardType === CardTypeEnum.LOCATION &&
                            card.isAlive()
                    }
            }
            val decisionModel = immediateLocationFenceId?.let { creatorId ->
                phaseDecisionModel?.let { model ->
                    ImmediateLocationActionModel(model, creatorId)
                }
            } ?: phaseDecisionModel
            val arg = MCTSArg(
                actionDeadline,
                1,
                template.turnFactor,
                template.countPerTurn,
                template.scoreCalculator,
                false,
                template.debugName,
                decisionModel,
                true,
                template.experimentalTurnBudgetMillis,
                template.experimentalActionBudgetMillis,
                template.rootSelectionPolicy,
                {
                    currentDecisionExplanation = it
                    observeDecisionExplanation(war, it)
                },
            )
            currentDecisionExplanation = null
            val planningStartedAt = System.nanoTime()
            val path = search.searchBestNode(war, arg)
                .filter { it.applyAction !is EmptyAction }
            val planningMs = (System.nanoTime() - planningStartedAt) / 1_000_000L
            var action = path.firstOrNull()?.applyAction
            if (action == null || action === TurnOverAction) {
                // The search snapshot can be one parser update behind the
                // live WAR (notably after a summon/attack animation).  Never
                // accept an empty/EndTurn result while the same live scan
                // still exposes a creator.  Re-scan and, when possible, use a
                // legal action generated from that fresh state.  This is an
                // MCTS root-action recovery path, not a legacy hard-coded
                // play order, and it prevents the app guard from spending its
                // re-plan budget on an already stale EndTurn result.
                val liveCreators = actionableCreatorIds(
                    war,
                    "search-empty-or-end-turn-rescan",
                    blockWeaponPlays = weaponPlayedThisTurn,
                )
                val freeSlots = (war.me.playArea.maxSize - war.me.playArea.cards.size).coerceAtLeast(0)
                val shouldRetryForImmediateLocation = immediateLocationFence.pendingCreatorId != null &&
                    immediateLocationFence.pendingCreatorId !in liveCreators &&
                    freeSlots >= 2
                val shouldRetryForPerception = liveCreators.isEmpty() &&
                    template.decisionModel?.shouldRetryAfterEmptySearch(war) == true
                val fallback = if (liveCreators.isNotEmpty()) {
                    liveFallbackAction(war, arg, blockedCreatorIds, blockedCardIds)
                } else {
                    null
                }
                if (liveCreators.isNotEmpty() && fallback == null) {
                    val root = MonteCarloTreeNode(war, InitAction, arg)
                    val rootActions = root.actions.map(::describeAction)
                    // Dec 18, 2026: 433 mismatch warnings, repeated ~240ms
                    // apart for the same state. Rate-limit identical states
                    // and report the suppressed-repeat summary instead.
                    val mismatchKey = listOf(
                        liveCreators.toString(), blockedCreatorIds.toString(),
                        blockedCardIds.toString(), war.me.usableResource.toString(),
                    ).joinToString("|")
                    val mismatchRepeat = mismatchLogRateLimiter.observe(mismatchKey)
                    if (mismatchRepeat.emit) {
                        log.warn {
                            "MCTS_LIVE_ROOT_ACTION_MISMATCH strategy=${name()} " +
                                "step=${actionCount + 1} liveCreators=$liveCreators " +
                                "rootActions=$rootActions blockedCreators=$blockedCreatorIds " +
                                "blockedCardIds=$blockedCardIds mana=${war.me.usableResource} " +
                                "suppressedRepeats=${mismatchRepeat.suppressedSinceLastEmission} " +
                                "board=${war.me.playArea.cards.map { describeActionCard(it) }}"
                        }
                    }
                    MctsReplayTrace.record(
                        war,
                        "controller_branch",
                        "live scan found creator but fresh MCTS root produced no executable fallback",
                        mapOf(
                            "strategy" to name(),
                            "step" to actionCount + 1,
                            "liveActionableCreatorIds" to liveCreators,
                            "rootActions" to rootActions,
                            "blockedCreatorIds" to blockedCreatorIds,
                            "blockedCardIds" to blockedCardIds,
                            "mana" to war.me.usableResource,
                            "board" to war.me.playArea.cards.map(::describeActionCard),
                            "hand" to war.me.handArea.cards.map(::describeActionCard),
                        ),
                    )
                }
                if (fallback != null) {
                    emptySearchRescans = 0
                    action = fallback
                    MctsReplayTrace.record(
                        war,
                        "controller_branch",
                        "search-result-replaced-by-fresh-live-mcts-action",
                        mapOf(
                            "strategy" to name(),
                            "step" to actionCount + 1,
                            "originalResult" to if (path.isEmpty()) "EMPTY" else "END_TURN",
                            "liveActionableCreatorIds" to liveCreators,
                            "action" to describeAction(fallback),
                        ),
                    )
                } else if (shouldRetryForImmediateLocation && immediateLocationRetries < maxPerceptionRescans) {
                    immediateLocationRetries++
                    val retryScreenshot = MctsReplayTrace.captureActionSnapshot(
                        war,
                        "location-refresh-pending",
                        actionCount + 1,
                        MctsActionOrderPhase.MINION_PLAY.name,
                        "immediate location power pending",
                        "location-play-confirmed-wait",
                    )
                    MctsReplayTrace.record(
                        war,
                        "controller_branch",
                        "immediate-location-power-pending-retry",
                        mapOf(
                            "strategy" to name(),
                            "step" to actionCount + 1,
                            "attempt" to immediateLocationRetries,
                            "maxAttempts" to maxPerceptionRescans,
                            "pendingCreatorId" to immediateLocationFence.pendingCreatorId,
                            "liveActionableCreatorIds" to liveCreators,
                            "boardSlotsFree" to freeSlots,
                            "screenshot" to retryScreenshot,
                        ),
                    )
                    Thread.sleep(perceptionRescanDelayMillis)
                    continue
                } else if (shouldRetryForPerception && emptySearchRescans < maxPerceptionRescans) {
                    emptySearchRescans++
                    val retryScreenshot = MctsReplayTrace.captureActionSnapshot(
                        war,
                        "location-refresh-pending",
                        actionCount + 1,
                        MctsActionOrderPhase.POST_HERO_ATTACK_LOCATION.name,
                        "VAC_929 location refresh pending",
                        "stale-cooldown",
                    )
                    MctsReplayTrace.record(
                        war,
                        "controller_branch",
                        "search-result-empty-location-refresh-pending-retry",
                        mapOf(
                            "strategy" to name(),
                            "step" to actionCount + 1,
                            "attempt" to emptySearchRescans,
                            "maxAttempts" to maxPerceptionRescans,
                            "liveActionableCreatorIds" to liveCreators,
                            "boardSlotsFree" to (war.me.playArea.maxSize - war.me.playArea.cards.size).coerceAtLeast(0),
                            "locationRefreshPending" to true,
                            "screenshot" to retryScreenshot,
                        ),
                    )
                    Thread.sleep(perceptionRescanDelayMillis)
                    continue
                } else if (liveCreators.isNotEmpty() && emptySearchRescans < maxEmptySearchRescans) {
                    emptySearchRescans++
                    MctsReplayTrace.record(
                        war,
                        "controller_branch",
                        "search-result-empty-live-retry",
                        mapOf(
                            "strategy" to name(),
                            "step" to actionCount + 1,
                            "attempt" to emptySearchRescans,
                            "maxAttempts" to maxEmptySearchRescans,
                            "originalResult" to if (path.isEmpty()) "EMPTY" else "END_TURN",
                            "liveActionableCreatorIds" to liveCreators,
                        ),
                    )
                    Thread.sleep(120L)
                    continue
                } else if (liveCreators.isNotEmpty()) {
                    val nextCycle = phaseFence.startNewCycle()
                    cycle = nextCycle
                    experimentalTurnState.setCycle(nextCycle)
                    val cycleAction = liveFallbackAction(war, arg, blockedCreatorIds, blockedCardIds)
                    val cycleActionPhase = cycleAction?.let { template.decisionModel?.actionOrderPhase(it, war) }
                    MctsReplayTrace.record(
                        war,
                        "turn_cycle_boundary",
                        "full live rescan found newly payable earlier-phase work; start a fresh ordered cycle",
                        mapOf(
                            "strategy" to name(),
                            "completedCycle" to nextCycle - 1,
                            "nextCycle" to nextCycle,
                            "liveActionableCreatorIds" to liveCreators,
                            "fullRescan" to true,
                            "firstAction" to cycleAction?.let(::describeAction),
                            "firstActionPhase" to cycleActionPhase?.name,
                        ),
                    )
                    // A new cycle may begin only with an earlier phase. If
                    // the rescan still exposes only a hero-power/hero-attack
                    // or unclassified stale signal, fail closed and let the
                    // existing turn-end guard perform its own inspection.
                    if (
                        cycleAction != null &&
                        cycleActionPhase != null &&
                        cycleActionPhase.monotonicRank < MctsActionOrderPhase.HERO_ATTACK.monotonicRank
                    ) {
                        emptySearchRescans = 0
                        action = cycleAction
                    } else {
                        MctsReplayTrace.record(
                            war,
                            "controller_branch",
                            "search-result-live-action-unresolved-after-bounded-retries",
                            mapOf(
                                "strategy" to name(),
                                "cycle" to cycle,
                                "step" to actionCount + 1,
                                "maxAttempts" to maxEmptySearchRescans,
                                "liveActionableCreatorIds" to liveCreators,
                                "cycleAction" to cycleAction?.let(::describeAction),
                                "cycleActionPhase" to cycleActionPhase?.name,
                            ),
                        )
                        break
                    }
                }
            } else {
                emptySearchRescans = 0
            }
            val pendingLocationId = immediateLocationFence.pendingCreatorId
            if (
                pendingLocationId != null &&
                freeSlotsForImmediateLocation >= 2 &&
                action != null &&
                action !== TurnOverAction &&
                action.creator?.entityId != pendingLocationId
            ) {
                MctsReplayTrace.record(
                    war,
                    "controller_branch",
                    "immediate-location-action-rejected",
                    mapOf(
                        "strategy" to name(),
                        "step" to actionCount + 1,
                        "pendingCreatorId" to pendingLocationId,
                        "action" to describeAction(action),
                    ),
                )
                if (immediateLocationRetries < maxPerceptionRescans) {
                    immediateLocationRetries++
                    Thread.sleep(perceptionRescanDelayMillis)
                    continue
                }
                break
            }
            if (action == null) {
                MctsReplayTrace.record(
                    war,
                    "turn_end_candidate",
                    "experimental search returned no executable action after root filtering",
                    mapOf(
                        "strategy" to name(),
                        "step" to actionCount + 1,
                        "mana" to war.me.usableResource,
                        "hand" to war.me.handArea.cards.map { describeActionCard(it) },
                    ),
                )
                MctsReplayTrace.record(
                    war,
                    "controller_branch",
                    "no-executable-path-returned",
                    mapOf("strategy" to name(), "step" to actionCount + 1, "turnDeadlineReached" to (System.currentTimeMillis() >= turnDeadline)),
                )
                break
            }
            if (action === TurnOverAction) {
                // A fresh scan was already attempted above.  If it still
                // finds no creator, this is a genuine EndTurn-only state.
                MctsReplayTrace.record(
                    war,
                    "turn_end_candidate",
                    "experimental search selected the explicit EndTurn action",
                    mapOf("strategy" to name(), "step" to actionCount + 1),
                )
                MctsReplayTrace.record(
                    war,
                    "controller_branch",
                    "explicit-end-turn-action-returned",
                    mapOf("strategy" to name(), "step" to actionCount + 1),
                )
                break
            }

            // A search result can be built from the parser snapshot that was
            // used at the start of this re-plan.  If the preceding dispatch
            // was not confirmed, do not trust a stale path to return that
            // same creator again.  The model hook hides it during expansion,
            // but this final check is the dispatch boundary and protects the
            // live client even if a concurrent/stale search result bypasses
            // that filter.  Break so the caller can perform one fresh turn-
            // end inspection instead of spinning on the same action.
            val creatorId = action.creator?.entityId?.takeIf { it.isNotBlank() }
            if (creatorId != null && creatorId in blockedCreatorIds) {
                logSkippedAction(action, actionCount + 1, "blocked-after-unconfirmed-dispatch", warning = false)
                MctsReplayTrace.record(
                    war,
                    "controller_branch",
                    "action-skipped-after-unconfirmed-dispatch",
                    mapOf("strategy" to name(), "step" to actionCount + 1, "creatorId" to creatorId, "action" to describeAction(action)),
                )
                break
            }

            // Re-read hard strategy legality immediately before the click.
            // Search and live Power.log parsing are concurrent; a target can
            // become non-killable or disappear after the root was built. In
            // particular, never dispatch a stale hero attack into a high-health
            // minion when the shared Pirate target policy now rejects it.
            if (!CardTimingPolicy.isActionLegal(action, war) ||
                template.decisionModel?.isActionLegal(action, war) == false
            ) {
                logSkippedAction(action, actionCount + 1, "live-legality-changed-before-dispatch", warning = true)
                MctsReplayTrace.record(
                    war,
                    "controller_branch",
                    "experimental MCTS action rejected by live legality recheck",
                    mapOf(
                        "strategy" to name(),
                        "step" to actionCount + 1,
                        "action" to describeAction(action),
                        "reason" to "live-legality-changed-before-dispatch",
                    ),
                )
                continue
            }

            // Observe the live attack budget immediately before the common
            // dispatch boundary.  This is telemetry only: the selected
            // action and its target remain entirely owned by MCTS.
            MctsLethalTelemetry.recordSafely(
                war,
                name(),
                actionCount + 1,
                action,
            )

            val before = stateFingerprint(war)
            val actionStateBefore = lateActionState(war, action)
            val dispatchStartedAt = System.currentTimeMillis()
            val controllerDispatchId = java.util.UUID.randomUUID().toString()
            val actionPhase = template.decisionModel?.actionOrderPhase(action, war)
            val beforeScreenshot = MctsReplayTrace.captureActionSnapshot(
                war,
                "before",
                actionCount + 1,
                actionPhase?.name,
                describeAction(action),
                "selected",
            )
            MctsReplayTrace.record(
                war,
                "action_dispatched",
                "experimental MCTS selected and dispatched one receding-horizon action",
                MctsReplayTrace.actionOutcomeDetails(path, action, "DISPATCHED") + mapOf(
                    "strategy" to name(),
                    "cycle" to cycle,
                    "step" to actionCount + 1,
                    "action" to describeAction(action),
                    "actionPhase" to actionPhase?.name,
                    "phaseFenceBefore" to phaseFence.snapshot(),
                    "screenshotBefore" to beforeScreenshot,
                    "path" to path.map { describeAction(it.applyAction) },
                    "decisionExplanation" to currentDecisionExplanation?.toRecord(),
                    "stateBefore" to before,
                    "dispatchStartedAt" to dispatchStartedAt,
                    "controllerDispatchId" to controllerDispatchId,
                ),
            )
            log.info {
                "MCTS_EXPERIMENT_STEP strategy=${name()} step=${actionCount + 1} " +
                    "action=${describeAction(action)} pathLength=${path.size}"
            }
            // GAME_OVER can race with the action worker.  The phase handler
            // has already cancelled tasks, but a search result may have been
            // selected just before that cancellation became visible here.
            // Do not send a stale click and do not report a normal terminal
            // race as a strategy error.
            if (!war.isMyTurn) {
                log.info {
                    "MCTS_EXPERIMENT_ACTION_IGNORED strategy=${name()} " +
                        "action=${describeAction(action)} reason=turn-ended-before-dispatch"
                }
                MctsReplayTrace.record(
                    war,
                    "controller_branch",
                    "turn-ended-before-dispatch",
                    mapOf("strategy" to name(), "step" to actionCount + 1, "action" to describeAction(action)),
                )
                break
            }
            val preDispatchStartedAt = System.nanoTime()
            waitForPreDispatchAnimation(template.decisionModel, action, war, "experimental")
            val preDispatchMs = (System.nanoTime() - preDispatchStartedAt) / 1_000_000L
            var actionCallbackMs = 0L
            var afterDispatchSnapshotMs = 0L
            var traceStage = club.xiaojiawei.hsscriptcardsdk.mcts.ControllerTraceStage.CALLBACK
            val dispatchGameStart = war.startTime
            val dispatchWarTurn = war.warTurn
            val cancellationScope = club.xiaojiawei.hsscriptcardsdk.mcts.ControllerCancellationCorrelation.open(
                dispatchGameStart, dispatchWarTurn, controllerDispatchId,
            )
            try {
                val callbackStartedAt = System.nanoTime()
                val isNoTargetMinionPlay = action is PlayAction &&
                    action.creator?.cardType === CardTypeEnum.MINION
                if (isNoTargetMinionPlay) {
                    CardAction.withMctsNoTargetMinionPlayTiming { action.exec.accept(war) }
                } else {
                    action.exec.accept(war)
                }
                traceStage = club.xiaojiawei.hsscriptcardsdk.mcts.ControllerTraceStage.POST_CALLBACK
                actionCallbackMs = (System.nanoTime() - callbackStartedAt) / 1_000_000L
                phaseFence.observe(actionPhase)
                if (action is PlayAction && action.creator?.cardType === CardTypeEnum.WEAPON) {
                    weaponPlayedThisTurn = true
                    experimentalTurnState.markWeaponPlayed()
                }
                val afterDispatchSnapshotStartedAt = System.nanoTime()
                val afterDispatchScreenshot = MctsReplayTrace.captureActionSnapshot(
                    war,
                    "after-dispatch",
                    actionCount + 1,
                    actionPhase?.name,
                    describeAction(action),
                    "dispatched",
                )
                afterDispatchSnapshotMs = (System.nanoTime() - afterDispatchSnapshotStartedAt) / 1_000_000L
                MctsReplayTrace.record(
                    war,
                    "action_dispatch_returned",
                    "experimental action callback returned",
                    MctsReplayTrace.actionOutcomeDetails(path, action, "CALLBACK_RETURNED") + mapOf(
                        "strategy" to name(),
                        "cycle" to cycle,
                        "step" to actionCount + 1,
                        "action" to describeAction(action),
                        "actionPhase" to actionPhase?.name,
                        "controllerDispatchId" to controllerDispatchId,
                        "phaseFenceAfter" to phaseFence.snapshot(),
                        "screenshotAfterDispatch" to afterDispatchScreenshot,
                        "stateChangedImmediately" to (stateFingerprint(war) != before),
                        "stateBefore" to before,
                        "stateAfter" to stateFingerprint(war),
                        "decisionExplanation" to explanationForActualAction(action, currentDecisionExplanation)?.toRecord(),
                    ),
                )
                traceStage = club.xiaojiawei.hsscriptcardsdk.mcts.ControllerTraceStage.POST_DISPATCH_WAIT
                waitForBlindeyeJudgeAnimation(action)
            } catch (error: Throwable) {
                if (!war.isMyTurn) {
                    log.info {
                        "MCTS_EXPERIMENT_ACTION_IGNORED strategy=${name()} " +
                            "action=${describeAction(action)} reason=turn-ended-during-dispatch"
                    }
                } else {
                    log.error(error) {
                        "MCTS_EXPERIMENT_ACTION_FAILED strategy=${name()} action=${describeAction(action)}"
                    }
                }
                MctsReplayTrace.record(
                    war,
                    "controller_branch",
                    if (!war.isMyTurn) "action-failed-after-turn-ended" else "action-dispatch-exception",
                    mapOf("strategy" to name(), "step" to actionCount + 1, "action" to describeAction(action),
                        "error" to error::class.java.simpleName, "controllerDispatchId" to controllerDispatchId) +
                        club.xiaojiawei.hsscriptcardsdk.mcts.ControllerCancellationTelemetry.details(
                            MctsReplayTrace.actionOutcomeDetails(path, action, "EXCEPTION")["decisionId"] as? String,
                            traceStage, error, !war.isMyTurn,
                            if (error is InterruptedException) MctsReplayTrace.controllerTerminalEvidence(war) else null,
                            if (error is InterruptedException) club.xiaojiawei.hsscriptcardsdk.mcts.ControllerCancellationCorrelation.matching(
                                controllerDispatchId, dispatchGameStart, dispatchWarTurn,
                            ) else null,
                        ),
                )
                break
            } finally {
                cancellationScope.close()
            }
            actionCount++
            lastExperimentalTurnProducedAction = true

            val stateConfirmStartedAt = System.nanoTime()
            val stateChangedInBudget = awaitStateChange(war, before, turnDeadline)
            val lateConfirmationSource = if (stateChangedInBudget) {
                null
            } else {
                awaitLateActionConfirmation(war, actionStateBefore, action, dispatchStartedAt)
            }
            val stateConfirmMs = (System.nanoTime() - stateConfirmStartedAt) / 1_000_000L
            log.info {
                "MCTS_EXPERIMENT_TIMING strategy=${name()} cycle=$cycle step=$actionCount " +
                    "planningMs=$planningMs preDispatchMs=$preDispatchMs actionCallbackMs=$actionCallbackMs " +
                    "afterDispatchSnapshotMs=$afterDispatchSnapshotMs stateConfirmMs=$stateConfirmMs " +
                    "stateConfirmed=${stateChangedInBudget || lateConfirmationSource != null} " +
                    "lateConfirmationSource=${lateConfirmationSource ?: "none"}"
            }
            if (!stateChangedInBudget && lateConfirmationSource == null) {
                lastExperimentalTurnHadUnconfirmedDispatch = true
                val unconfirmedScreenshot = MctsReplayTrace.captureActionSnapshot(
                    war,
                    "after-unconfirmed",
                    actionCount,
                    actionPhase?.name,
                    describeAction(action),
                    "unconfirmed",
                )
                MctsReplayTrace.record(
                    war,
                    "action_unconfirmed",
                    "no observable state change arrived before the bounded re-plan deadline",
                    MctsReplayTrace.actionOutcomeDetails(path, action, "UNCONFIRMED") + mapOf(
                        "strategy" to name(),
                        "step" to actionCount,
                        "action" to describeAction(action),
                        "actionPhase" to actionPhase?.name,
                        "cycle" to cycle,
                        "screenshotAfterUnconfirmed" to unconfirmedScreenshot,
                        "stateBefore" to before,
                        "stateAfter" to stateFingerprint(war),
                        "decisionExplanation" to explanationForActualAction(action, currentDecisionExplanation)?.toRecord(),
                        "lateConfirmationWindowMillis" to lateConfirmationWindowMillis,
                    ),
                )
                if (action is PlayAction) {
                    log.warn {
                        "MCTS行动未获状态确认；出牌=${describeAction(action)}；decisionId=${currentDecisionExplanation?.decisionId ?: "unavailable"}"
                    }
                }
                val creatorId = action.creator?.entityId?.takeIf { it.isNotBlank() }
                if (creatorId != null) {
                    val retryAttempt = unconfirmedRetryCounts[creatorId] ?: 0
                    if (template.decisionModel?.shouldRetryAfterUnconfirmedDispatch(action, war, retryAttempt) == true) {
                        unconfirmedRetryCounts[creatorId] = retryAttempt + 1
                        log.info {
                            "MCTS_EXPERIMENT_ACTION_RETRYABLE strategy=${name()} " +
                                "creator=${describeActionCard(action.creator!!)} step=$actionCount " +
                                "attempt=${retryAttempt + 1} reason=animation-settlement-window"
                        }
                        MctsReplayTrace.record(
                            war,
                            "controller_branch",
                            "action-unconfirmed-retryable-during-animation-settlement",
                            mapOf(
                                "strategy" to name(),
                                "step" to actionCount,
                                "creatorId" to creatorId,
                                "action" to describeAction(action),
                                "attempt" to retryAttempt + 1,
                            ),
                        )
                        continue
                    }
                    // A stale parser snapshot can expose an action that the
                    // live Hearthstone client has already rejected (for
                    // example a minion whose attack was spent in the prior
                    // action).  Do not retry that same creator forever and
                    // exhaust the outer turn-end guard; hide it only for the
                    // remainder of this turn and let MCTS choose another
                    // currently visible action.
                    experimentalTurnState.suppressCreator(creatorId)
                    action.creator?.cardId?.takeIf { it.isNotBlank() }?.let {
                        experimentalTurnState.suppressCard(it)
                        blockedCardIds += it
                    }
                    blockedCreatorIds += creatorId
                    log.info {
                        "MCTS_EXPERIMENT_ACTION_SUPPRESSED strategy=${name()} " +
                            "creator=${describeActionCard(action.creator!!)} step=$actionCount " +
                            "reason=no-state-change-after-dispatch;replan-without-creator"
                    }
                    MctsReplayTrace.record(
                        war,
                        "controller_branch",
                        "action-unconfirmed-creator-suppressed-and-replanned",
                        mapOf("strategy" to name(), "step" to actionCount, "creatorId" to creatorId, "action" to describeAction(action)),
                    )
                    continue
                }
                log.info {
                    "MCTS_EXPERIMENT_REPLAN_STOP strategy=${name()} reason=状态未确认变化 " +
                        "step=$actionCount"
                }
                MctsReplayTrace.record(
                    war,
                    "controller_branch",
                    "action-unconfirmed-without-creator-stopped-replan",
                    mapOf("strategy" to name(), "step" to actionCount, "action" to describeAction(action)),
                )
                break
            }
            if (lateConfirmationSource != null) {
                MctsReplayTrace.record(
                    war,
                    "action_late_confirmed",
                    "bounded late Power.log/state reconciliation confirmed the dispatched action",
                    MctsReplayTrace.actionOutcomeDetails(path, action, "LATE_CONFIRMED") + mapOf(
                        "strategy" to name(),
                        "cycle" to cycle,
                        "step" to actionCount,
                        "action" to describeAction(action),
                        "confirmationSource" to lateConfirmationSource,
                        "dispatchStartedAt" to dispatchStartedAt,
                        "lateConfirmationWindowMillis" to lateConfirmationWindowMillis,
                        "stateBefore" to before,
                        "stateAfter" to stateFingerprint(war),
                    ),
                )
            }
            val armedLocationId = immediateLocationFence.observeConfirmedPlay(action, template.decisionModel, war)
            val confirmedLocationId = immediateLocationFence.observeConfirmedPower(action)
            if (armedLocationId != null) {
                immediateLocationRetries = 0
                MctsReplayTrace.record(
                    war,
                    "controller_branch",
                    "immediate-location-power-armed",
                    mapOf(
                        "strategy" to name(),
                        "step" to actionCount,
                        "creatorId" to armedLocationId,
                        "nextAction" to "POWER_LOCATION",
                    ),
                )
            } else if (confirmedLocationId != null) {
                MctsReplayTrace.record(
                    war,
                    "controller_branch",
                    "immediate-location-power-confirmed",
                    mapOf(
                        "strategy" to name(),
                        "step" to actionCount,
                        "creatorId" to confirmedLocationId,
                    ),
                )
                immediateLocationRetries = 0
            }
            val confirmedScreenshot = MctsReplayTrace.captureActionSnapshot(
                war,
                "after-confirmed",
                actionCount,
                actionPhase?.name,
                describeAction(action),
                "confirmed",
            )
            MctsReplayTrace.record(
                war,
                "action_confirmed",
                if (lateConfirmationSource == null) {
                    "Power.log/state fingerprint confirmed the dispatched action"
                } else {
                    "bounded late reconciliation confirmed the dispatched action"
                },
                MctsReplayTrace.actionOutcomeDetails(path, action, "CONFIRMED") + mapOf(
                    "strategy" to name(),
                    "cycle" to cycle,
                    "step" to actionCount,
                    "action" to describeAction(action),
                    "actionPhase" to actionPhase?.name,
                    "phaseFence" to phaseFence.snapshot(),
                    "screenshotAfterConfirmed" to confirmedScreenshot,
                    "stateChanged" to (stateFingerprint(war) != before),
                    "decisionExplanation" to explanationForActualAction(action, currentDecisionExplanation)?.toRecord(),
                    "confirmationSource" to (lateConfirmationSource ?: "state_within_turn_budget"),
                    "stateBefore" to before,
                    "stateAfter" to stateFingerprint(war),
                ),
            )
            if (shouldShowUserFacingExplanation(action)) {
                val explanation = explanationForActualAction(action, currentDecisionExplanation)
                if (hasDecisionExplanationUi() && explanation != null) {
                    log.info { "MCTS_DECISION_EXPLANATION ${explanation.toUiLine()}" }
                } else if (!hasDecisionExplanationUi() && explanation != null) {
                    log.info { "${explanation.toLegacyUiLine()}；已确认出牌=${describeAction(action)}" }
                } else {
                    log.info {
                        if (hasDecisionExplanationUi()) {
                            "MCTS_DECISION_EXPLANATION ${MctsActionUiText.describe(action)}\n备选：没有可验证的备选"
                        } else {
                            "MCTS决策说明不可用；已确认出牌=${describeAction(action)}；原因=搜索未提供可验证的选择证据"
                        }
                    }
                }
            }
        }
        MctsReplayTrace.record(
            war,
            "turn_controller_done",
            "MCTS finished its bounded action loop; app-side guard decides whether ending the turn is safe",
            mapOf(
                "strategy" to name(),
                "cycle" to cycle,
                "actions" to actionCount,
                "remainingMana" to war.me.usableResource,
                "remainingHand" to war.me.handArea.cards.map { describeActionCard(it) },
            ),
        )
        MctsReplayTrace.record(
            war,
            "controller_branch",
            when {
                !war.isMyTurn -> "turn-ended-during-controller-loop"
                System.currentTimeMillis() >= turnDeadline -> "turn-budget-expired"
                actionCount >= 16 -> "action-count-cap-reached"
                else -> "controller-loop-exited-without-terminal-condition"
            },
            mapOf("strategy" to name(), "cycle" to cycle, "actions" to actionCount, "remainingMana" to war.me.usableResource),
        )
        log.info { "MCTS_EXPERIMENT_TURN_DONE strategy=${name()} actions=$actionCount" }
    }

    private fun experimentalSessionKey(war: War): MctsTurnSessionKey = MctsTurnSessionKey(
        localGameId = war.me.gameId,
        rivalGameId = war.rival.gameId,
        firstPlayerGameId = war.firstPlayerGameId,
        startTime = war.startTime,
        strategyId = "${this::class.java.name}|${name()}",
        turn = war.me.turn,
        warIdentity = System.identityHashCode(war),
    )

    /**
     * Build a fresh root against the live WAR and return one executable
     * non-EndTurn action.  The normal search remains the owner of all
     * decisions; this is used only when its snapshot returned no action while
     * the independent live scan proved that work is still available.
     */
    private fun liveFallbackAction(
        war: War,
        arg: MCTSArg,
        blockedCreatorIds: Set<String>,
        blockedCardIds: Set<String>,
    ): Action? {
        val root = MonteCarloTreeNode(war, InitAction, arg)
        val candidates = root.actions.filter { action ->
            action !== TurnOverAction &&
                action.creator?.entityId?.let { it !in blockedCreatorIds } != false &&
                action.creator?.let { creator ->
                    creator.entityId.isNotBlank() || creator.cardId !in blockedCardIds
                } != false &&
                action !is EmptyAction
        }
        return candidates.maxWithOrNull(
            compareBy<Action> { arg.decisionModel?.actionPrior(it, war) ?: 0.0 }
                .thenBy { describeAction(it) },
        )
    }

    private fun awaitStateChange(war: War, before: String, turnDeadline: Long): Boolean {
        // Hearthstone can acknowledge the click visually before the matching
        // Power.log entity updates reach the parser.  Two seconds was short
        // enough to re-submit a successful hero attack and eventually exhaust
        // the outer turn-end replan guard.  Keep this bounded by the turn
        // budget, but allow a normal animation/logging round-trip to settle.
        val waitDeadline = minOf(turnDeadline, System.currentTimeMillis() + 8_000L)
        while (war.isMyTurn && System.currentTimeMillis() < waitDeadline) {
            if (stateFingerprint(war) != before) return true
            Thread.sleep(80L)
        }
        return stateFingerprint(war) != before || !war.isMyTurn
    }

    /**
     * The normal wait is bounded by the turn budget. When that budget expires,
     * allow one short parser-drain window so a just-arrived Power.log attack
     * block or state transition is not mislabeled as rejected/unknown.
     */
    private fun awaitLateActionConfirmation(
        war: War,
        actionStateBefore: String?,
        action: Action,
        dispatchStartedAt: Long,
    ): String? {
        val creatorId = action.creator?.entityId?.takeIf(String::isNotBlank)
        val actionType = if (action is AttackAction) "ATTACK" else null
        val deadline = System.currentTimeMillis() + lateConfirmationWindowMillis
        while (war.isMyTurn && System.currentTimeMillis() < deadline) {
            if (creatorId != null && actionType != null &&
                MctsReplayTrace.hasAuthoritativeActionConfirmation(creatorId, actionType, dispatchStartedAt)
            ) {
                return "power_log_$actionType"
            }
            if (lateActionResolved(action, actionStateBefore, lateActionState(war, action))) return "action_state"
            Thread.sleep(80L)
        }
        if (lateActionResolved(action, actionStateBefore, lateActionState(war, action))) return "action_state"
        if (!war.isMyTurn) return "turn_ended"
        return null
    }

    /** Snapshot only fields that prove this dispatched entity's own action resolved. */
    private fun lateActionState(war: War, action: Action): String? {
        val creatorId = action.creator?.entityId?.takeIf(String::isNotBlank) ?: return null
        return when (action) {
            is AttackAction -> {
                val attacker = war.me.playArea.cards.firstOrNull { it.entityId == creatorId }
                    ?: war.me.playArea.hero?.takeIf { it.entityId == creatorId }
                if (attacker == null) {
                    "missing"
                } else {
                    "entity=$creatorId;exhausted=${attacker.isExhausted};attack=${attacker.atc};damage=${attacker.damage};health=${attacker.health}"
                }
            }
            is PlayAction -> {
                val inHand = war.me.handArea.cards.any { it.entityId == creatorId }
                val onBoard = war.me.playArea.cards.any { it.entityId == creatorId } ||
                    war.me.playArea.weapon?.entityId == creatorId
                "entity=$creatorId;inHand=$inHand;onBoard=$onBoard"
            }
            else -> null
        }
    }

    private fun lateActionResolved(action: Action, before: String?, after: String?): Boolean {
        if (before == null || after == null || before == after) return false
        return when (action) {
            is AttackAction -> after == "missing" || after.contains(";exhausted=true;")
            is PlayAction -> before.contains(";inHand=true;") && after.contains(";inHand=false;")
            else -> false
        }
    }

    private fun stateFingerprint(war: War): String {
        val me = war.me
        val hand = me.handArea.cards.joinToString(",") { "${it.entityId}:${it.cardId}:${it.cost}" }
        val board = me.playArea.cards.joinToString(",") {
            "${it.entityId}:${it.cardId}:${it.atc}:${it.health}:${it.damage}:${it.isExhausted}"
        }
        val hero = me.playArea.hero?.let { "${it.atc}:${it.health}:${it.damage}:${it.isExhausted}" }.orEmpty()
        val weapon = me.playArea.weapon?.let { "${it.cardId}:${it.durability}" }.orEmpty()
        val location = me.playArea.cards.filter { it.cardType === CardTypeEnum.LOCATION }
            .joinToString(",") { "${it.entityId}:${it.isLocationActionCooldown}:${it.damage}" }
        val rivalBoard = war.rival.playArea.cards.joinToString(",") {
            "${it.entityId}:${it.cardId}:${it.atc}:${it.health}:${it.damage}:${it.isExhausted}"
        }
        val rivalHero = war.rival.playArea.hero?.let {
            "${it.atc}:${it.health}:${it.damage}:${it.isExhausted}"
        }.orEmpty()
        val rivalWeapon = war.rival.playArea.weapon?.let { "${it.cardId}:${it.durability}" }.orEmpty()
        return "${me.turn}|${me.usableResource}|$hand|$board|$hero|$weapon|$location|" +
            "$rivalBoard|$rivalHero|$rivalWeapon"
    }

    private fun describeActionCard(card: club.xiaojiawei.hsscriptcardsdk.bean.Card): String {
        val displayName = card.entityName.ifBlank { "UNKNOWN" }
        return "${card.cardId.ifBlank { "NO_ID" }}:$displayName(cost=${card.cost},entity=${card.entityId})"
    }

    private fun explanationForActualAction(
        action: Action,
        explanation: MctsDecisionExplanation?,
    ): MctsDecisionExplanation? {
        explanation ?: return null
        val actual = describeAction(action)
        if (explanation.selectedAction == actual) return explanation
        val planIndex = explanation.selectedPlanPath.indexOf(actual)
        if (planIndex >= 0) {
            return explanation.copy(currentPlanAction = actual, currentPlanActionIndex = planIndex + 1)
        }
        // A controller-side fresh-live fallback superseded the search result.
        // Preserve that fact without inventing a runner-up for the recovery choice.
        return explanation.copy(
            selectionMode = "LIVE_ACTION_RECOVERY",
            selectedAction = actual,
            runnerUpAction = null,
            runnerUpReasonCode = "NO_RUNNER_UP_EVIDENCE",
            selectedPlanNextAction = null,
            runnerUpPlanNextAction = null,
            selectedPlanPath = listOf(actual),
            currentPlanAction = actual,
            currentPlanActionIndex = 1,
        )
    }

    /** Reasoning explanations are channel-parity output, not Beta-only. */
    private fun hasDecisionExplanationUi(): Boolean =
        DiagnosticLogChannelPolicy.betaNoiseReductionEnabled(BuildInfo.RELEASE_CHANNEL)

    private fun shouldShowUserFacingExplanation(action: Action): Boolean = when {
        hasDecisionExplanationUi() -> action is PlayAction || action is AttackAction || action is PowerAction
        else -> action is PlayAction
    }

    private fun describeAction(action: Action): String {
        if (action === TurnOverAction) return "结束回合"
        val creator = action.creator
        val card = creator?.let { describeActionCard(it) } ?: "无来源卡牌"
        val kind = when (action) {
            is PlayAction -> "打出"
            is AttackAction -> "攻击"
            is PowerAction -> "使用技能/效果"
            else -> action.javaClass.simpleName
        }
        return "$kind($card)"
    }

    /**
     * A confirmed location play can require a specific follow-up click before
     * any other MCTS action is allowed.  This is intentionally an executor
     * fence: the generic tree still chooses the location power action, while
     * the fence prevents a stale root from slipping to hero power/attack or
     * EndTurn during the short parser transition after the play.
     */
    internal class ImmediateLocationActionModel(
        private val delegate: MctsDecisionModel,
        private val creatorId: String,
    ) : MctsDecisionModel by delegate {
        private fun isTarget(action: Action): Boolean =
            action is PowerAction && action.creator?.entityId == creatorId

        override fun isMandatoryAction(action: Action, war: War): Boolean =
            isTarget(action)

        override fun isActionLegal(action: Action, war: War): Boolean =
            isTarget(action) && delegate.isActionLegal(action, war)

        override fun isDeferredAction(action: Action, war: War): Boolean =
            !isTarget(action)

        override fun actionPrior(action: Action, war: War): Double =
            if (isTarget(action)) Double.MAX_VALUE else delegate.actionPrior(action, war)
    }

    private fun waitForBlindeyeJudgeAnimation(action: Action) {
        if (!requiresBlindeyeJudgeAnimationWait(action)) return
        log.info { "盲眼法官动画等待开始：${BLINDEYE_JUDGE_ANIMATION_WAIT_MILLIS}ms" }
        Thread.sleep(BLINDEYE_JUDGE_ANIMATION_WAIT_MILLIS)
        log.info { "盲眼法官动画等待结束" }
    }

    private fun waitForPreDispatchAnimation(
        decisionModel: MctsDecisionModel?,
        action: Action,
        war: War,
        path: String,
    ) {
        val waitMillis = decisionModel?.preDispatchWaitMillis(action, war)?.coerceAtLeast(0L) ?: 0L
        if (waitMillis <= 0L) return
        log.info {
            "MCTS_PRE_DISPATCH_ANIMATION_WAIT strategy=${name()} path=$path " +
                "action=${describeAction(action)} waitMs=$waitMillis"
        }
        MctsReplayTrace.record(
            war,
            "controller_branch",
            "pre-dispatch card animation wait",
            mapOf(
                "strategy" to name(),
                "path" to path,
                "action" to describeAction(action),
                "waitMs" to waitMillis,
            ),
        )
        Thread.sleep(waitMillis)
    }

    /**
     * Temporarily removes a creator whose last live dispatch produced no
     * observable state change.  Delegation preserves every deck-specific
     * timing, mandatory-chain, scoring, and opaque-action hook.
     */
    internal class TemporarilyBlockedActionModel(
        private val delegate: MctsDecisionModel,
        private val blockedCreatorIds: Set<String>,
        private val blockedCardIds: Set<String>,
        private val blockWeaponPlays: Boolean = false,
        private val phaseFence: MctsTurnPhaseFence? = null,
    ) : MctsDecisionModel by delegate {
        // A stable entity id is the authoritative quarantine key. A card id
        // is only a fallback for malformed/anonymous entities; applying it to
        // identified copies would erase unrelated attacks from the MCTS root.
        private fun isBlocked(action: Action): Boolean =
            action.creator?.let { creator ->
                if (creator.entityId.isNotBlank()) creator.entityId in blockedCreatorIds
                else creator.cardId in blockedCardIds
            } == true ||
                (blockWeaponPlays && action is PlayAction && action.creator?.cardType === CardTypeEnum.WEAPON)

        /**
         * A deck model may inspect the complete simulated War while deciding
         * whether another action should be deferred.  Merely rejecting the
         * blocked action at the wrapper boundary is not enough: the delegate
         * can still count that stale creator as a useful alternative and defer
         * the only real action (for example, hero power).  Temporarily mark
         * the blocked entities uncertain while the delegate performs its
         * decision, then restore the simulation exactly as it was.
         */
        private inline fun <T> withBlockedCreatorsMasked(war: War, block: () -> T): T {
            val masked = war.cardMap.values
                .filter {
                    it.entityId in blockedCreatorIds ||
                        (it.entityId.isBlank() && it.cardId in blockedCardIds)
                }
                .distinct()
            val previous = masked.associateWith { it.isUncertain }
            masked.forEach { it.isUncertain = true }
            return try {
                block()
            } finally {
                previous.forEach { (card, uncertain) -> card.isUncertain = uncertain }
            }
        }

        override fun isMandatoryAction(action: Action, war: War): Boolean =
            !isBlocked(action) && withBlockedCreatorsMasked(war) {
                delegate.isMandatoryAction(action, war)
            }

        override fun isActionLegal(action: Action, war: War): Boolean =
            !isBlocked(action) && withBlockedCreatorsMasked(war) {
                val delegateLegal = delegate.isActionLegal(action, war)
                delegateLegal &&
                    (phaseFence?.allows(
                        delegate.actionOrderPhase(action, war),
                        action === TurnOverAction,
                        delegateLegal,
                        delegate.allowsActionOrderReopen(action, war),
                    ) ?: true)
            }

        override fun isDeferredAction(action: Action, war: War): Boolean =
            isBlocked(action) || withBlockedCreatorsMasked(war) {
                delegate.isDeferredAction(action, war)
            }

        override fun actionPrior(action: Action, war: War): Double =
            withBlockedCreatorsMasked(war) {
                delegate.actionPrior(action, war)
            }
    }

    /**
     * 通过mcts算法出牌
     * @return mcts算法参数，返回几个参数就执行几次
     */
    abstract fun executeMCTSOutCard(war: War): List<MCTSArg>
}
