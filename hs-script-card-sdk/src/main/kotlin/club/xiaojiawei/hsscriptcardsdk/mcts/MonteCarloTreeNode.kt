package club.xiaojiawei.hsscriptcardsdk.mcts

import club.xiaojiawei.hsscriptcardsdk.bean.Action
import club.xiaojiawei.hsscriptcardsdk.bean.AttackAction
import club.xiaojiawei.hsscriptcardsdk.bean.MCTSArg
import club.xiaojiawei.hsscriptcardsdk.bean.PlayAction
import club.xiaojiawei.hsscriptcardsdk.bean.PowerAction
import club.xiaojiawei.hsscriptcardsdk.bean.TurnOverAction
import club.xiaojiawei.hsscriptcardsdk.bean.War
import club.xiaojiawei.hsscriptcardsdk.bean.Card
import club.xiaojiawei.hsscriptbase.config.log
import club.xiaojiawei.hsscriptcardsdk.enums.CardTypeEnum
import club.xiaojiawei.hsscriptcardsdk.bean.area.HandArea
import club.xiaojiawei.hsscriptcardsdk.util.CardUtil
import club.xiaojiawei.hsscriptcardsdk.util.CardDBUtil
import club.xiaojiawei.hsscriptcardsdk.util.CardIdentity
import club.xiaojiawei.hsscriptcardsdk.util.CardIdentityCatalog
import club.xiaojiawei.hsscriptcardsdk.diagnostics.UnknownCardCollector
import club.xiaojiawei.hsscriptcardsdk.diagnostics.UnknownCardSourceZone
import java.util.*
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 蒙特卡洛树节点
 * @author 肖嘉威
 * @date 2025/1/10 16:27
 */
class MonteCarloTreeNode(
    war: War,
    action: Action,
    val arg: MCTSArg,
    var parent: MonteCarloTreeNode? = null,
    private val previousWar: War? = null,
    private val simulationResult: MctsDecisionModel.SimulationResult = MctsDecisionModel.SimulationResult(),
    simulatedSummons: List<CardTriggerSimulator.TriggeredSummon>? = null,
) {

    /** Shared correlation key for one root decision and every descendant action. */
    val rootDecisionId: String = parent?.rootDecisionId ?: UUID.randomUUID().toString()

    /**
     * 应用的动作：父节点应用了此动作变成当前节点
     */
    val applyAction: Action = action

    /**
     * 所有子节点
     */
    val children: MutableList<MonteCarloTreeNode> by lazy { mutableListOf() }

    /**
     * 当前状态
     */
    val state: State = State(war, arg, simulationResult)

    /** Passive effects applied while building this simulated node. */
    val simulatedFreeSummons: List<CardTriggerSimulator.TriggeredSummon> =
        simulatedSummons ?: emptyList()

    // CardTriggerSimulator may add a free hand summon before actions are
    // generated. Apply dynamic reductions after that summon so Zilliax also
    // sees cards released by effects such as 空降歹徒.
    @Suppress("UNUSED_VARIABLE")
    private val simulatedDynamicCostReductions =
        if (arg.decisionModel == null) previousWar?.let { CardTimingPolicy.applySimulatedReductions(it, war) } else null

    /**
     * 当前所有可执行的动作
     */
    private var rootActionScanValue: List<Map<String, Any?>> = emptyList()
    val rootActionScan: List<Map<String, Any?>> get() = rootActionScanValue

    val actions: List<Action> = generateActions(war)

    /**
     * 存储action是否添加至子节点
     */
    private var actionsExpandedFlag: BitSet = BitSet(actions.size)

    /**
     * 根据指定状态生成所有可能的动作
     */
    private fun generateActions(war: War): MutableList<Action> {
        val result = mutableListOf<Action>()
        // A timing card is intentionally hidden while another useful action
        // exists, but it must remain available as a last-resort action.  If
        // it is discarded here, EndTurn becomes the only root child and the
        // live executor can replan forever without making progress.
        val deferredTimingActions = mutableListOf<Action>()
        val rootScan = if (parent == null) mutableListOf<Map<String, Any?>>() else null

        fun addScan(details: Map<String, Any?>) {
            rootScan?.add(details)
        }

        fun cardDescription(card: Card): String =
            "${card.cardId.ifBlank { "NO_ID" }}:${MctsCardDiagnostics.displayName(card)}"

        fun actionDescription(action: Action): String {
            if (action === TurnOverAction) return "结束回合"
            val card = action.creator?.let(::cardDescription) ?: "NO_CREATOR"
            val kind = when (action) {
                is PlayAction -> "PLAY"
                is AttackAction -> "ATTACK"
                is PowerAction -> "POWER"
                else -> action.javaClass.simpleName
            }
            return "$kind($card,entity=${action.creator?.entityId ?: ""})"
        }

        val identityCache = mutableMapOf<String, CardIdentity?>()
        fun identityFor(card: Card): CardIdentity? =
            if (card.cardId.isBlank()) {
                null
            } else {
                identityCache.getOrPut(card.cardId) {
                    CardIdentityCatalog.resolve(
                        card.cardId,
                        runCatching { CardDBUtil.queryCardById(card.cardId).firstOrNull() }.getOrNull(),
                    )
                }
            }

        fun scanCard(
            card: Card,
            outcome: String,
            reason: String,
            rawPlayActions: Int? = null,
            addedActions: Int = 0,
            opaqueFallback: Boolean = false,
            actionRoute: String = "POLICY_FILTER",
            safeAction: String = "SKIP_POLICY",
            candidateActions: List<Action> = emptyList(),
        ) {
            val snapshotStatus = MctsCardDiagnostics.snapshotStatus(card)
            val identity = identityFor(card)
            addScan(
                linkedMapOf(
                    "kind" to "HAND_CARD",
                    "cardId" to card.cardId,
                    "name" to MctsCardDiagnostics.displayName(card),
                    "identityName" to identity?.name,
                    "identitySource" to identity?.source?.name,
                    "entityId" to card.entityId,
                    "type" to card.cardType.name,
                    "snapshotStatus" to snapshotStatus.name,
                    "cost" to card.cost,
                    "attack" to card.atc,
                    "health" to card.health,
                    "durability" to card.durability,
                    "damage" to card.damage,
                    "remainingDurability" to if (card.cardType === CardTypeEnum.WEAPON) {
                        (card.durability - card.damage).coerceAtLeast(0)
                    } else {
                        null
                    },
                    "mana" to war.me.usableResource,
                    "uncertain" to card.isUncertain,
                    "recognition" to when {
                        card.isUncertain -> "UNCERTAIN"
                        card.cardId.isBlank() -> "UNKNOWN_CARD_ID"
                        card.entityName.isBlank() || card.entityName.startsWith("UNKNOWN ENTITY") -> "ID_ONLY"
                        else -> "IDENTIFIED"
                    },
                    "sourceZone" to "HAND",
                    "outcome" to outcome,
                    "reason" to reason,
                    "candidateActions" to candidateActions.take(64).map(::actionDescription),
                    "rawPlayActions" to rawPlayActions,
                    "addedActions" to addedActions,
                    "opaqueFallback" to opaqueFallback,
                    "route" to actionRoute,
                    "actionRoute" to actionRoute,
                    "safeAction" to safeAction,
                ),
            )
        }

        if (applyAction !== TurnOverAction) {
            val me = war.me
            val handArea = me.handArea
            val playArea = me.playArea
            result.add(TurnOverAction)
            for (card in handArea.cards) {
                val snapshotStatus = MctsCardDiagnostics.snapshotStatus(card)
                if (MctsCardDiagnostics.isFatalSnapshot(snapshotStatus)) {
                    val identity = identityFor(card)
                    scanCard(
                        card,
                        "FILTERED",
                        "invalid-entity-snapshot:${snapshotStatus.name}",
                        actionRoute = "FAIL_CLOSED_INVALID_SNAPSHOT",
                        safeAction = "SKIP_UNRECOGNIZED",
                    )
                    UnknownCardCollector.record(
                        cardId = card.cardId,
                        cardName = identity?.name ?: card.getFormatEntityName(),
                        reason = "invalid-entity-snapshot:${snapshotStatus.name}",
                        action = "SKIP_UNRECOGNIZED",
                        sourceZone = UnknownCardSourceZone.HAND,
                        phase = "mcts-action-scan",
                        identitySource = identity?.source?.name,
                        route = "FAIL_CLOSED_INVALID_SNAPSHOT",
                        safeAction = "SKIP_UNRECOGNIZED",
                    )
                    continue
                }
                val shouldDefer = arg.decisionModel?.shouldDefer(card, war)
                    ?: CardTimingPolicy.shouldDefer(card, war)
                if (shouldDefer) {
                    val deferralReason = arg.decisionModel?.cardDeferralReason(card, war)
                        ?: if (CardTimingPolicy.isEndOfTurnCostReductionCard(card)) {
                            "dynamic-cost-reduction-deferred"
                        } else {
                            "decision-model-should-defer"
                        }
                    // Deferral is a timing preference, not a legality bypass.
                    // In particular, a dynamic-cost card must not be put back
                    // into the root action set while it is still unaffordable;
                    // doing so makes the controller believe that progress is
                    // available and can cause repeated stale replans.
                    val timingCardCurrentlyPlayable =
                        (!card.isUncertain || MctsCardDiagnostics.braveOpaqueFallbackAllowed(card)) &&
                            MctsActionAvailability.isCostPayable(card.cost, me.usableResource) &&
                            !MctsActionAvailability.isPermanentPlayBlockedByFullBoard(card.cardType, playArea.isFull)
                    if (CardTimingPolicy.isEndOfTurnCostReductionCard(card) && timingCardCurrentlyPlayable) {
                        val deferredPlayActions = runCatching { card.action.generatePlayActions(war, me) }
                            .getOrElse {
                                scanCard(card, "FILTERED", "deferred-play-action-generation-error:${it::class.java.simpleName}")
                                emptyList()
                            }
                        if (deferredPlayActions.isNotEmpty()) {
                            deferredTimingActions.addAll(deferredPlayActions)
                        } else if (arg.decisionModel?.canCreateOpaqueAction(card, war) == true) {
                            deferredTimingActions.add(createOpaquePlayAction(card))
                        }
                    } else if (CardTimingPolicy.isEndOfTurnCostReductionCard(card)) {
                        scanCard(
                            card,
                            "FILTERED",
                            when {
                                card.isUncertain -> "deferred-card-uncertain"
                                me.usableResource < card.cost -> "deferred-card-insufficient-mana"
                                playArea.isFull -> "deferred-card-board-full"
                                else -> "deferred-card-currently-unplayable"
                            },
                        )
                    }
                    scanCard(card, "FILTERED", deferralReason)
                    if (parent == null && arg.debugName.isNotBlank()) {
                        log.info {
                            "MCTS_DEBUG_ACTION_FILTER strategy=${arg.debugName} " +
                                "action=打出(${card.cardId.ifBlank { card.entityName }}) " +
                                "reason=$deferralReason"
                        }
                    }
                    continue
                }
                if (card.isCoinCard && !CoinActionPolicy.hasImmediatePayoff(war)) {
                    scanCard(card, "FILTERED", "coin-has-no-immediate-payoff")
                    if (parent == null && arg.debugName.isNotBlank()) {
                        log.info {
                            "MCTS_DEBUG_ACTION_FILTER strategy=${arg.debugName} " +
                                "action=打出(${card.cardId.ifBlank { card.entityName }}) " +
                                "reason=硬币不能解锁当前不可用的手牌或英雄技能"
                        }
                    }
                    continue
                }
                if (!MctsActionAvailability.isCostPayable(card.cost, me.usableResource)) {
                    scanCard(card, "FILTERED", "insufficient-mana")
                    continue
                }
                if (MctsActionAvailability.isPermanentPlayBlockedByFullBoard(card.cardType, playArea.isFull)) {
                    scanCard(card, "FILTERED", "board-full-for-permanent")
                    continue
                }
                val playActionsResult = runCatching { card.action.generatePlayActions(war, me) }
                val playActions = playActionsResult.getOrElse {
                    scanCard(card, "FILTERED", "play-action-generation-error:${it::class.java.simpleName}")
                    emptyList()
                }
                if (playActionsResult.isFailure) continue
                // A non-common CardAction is an engine-provided action route:
                // it may be available even when the description parser and
                // local DB have no useful metadata.  Keep only actions that
                // pass the same hard legality hooks used by the final root
                // filter.  This lets an unknown targeted spell/minion use a
                // real legal target without fabricating an opaque click, but
                // still blocks a stale/illegal generated action.
                val engineLegalPlayActions = if (!card.action.common) {
                    playActions.filter { action ->
                        val timingLegal = CardTimingPolicy.isActionLegal(action, war)
                        val modelLegal = arg.decisionModel?.isActionLegal(action, war) != false
                        if (!timingLegal || !modelLegal) {
                            val modelReason = if (modelLegal) null else {
                                arg.decisionModel?.actionFilterReason(action, war)
                            }
                            addScan(
                                linkedMapOf(
                                    "kind" to "ACTION_FILTER",
                                    "source" to "engine-generated-play-action",
                                    "outcome" to "FILTERED",
                                    "reason" to (CardTimingPolicy.actionFilterReason(action, war)
                                        ?: modelReason
                                        ?: "decision-model-illegal-action"),
                                    "action" to actionDescription(action),
                                    "timingLegal" to timingLegal,
                                    "modelLegal" to modelLegal,
                                    "actionFilterReason" to (modelReason ?: ""),
                                    "modelReason" to (modelReason ?: ""),
                                    "modelClass" to (arg.decisionModel?.javaClass?.name ?: "none"),
                                    "actionClass" to action::class.java.name,
                                    "creatorCardId" to (action.creator?.cardId ?: ""),
                                    "creatorEntityId" to (action.creator?.entityId ?: ""),
                                ),
                            )
                        }
                        timingLegal && modelLegal
                    }
                } else {
                    emptyList()
                }
                val parserSensitiveGenericAction =
                    card.action.common &&
                        MctsCardDiagnostics.requiresDescriptionAction(card) &&
                        (arg.decisionModel != null || card.isUncertain)
                val braveOpaqueFallback = MctsCardDiagnostics.braveOpaqueFallbackAllowed(card)
                val opaqueAllowed = (arg.decisionModel?.canCreateOpaqueAction(card, war) == true || braveOpaqueFallback) &&
                    (playActions.isEmpty() || parserSensitiveGenericAction)
                val route = MctsCardDiagnostics.actionRoute(
                    snapshotStatus = snapshotStatus,
                    requiresDescriptionAction = MctsCardDiagnostics.requiresDescriptionAction(card),
                    actionIsCommon = card.action.common,
                    parsedActionCount = playActions.size,
                    opaqueFallbackAllowed = opaqueAllowed,
                    decisionModelInstalled = arg.decisionModel != null,
                    opaqueFallbackBlockReason = if (opaqueAllowed) null else MctsCardDiagnostics.opaqueFallbackBlockReason(card),
                )
                val actionsToAdd = when {
                    engineLegalPlayActions.isNotEmpty() -> engineLegalPlayActions
                    !card.action.common -> emptyList()
                    parserSensitiveGenericAction && opaqueAllowed -> listOf(createOpaquePlayAction(card))
                    parserSensitiveGenericAction -> emptyList()
                    else -> playActions
                }
                result.addAll(actionsToAdd)
                if (opaqueAllowed) {
                    if (parserSensitiveGenericAction) {
                        // The explicit opaque action was already selected in
                        // actionsToAdd; do not duplicate it.
                    } else if (playActions.isEmpty()) {
                        result.add(createOpaquePlayAction(card))
                    }
                }
                scanCard(
                    card,
                    if (actionsToAdd.isNotEmpty() || (!parserSensitiveGenericAction && opaqueAllowed)) "ADDED" else "FILTERED",
                    when {
                        engineLegalPlayActions.isNotEmpty() -> "engine-legal-actions"
                        braveOpaqueFallback -> "brave-opaque-fallback"
                        parserSensitiveGenericAction && opaqueAllowed -> "parser-unavailable-opaque-fallback"
                        parserSensitiveGenericAction -> "parser-unavailable-fail-closed"
                        playActions.isNotEmpty() -> "parsed-play-actions"
                        opaqueAllowed -> "opaque-fallback"
                        else -> "no-play-action-and-no-opaque-fallback"
                    },
                    rawPlayActions = playActions.size,
                    addedActions = actionsToAdd.size + if (!parserSensitiveGenericAction && opaqueAllowed && playActions.isEmpty()) 1 else 0,
                    opaqueFallback = opaqueAllowed,
                    actionRoute = route,
                    safeAction = MctsCardDiagnostics.safeAction(route),
                    candidateActions = actionsToAdd + if (!parserSensitiveGenericAction && opaqueAllowed && playActions.isEmpty()) {
                        listOf(createOpaquePlayAction(card))
                    } else emptyList(),
                )
            }
            for (card in playArea.cards) {
                val attackActions = if (card.canAttack()) {
                    runCatching { card.action.generateAttackActions(war, me) }.getOrElse {
                        addScan(mapOf("kind" to "BOARD_CARD", "entityId" to card.entityId, "cardId" to card.cardId, "outcome" to "FILTERED", "reason" to "attack-action-generation-error:${it::class.java.simpleName}"))
                        emptyList()
                    }
                } else emptyList()
                if (attackActions.isNotEmpty()) {
                    result.addAll(attackActions)
                    addScan(mapOf("kind" to "BOARD_CARD", "entityId" to card.entityId, "cardId" to card.cardId, "outcome" to "ADDED", "reason" to "attack-actions", "rawActions" to attackActions.size))
                }
                if (card.canPower()) {
                    val powerActions = runCatching { card.action.generatePowerActions(war, me) }.getOrElse {
                        addScan(mapOf("kind" to "BOARD_CARD", "entityId" to card.entityId, "cardId" to card.cardId, "outcome" to "FILTERED", "reason" to "power-action-generation-error:${it::class.java.simpleName}"))
                        emptyList()
                    }
                    result.addAll(powerActions)
                    val opaquePower = powerActions.isEmpty() && arg.decisionModel?.canCreateOpaquePowerAction(card, war) == true
                    if (opaquePower) result.add(createOpaquePowerAction(card))
                    addScan(mapOf("kind" to "BOARD_CARD", "entityId" to card.entityId, "cardId" to card.cardId, "outcome" to if (powerActions.isNotEmpty() || opaquePower) "ADDED" else "FILTERED", "reason" to when { powerActions.isNotEmpty() -> "power-actions"; opaquePower -> "opaque-power-fallback"; else -> "no-power-action-and-no-opaque-fallback" }, "rawActions" to powerActions.size, "opaqueFallback" to opaquePower))
                } else if (attackActions.isEmpty()) {
                    addScan(mapOf("kind" to "BOARD_CARD", "entityId" to card.entityId, "cardId" to card.cardId, "outcome" to "FILTERED", "reason" to "not-attackable-and-not-powerable"))
                }
            }
            playArea.hero?.let { myHero ->
                val weaponAttack = playArea.weapon?.atc ?: 0
                val weaponBackedAttack = weaponAttack > 0 && myHero.canAttack(ignoreAtc = true)
                val heroAttackable = myHero.canAttack() || weaponBackedAttack
                if (heroAttackable) {
                    val actions = runCatching { myHero.action.generateAttackActions(war, me) }.getOrElse {
                        addScan(mapOf("kind" to "HERO", "entityId" to myHero.entityId, "outcome" to "FILTERED", "reason" to "attack-action-generation-error:${it::class.java.simpleName}"))
                        emptyList()
                    }
                    result.addAll(actions)
                    addScan(
                        mapOf(
                            "kind" to "HERO",
                            "entityId" to myHero.entityId,
                            "outcome" to if (actions.isNotEmpty()) "ADDED" else "FILTERED",
                            "reason" to when {
                                actions.isNotEmpty() && weaponBackedAttack && !myHero.canAttack() -> "weapon-backed-attack-actions"
                                actions.isNotEmpty() -> "attack-actions"
                                weaponBackedAttack -> "weapon-backed-no-attack-actions"
                                else -> "no-attack-actions"
                            },
                            "heroAttack" to myHero.atc,
                            "weaponAttack" to weaponAttack,
                            "heroCanAttackIgnoringAttack" to myHero.canAttack(ignoreAtc = true),
                            "rawActions" to actions.size,
                        ),
                    )
                } else {
                    addScan(
                        mapOf(
                            "kind" to "HERO",
                            "entityId" to myHero.entityId,
                            "outcome" to "FILTERED",
                            "reason" to "hero-cannot-attack",
                            "heroAttack" to myHero.atc,
                            "weaponAttack" to weaponAttack,
                            "heroCanAttackIgnoringAttack" to myHero.canAttack(ignoreAtc = true),
                        ),
                    )
                }
            }
            playArea.power?.let { myPower ->
                if (me.usableResource >= myPower.cost && myPower.canPower()) {
                    val actions = runCatching { myPower.action.generatePowerActions(war, me) }.getOrElse {
                        addScan(mapOf("kind" to "HERO_POWER", "entityId" to myPower.entityId, "outcome" to "FILTERED", "reason" to "power-action-generation-error:${it::class.java.simpleName}"))
                        emptyList()
                    }
                    result.addAll(actions)
                    addScan(mapOf("kind" to "HERO_POWER", "entityId" to myPower.entityId, "outcome" to if (actions.isNotEmpty()) "ADDED" else "FILTERED", "reason" to if (actions.isNotEmpty()) "power-actions" else "no-power-actions", "rawActions" to actions.size))
                } else {
                    addScan(mapOf("kind" to "HERO_POWER", "entityId" to myPower.entityId, "outcome" to "FILTERED", "reason" to if (me.usableResource < myPower.cost) "insufficient-mana" else "cannot-power"))
                }
            }
        }
        val decisionModel = arg.decisionModel
        if (decisionModel != null || result.isNotEmpty()) {
            val illegalActions = result.filter {
                !CardTimingPolicy.isActionLegal(it, war) ||
                    decisionModel?.isActionLegal(it, war) == false
            }
            if (illegalActions.isNotEmpty()) {
                result.removeAll(illegalActions.toSet())
                illegalActions.forEach { action ->
                    // Keep the two legality predicates separate. A generic
                    // fallback reason is not enough to explain why a live
                    // attack disappeared before the phase fence; in
                    // particular, it cannot distinguish a timing-policy
                    // rejection from a strategy-model rejection or a
                    // deployed model mismatch.
                    val timingLegal = CardTimingPolicy.isActionLegal(action, war)
                    val modelLegal = decisionModel?.isActionLegal(action, war) ?: true
                    val modelReason = decisionModel?.actionFilterReason(action, war)
                    addScan(
                        mapOf(
                            "kind" to "ACTION_FILTER",
                            "outcome" to "FILTERED",
                            "reason" to (CardTimingPolicy.actionFilterReason(action, war)
                                ?: modelReason
                                ?: "decision-model-illegal-action"),
                            "action" to actionDescription(action),
                            "timingLegal" to timingLegal,
                            "modelLegal" to modelLegal,
                            "modelClass" to (decisionModel?.javaClass?.name ?: "none"),
                            "modelReason" to (modelReason ?: ""),
                            "actionClass" to action::class.java.name,
                            "creatorCardId" to (action.creator?.cardId ?: ""),
                            "creatorEntityId" to (action.creator?.entityId ?: ""),
                        ),
                    )
                }
            }
        }
        // A legal face-lethal route is a root-level hard gate. It must run
        // before the ordinary phase fence; otherwise MINION_PLAY or a
        // non-lethal trade can win the root before the attack actions are
        // considered. Re-planning creates a fresh root after each attack, so
        // the calculation naturally falls back to the normal phase order once
        // the remaining legal damage is no longer lethal.
        if (parent == null && decisionModel != null) {
            val lethalActions = result.filter { decisionModel.isLethalAction(it, war) }
            if (lethalActions.isNotEmpty()) {
                addScan(
                    mapOf(
                        "kind" to "TREE_FILTER",
                        "outcome" to "LETHAL_FACE_ATTACK_ONLY",
                        "reason" to "legal-current-damage-reaches-rival-hero-life",
                        "beforeCount" to result.size,
                        "afterCount" to lethalActions.size,
                        "actions" to lethalActions.map(::actionDescription),
                    ),
                )
                rootScan?.let { scan ->
                    rootActionScanValue = scan.toList()
                    MctsReplayTrace.record(
                        war,
                        "action_scan",
                        "root action scan completed with lethal face-attack restriction",
                        mapOf(
                            "strategy" to arg.debugName,
                            "phase" to "root",
                            "preFilterActionCount" to result.size,
                            "lethalActionCount" to lethalActions.size,
                            "finalActionCount" to lethalActions.size,
                            "decisions" to scan,
                        ),
                    )
                }
                return lethalActions.toMutableList()
            }
        }
        // Apply the released deck action order before card-specific mandatory
        // rules. This is the important root/re-plan boundary: actionPrior can
        // rank an attack above a minion play, but it must not be able to cross
        // the explicit minion/location -> spell -> minion attack -> hero power
        // -> hero attack
        // phases. When the Pirate Fiend is absent, EARLY_HERO_ACTION is an
        // intentional exception that lets the model clear a threat before
        // risking friendly minions. Mandatory Cannon/Quest/location rules
        // then choose within
        // the currently allowed phase and cannot violate that order.
        val orderedActions = arg.decisionModel?.let { model ->
            val phaseOrder = listOf(
                MctsActionOrderPhase.POST_HERO_ATTACK_LOCATION,
                MctsActionOrderPhase.CLIFFSIDE_HERO_ATTACK,
                // A visible lethal removal is a tactical exception: it must
                // be considered before ordinary development actions, while
                // non-lethal copies remain in SPELL_PLAY.
                MctsActionOrderPhase.TACTICAL_SPELL,
                MctsActionOrderPhase.MINION_PLAY,
                MctsActionOrderPhase.SPELL_PLAY,
                MctsActionOrderPhase.EARLY_HERO_ACTION,
                MctsActionOrderPhase.MINION_ATTACK,
                MctsActionOrderPhase.HERO_POWER,
                MctsActionOrderPhase.HERO_ATTACK,
            )
            val selectedPhase = phaseOrder.firstOrNull { phase ->
                result.any { model.actionOrderPhase(it, war) == phase }
            }
            if (selectedPhase == null) {
                result
            } else {
                val filtered = result.filter { model.actionOrderPhase(it, war) == selectedPhase }
                addScan(
                    mapOf(
                        "kind" to "ACTION_ORDER",
                        "outcome" to "PHASE_RESTRICTED",
                        "phase" to selectedPhase.name,
                        "beforeCount" to result.size,
                        "afterCount" to filtered.size,
                    ),
                )
                filtered
            }
        } ?: result
        val mandatoryActions: List<Action> = arg.decisionModel
            ?.let { model -> orderedActions.filter { model.isMandatoryAction(it, war) } }
            ?: emptyList()
        if (mandatoryActions.isNotEmpty()) {
            addScan(mapOf("kind" to "TREE_FILTER", "outcome" to "MANDATORY_ONLY", "reason" to "decision-model-mandatory-actions", "actions" to mandatoryActions.map(::actionDescription)))
            rootScan?.let { scan ->
                rootActionScanValue = scan.toList()
                MctsReplayTrace.record(
                    war,
                    "action_scan",
                    "root action scan completed with mandatory-action restriction",
                    mapOf("strategy" to arg.debugName, "phase" to "root", "preFilterActionCount" to orderedActions.size, "mandatoryActionCount" to mandatoryActions.size, "finalActionCount" to mandatoryActions.size, "decisions" to scan),
                )
            }
            return mandatoryActions.toMutableList()
        }

        val deferredDecisions = orderedActions.map { action ->
            action to (arg.decisionModel?.isDeferredAction(action, war) == true)
        }
        val deferredActions = if (arg.decisionModel != null) {
            deferredDecisions.filterNot { it.second }.map { it.first }
        } else orderedActions
        deferredDecisions.filter { it.second }.forEach { (action, _) ->
            addScan(
                mapOf(
                    "kind" to "ACTION_FILTER",
                    "outcome" to "FILTERED",
                    "reason" to (arg.decisionModel?.actionFilterReason(action, war)
                        ?: "decision-model-deferred-action"),
                    "action" to actionDescription(action),
                ),
            )
        }
        val nonEndTurnActions = deferredActions.filterNot { it === TurnOverAction }
        val filteredActions = if (nonEndTurnActions.isNotEmpty()) {
            deferredActions
        } else {
            // EndTurn is not a useful action for this decision. When every
            // currently generated action is deferred, retain only deferred
            // timing actions that passed the same payment/board checks above.
            // An unaffordable timing card must not be resurrected here.
            (orderedActions + deferredTimingActions).distinct()
        }
        if (deferredTimingActions.isNotEmpty() && nonEndTurnActions.isEmpty()) {
            addScan(
                mapOf(
                    "kind" to "ACTION_FILTER",
                    "outcome" to "FALLBACK_ALLOWED",
                    "reason" to "deferred-timing-action-is-only-remaining-useful-work",
                    "actions" to deferredTimingActions.map(::actionDescription),
                ),
            )
        }
        // In experimental/receding-horizon MCTS, EndTurn is a terminal
        // control action, not a peer of a still-legal card, attack, or power.
        // Keeping it in the root set lets UCT end the turn early; the live
        // guard then sees the real action and exhausts its replan budget.
        val finalActions = if (arg.experimentalSearch && filteredActions.any { it !== TurnOverAction }) {
            filteredActions.filterNot { it === TurnOverAction }.toMutableList()
        } else {
            filteredActions.toMutableList()
        }
        addScan(mapOf("kind" to "TREE_FILTER", "outcome" to "FINAL", "reason" to if (arg.experimentalSearch && filteredActions.any { it !== TurnOverAction }) "experimental-end-turn-removed" else "end-turn-retained", "preFilterActionCount" to orderedActions.size, "deferredActionCount" to deferredActions.size, "finalActionCount" to finalActions.size, "finalActions" to finalActions.map(::actionDescription)))
        rootScan?.let { scan ->
            rootActionScanValue = scan.toList()
            MctsReplayTrace.record(
                war,
                "action_scan",
                "root action scan completed with per-branch telemetry",
                mapOf("strategy" to arg.debugName, "phase" to "root", "preFilterActionCount" to orderedActions.size, "mandatoryActionCount" to mandatoryActions.size, "deferredActionCount" to deferredActions.size, "finalActionCount" to finalActions.size, "decisions" to scan),
            )
        }
        return finalActions
    }

    /**
     * A bounded last-resort initiation for a collectible card whose parser has
     * no specialized action. The real executor performs exactly one ordinary
     * hand-card gesture through the card's CardAction, then recalculates; the
     * simulator only spends mana/removes the card because it cannot model a
     * Battlecry, target, discover, trade, or choice prompt. The shared prior
     * keeps this action behind modeled actions, and the re-plan telemetry makes
     * a failed/no-state-change attempt observable instead of silently skipping
     * the card.
     */
    private fun createOpaquePlayAction(card: Card): PlayAction {
        val entityId = card.entityId
        return PlayAction(
            { newWar ->
                newWar.cardMap[entityId]?.action?.power()
            },
            { newWar ->
                val current = newWar.cardMap[entityId]
                if (current != null) {
                    current.area.player.usedResources += current.cost.coerceAtLeast(0)
                    val removed = current.area.removeByEntityId(entityId)
                    if (removed != null && removed.cardType !== CardTypeEnum.SPELL) {
                        CardUtil.handleCardExhaustedWhenIntoPlayArea(removed)
                        newWar.me.playArea.safeAdd(removed)
                    }
                }
            },
            card,
            true,
        )
    }

    /**
     * Fallback for a playable location whose card database entry has no
     * specialized generatePowerActions implementation. The live executor
     * still invokes the real CardAction; the simulator only consumes the
     * location activation and marks its cooldown. Deck-specific hooks model
     * the actual summon/effect and may force the next action in the chain.
     */
    private fun createOpaquePowerAction(card: Card): PowerAction {
        val entityId = card.entityId
        return PowerAction(
            { newWar ->
                newWar.cardMap[entityId]?.action?.power()
            },
            { newWar ->
                newWar.cardMap[entityId]?.let { current ->
                    current.isLocationActionCooldown = true
                }
            },
            card,
            true,
        )
    }

    /**
     * 在当前节点状态下构建下一个节点
     */
    fun buildNextNode(
        action: Action,
        arg: MCTSArg = this.arg,
        cloneWar: Boolean = true
    ): MonteCarloTreeNode {
        val beforeWar = if (cloneWar) state.war else state.war.clone()
        val newWar = if (cloneWar) state.war.clone() else state.war
//        新战局应用旧动作
        val shouldSimulate = arg.decisionModel?.shouldSimulateAction(action, beforeWar) != false
        var result = if (shouldSimulate) {
            arg.decisionModel?.beforeSimulatedAction(newWar, action)
                ?: MctsDecisionModel.SimulationResult()
        } else {
            MctsDecisionModel.SimulationResult()
        }
        if (shouldSimulate) action.simulate.accept(newWar)

        val simulatedSummons = if (
            shouldSimulate &&
            action is PlayAction &&
            action.creator != null &&
            action.creator!!.area is HandArea &&
            !action.recalculate
        ) {
            CardTriggerSimulator.simulateAfterPlay(newWar, action.creator!!)
        } else {
            emptyList()
        }
        val afterResult = if (shouldSimulate) {
            arg.decisionModel?.afterSimulatedAction(beforeWar, newWar, action)
                ?: MctsDecisionModel.SimulationResult()
        } else {
            MctsDecisionModel.SimulationResult()
        }
        result = MctsDecisionModel.SimulationResult(
            expectedReward = result.expectedReward + afterResult.expectedReward,
            stopRollout = result.stopRollout || afterResult.stopRollout,
        )
        val nextNode = MonteCarloTreeNode(newWar, action, arg, this, beforeWar, result, simulatedSummons)
        return nextNode
    }

    /**
     * 扩展动作至树中
     * @return 扩展后的新节点，为null表示扩展失败
     */
    fun expand(action: Action, arg: MCTSArg = this.arg): MonteCarloTreeNode? {
        val index = actions.indexOf(action)
        if (index >= 0 && !isExpanded(index)) {
            val nextNode = buildNextNode(action, arg)
            this.actionsExpandedFlag[index] = true
            this.children.add(nextNode)
            return nextNode
        }
        return null
    }

    /**
     * 是否已扩展
     */
    fun isExpanded(index: Int): Boolean {
        if (index >= 0 && index < actions.size) {
            return actionsExpandedFlag[index]
        }
        return true
    }

    /**
     * 是否已完全扩展
     */
    fun isFullExpanded(): Boolean {
        return actions.size == children.size
    }

    /**
     * 获取未扩展的动作
     */
    fun getUnExpanded(): MutableList<Action> {
        val result = mutableListOf<Action>()
        for ((index, action) in actions.withIndex()) {
            if (!isExpanded(index)) {
                result.add(action)
            }
        }
        return result
    }

    /**
     * 是否为叶子节点，即没有任何动作
     */
    fun isLeaf(): Boolean {
        return actions.isEmpty()
    }

    /**
     * 是否为结束节点
     */
    fun isEnd(): Boolean {
        return state.isEnd || state.stopRollout || isLeaf()
    }

    class State(
        val war: War,
        private val arg: MCTSArg,
        private val simulationResult: MctsDecisionModel.SimulationResult,
    ) {

        val score: Double by lazy { calcScore(war, arg) }

        var winCount: Int = 0

        var visitCount: Int = 0

        var valueSum: Double = 0.0

        var lastWin: Boolean = false

        val stopRollout: Boolean = simulationResult.stopRollout

        val isEnd = war.isEnd()

        fun update(win: Boolean?, reward: Double? = null) {
            visitCount++
            val isWin = win?.let {
                lastWin = it
                it
            } ?: lastWin
            if (isWin) {
                winCount++
            }
            valueSum += reward ?: if (isWin) 1.0 else 0.0
        }

        fun averageValue(): Double = if (visitCount == 0) 0.0 else valueSum / visitCount.toDouble()

        fun calcUCB(totalCount: Int, c: Double = 2.0): Double {
            return if (visitCount == 0)
                Int.MAX_VALUE.toDouble()
            else if (arg.experimentalSearch)
                averageValue() + sqrt(c * ln(totalCount.coerceAtLeast(1).toDouble()) / visitCount.toDouble())
            else
                winCount / visitCount + sqrt(c * ln(totalCount.toDouble()) / visitCount.toDouble())
        }

        private fun calcScore(war: War, arg: MCTSArg): Double {
            val currentScore = arg.scoreCalculator.apply(war) + simulationResult.expectedReward +
                (arg.decisionModel?.scoreAdjustment(war) ?: 0.0)
            val surplusTurn = max(arg.turnCount - 1, 0)
//        判断是否需要进行反演
            if (surplusTurn > 0) {
                val inverseArg = MCTSArg(
                    arg.endMillisTime,
                    surplusTurn,
                    arg.turnFactor * arg.turnFactor,
                    (arg.countPerTurn * arg.turnFactor).toInt(),
                    arg.scoreCalculator,
                    arg.enableMultiThread,
                    arg.debugName,
                    arg.decisionModel,
                    arg.experimentalSearch,
                    arg.experimentalTurnBudgetMillis,
                    arg.experimentalActionBudgetMillis,
                    arg.rootSelectionPolicy,
                )
                val inverseWar = war.clone()
                inverseWar.me.apply {
                    playArea.hero?.atc = 0
//                triggerTurnEnd内部可能修改cards，使用副本遍历
                    val cardCopy = playArea.cards.toList()
                    for (card in cardCopy) {
                        if (card.isAlive()) {
                            card.action.triggerTurnEnd(inverseWar)
                        }
                    }
                }
                inverseWar.exchangePlayer()
                inverseWar.currentPlayer = inverseWar.me
                inverseWar.me.apply {
                    //            重置战场疲劳
                    for (card in playArea.cards) {
                        card.resetExhausted()
                        card.numTurnsInPlay++
                    }
                    for (card in handArea.cards) {
                        card.numTurnsInHand++
                    }
                    playArea.hero?.resetExhausted()
                    playArea.power?.resetExhausted()
                    playArea.weapon?.resetExhausted()
//                triggerTurnStart内部可能修改cards，使用副本遍历
                    val cardCopy = playArea.cards.toList()
                    for (card in cardCopy) {
                        if (card.isAlive()) {
                            if (arg.decisionModel?.shouldSimulateTurnStart(card, inverseWar) != false) {
                                card.action.triggerTurnStart(inverseWar)
                            }
                        }
                    }
                }

                val bestActions =
                    MonteCarloTreeSearch(maxDepth = MCTS_DEFAULT_DEPTH + 5).searchBestNode(inverseWar, inverseArg)
                return if (bestActions.isEmpty()) {
                    currentScore
                } else {
                    currentScore - bestActions.last().state.score * arg.turnFactor
                }
            } else {
                return currentScore
            }
        }

    }

}

