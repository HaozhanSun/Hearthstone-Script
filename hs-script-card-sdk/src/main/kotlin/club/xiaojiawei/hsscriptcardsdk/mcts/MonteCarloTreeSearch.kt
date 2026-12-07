package club.xiaojiawei.hsscriptcardsdk.mcts

import club.xiaojiawei.hsscriptcardsdk.bean.InitAction
import club.xiaojiawei.hsscriptcardsdk.bean.Action
import club.xiaojiawei.hsscriptcardsdk.bean.AttackAction
import club.xiaojiawei.hsscriptbase.bean.LRunnable
import club.xiaojiawei.hsscriptcardsdk.bean.MCTSArg
import club.xiaojiawei.hsscriptcardsdk.bean.MctsRootSelectionPolicy
import club.xiaojiawei.hsscriptcardsdk.bean.PlayAction
import club.xiaojiawei.hsscriptcardsdk.bean.PowerAction
import club.xiaojiawei.hsscriptcardsdk.bean.TurnOverAction
import club.xiaojiawei.hsscriptcardsdk.bean.War
import club.xiaojiawei.hsscriptbase.config.CALC_THREAD_POOL
import club.xiaojiawei.hsscriptbase.config.log
import club.xiaojiawei.hsscriptbase.const.BuildInfo
import club.xiaojiawei.hsscriptbase.util.DiagnosticLogChannelPolicy
import club.xiaojiawei.hsscriptbase.util.randomSelect
import java.util.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.function.Function
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min

/**
 * 蒙特卡洛树搜索
 * @author 肖嘉威
 * @date 2025/1/10 10:04
 */
const val MCTS_DEFAULT_DEPTH = 10

class MonteCarloTreeSearch(val maxDepth: Int = MCTS_DEFAULT_DEPTH) {

    private inline fun logRoutineMctsDetail(crossinline message: () -> String) {
        if (DiagnosticLogChannelPolicy.betaNoiseReductionEnabled(BuildInfo.RELEASE_CHANNEL)) {
            log.debug { message() }
        } else {
            log.info { message() }
        }
    }

    private fun select(rootNode: MonteCarloTreeNode, endTime: Long): MonteCarloTreeNode {
        if (rootNode.arg.experimentalSearch) {
            var node = rootNode
            var level = 0
            while (node.isFullExpanded() && !node.isLeaf() && System.currentTimeMillis() < endTime) {
                node = node.children.maxWithOrNull(
                    compareBy<MonteCarloTreeNode> { it.state.calcUCB(node.state.visitCount) }
                        .thenBy { it.state.visitCount },
                ) ?: break
                level++
                if (level >= maxDepth) break
            }
            return node
        }
        var node: MonteCarloTreeNode = rootNode
        var maxUCB = Int.MIN_VALUE.toDouble()
        var level = 0
        while (node.isFullExpanded() && !node.isLeaf() && System.currentTimeMillis() < endTime) {
            val parentNode = node
            val children = node.children
            for (child in children) {
                val ucb = child.state.calcUCB(parentNode.state.visitCount)
                if (ucb > maxUCB) {
                    maxUCB = ucb
                    node = child
                }
            }
            level++
            if (level > maxDepth) {
                break
            }
        }
        return node
    }

    private fun expand(node: MonteCarloTreeNode): MonteCarloTreeNode? {
        var nextNode: MonteCarloTreeNode? = null
        if (!node.isFullExpanded()) {
            val unExpanded = node.getUnExpanded()
            val action = if (node.arg.experimentalSearch && node.arg.decisionModel != null) {
                unExpanded.maxWithOrNull(
                    compareBy<Action> { node.arg.decisionModel.actionPrior(it, node.state.war) + MctsCardDiagnostics.genericOpaqueFallbackPrior(it) }
                        .thenBy { it.javaClass.simpleName },
                ) ?: unExpanded.randomSelect()
            } else {
                unExpanded.randomSelect()
            }
            nextNode = node.expand(action)
        }
        return nextNode
    }

    private fun simulateValue(node: MonteCarloTreeNode, rootNode: MonteCarloTreeNode, endTime: Long): Double {
        var tempNode = node
        var isFirstTempNode = true
        var depth = 0
        while (!tempNode.isEnd() && System.currentTimeMillis() < endTime && depth < maxDepth) {
            val actions = tempNode.actions
            val decisionModel = tempNode.arg.decisionModel
            val action = if (tempNode.arg.experimentalSearch && decisionModel != null) {
                actions.maxWithOrNull(
                    compareBy<Action> { decisionModel.actionPrior(it, tempNode.state.war) + MctsCardDiagnostics.genericOpaqueFallbackPrior(it) }
                        .thenBy { it.javaClass.simpleName },
                ) ?: actions.randomSelect()
            } else {
                actions.randomSelect()
            }

            val nextTempNode = if (isFirstTempNode) {
                isFirstTempNode = false
                tempNode.buildNextNode(action, cloneWar = true)
            } else tempNode.buildNextNode(action, cloneWar = false)

            tempNode = nextTempNode
            depth++
        }
        val score = tempNode.state.score
        return (score - rootNode.state.score).coerceIn(-1000.0, 1000.0)
    }

    private fun simulate(node: MonteCarloTreeNode, rootNode: MonteCarloTreeNode, endTime: Long): Boolean =
        simulateValue(node, rootNode, endTime) > 0.0

    private fun simulateExperimental(node: MonteCarloTreeNode, rootNode: MonteCarloTreeNode, endTime: Long): Double =
        simulateValue(node, rootNode, endTime)

    private fun backPropagation(node: MonteCarloTreeNode, win: Boolean?, reward: Double? = null) {
        var tempNode: MonteCarloTreeNode? = node
        while (tempNode != null) {
            tempNode.state.update(win, reward)
            tempNode = tempNode.parent
        }
    }

    private fun buildBest(rootNode: MonteCarloTreeNode): MutableList<MonteCarloTreeNode> {
        val result = mutableListOf<MonteCarloTreeNode>()

        if (rootNode.arg.experimentalSearch) {
            if (
                rootNode.parent == null &&
                    rootNode.arg.rootSelectionPolicy == MctsRootSelectionPolicy.GLOBAL_TURN_PLAN
            ) {
                return selectGlobalTurnPlan(rootNode).selected?.path?.toMutableList() ?: result
            }
            // In the multi-threaded path the worker receives an already
            // expanded root child.  Keep that worker root in the returned
            // path; otherwise the mandatory root action (for example the
            // cannon) is silently dropped and a later simulated action is
            // dispatched first by the live executor.
            var node: MonteCarloTreeNode? = if (rootNode.parent != null) {
                rootNode
            } else {
                rootNode.children.maxWithOrNull(
                    compareBy<MonteCarloTreeNode> { it.state.visitCount }
                        .thenBy { it.state.averageValue() },
                )
            }
            while (node != null) {
                // Experimental paths are walked from the live root toward
                // descendants.  Preserve that order: the executor consumes
                // path.first() as the next real action.  addFirst() reverses
                // the path and can dispatch a deferred descendant (such as
                // Ragewing) before the legal root action that led to it.
                result.add(node)
                node = node.children.maxWithOrNull(
                    compareBy<MonteCarloTreeNode> { it.state.visitCount }
                        .thenBy { it.state.averageValue() },
                )
            }
            return result
        }

        var maxNode: MonteCarloTreeNode? = rootNode
        var maxScore = Int.MIN_VALUE.toDouble()
        var maxVisit = Int.MIN_VALUE
        var children = rootNode.children.toList()
        while (children.isNotEmpty()) {
            val list = mutableListOf<MonteCarloTreeNode>()
            for (child in children) {
                if (child.isEnd()) {
                    val score = child.state.score
                    if (score > maxScore) {
                        maxNode = child
                        maxScore = score
                    }
//                    if (child.state.visitCount > maxVisit) {
//                        maxNode = child
//                        maxVisit = child.state.visitCount
//                    }
//                    val ucb = child.state.calcUCB(totalCount)
//                    if (ucb > maxUCB) {
//                        maxUCB = ucb
//                        maxNode = child
//                    }
                }
                list.addAll(child.children)
            }
            children = list
        }

        var tempNode: MonteCarloTreeNode? = maxNode
        while (tempNode != null) {
            result.addFirst(tempNode)
            tempNode = tempNode.parent
        }

//        var node: MonteCarloTreeNode? = rootNode
//        while (node != null) {
//            result.add(node)
//            var maxVisit = Int.MIN_VALUE
//            var maxNode: MonteCarloTreeNode? = null
//            for (child in node.children) {
//                if (child.state.visitCount > maxVisit) {
//                    maxNode = child
//                    maxVisit = child.state.visitCount
//                }
//            }
//            node = maxNode
//        }

        return result
    }

    private data class GlobalPlanCandidate(
        val rootChild: MonteCarloTreeNode,
        val path: List<MonteCarloTreeNode>,
        val score: Double,
        val terminalAverageValue: Double,
        val terminalVisits: Int,
    )

    private data class GlobalPlanSelection(
        val selected: GlobalPlanCandidate?,
        val ranked: List<GlobalPlanCandidate>,
    )

    /**
     * Build the best discovered complete path by terminal state score. This
     * is used only by the opt-in global-plan experiment; the legacy and
     * existing experimental strategies retain visit-first path selection.
     */
    private fun buildGlobalPlan(rootWar: War, node: MonteCarloTreeNode): List<MonteCarloTreeNode> {
        val ownPath = listOf(node)
        if (node.children.isEmpty()) return ownPath

        val bestChildPath = node.children
            .map { buildGlobalPlan(rootWar, it) }
            .maxWithOrNull(
                compareBy<List<MonteCarloTreeNode>> {
                    globalPlanScore(rootWar, it)
                }.thenBy {
                    it.lastOrNull()?.state?.averageValue() ?: 0.0
                }.thenBy {
                    it.lastOrNull()?.state?.visitCount ?: 0
                },
            )
            ?: return ownPath
        return ownPath + bestChildPath
    }

    private fun globalPlanScore(rootWar: War, path: List<MonteCarloTreeNode>): Double {
        val terminal = path.lastOrNull() ?: return Double.NEGATIVE_INFINITY
        val actions = path.map { it.applyAction }
        return terminal.state.score +
            (terminal.arg.decisionModel?.turnPlanAdjustment(rootWar, terminal.state.war, actions) ?: 0.0)
    }

    private fun selectGlobalTurnPlan(rootNode: MonteCarloTreeNode): GlobalPlanSelection {
        val rootWar = rootNode.state.war
        // EndTurn is a legal terminal branch, but it must not win global-plan
        // comparison merely because its one-node terminal is more stable
        // while another executable root action is present.
        val hasExecutableRootChild = rootNode.children.any {
            it.applyAction !== TurnOverAction
        }
        val candidates = rootNode.children
            .filter { !hasExecutableRootChild || it.applyAction !== TurnOverAction }
            .map { child ->
            val path = buildGlobalPlan(rootWar, child)
            val terminal = path.last()
            GlobalPlanCandidate(
                rootChild = child,
                path = path,
                score = globalPlanScore(rootWar, path),
                terminalAverageValue = terminal.state.averageValue(),
                terminalVisits = terminal.state.visitCount,
            )
        }
        if (rootNode.arg.debugName.isNotBlank() && hasExecutableRootChild && candidates.size < rootNode.children.size) {
            logRoutineMctsDetail {
                "MCTS_DEBUG_GLOBAL_PLAN_END_TURN_FILTERED strategy=${rootNode.arg.debugName} " +
                    "reason=executable-root-action-present rootChildren=${rootNode.children.size} " +
                    "candidateChildren=${candidates.size}"
            }
        }
        val comparator = compareBy<GlobalPlanCandidate> { it.score }
            .thenBy { it.terminalAverageValue }
            .thenBy { it.terminalVisits }
        // maxWithOrNull keeps the last item when all comparator keys tie.
        // Reverse the stable ascending traversal to preserve that exact tie order.
        val ranked = candidates.sortedWith(comparator).asReversed()
        val selected = candidates.maxWithOrNull(comparator)
        if (rootNode.arg.debugName.isNotBlank()) {
            candidates.sortedByDescending { it.score }.take(12).forEachIndexed { index, candidate ->
                val terminal = candidate.path.last()
                val adjustment = candidate.score - terminal.state.score
                logRoutineMctsDetail {
                    "MCTS_DEBUG_GLOBAL_PLAN strategy=${rootNode.arg.debugName} " +
                        "rank=${index + 1} rootAction=${describeAction(candidate.rootChild.applyAction)} " +
                        "planScore=${"%.3f".format(candidate.score)} " +
                        "terminalScore=${"%.3f".format(terminal.state.score)} " +
                        "planAdjustment=${"%.3f".format(adjustment)} " +
                        "path=${candidate.path.joinToString(" -> ") { describeAction(it.applyAction) }} " +
                        "terminalVisits=${candidate.terminalVisits}"
                }
                MctsReplayTrace.record(
                    rootWar,
                    "search_global_plan_candidate",
                    "root candidate evaluated by complete discovered turn plan",
                    mapOf(
                        "strategy" to rootNode.arg.debugName,
                        "rank" to index + 1,
                        "rootAction" to describeAction(candidate.rootChild.applyAction),
                        "planScore" to candidate.score,
                        "terminalScore" to terminal.state.score,
                        "planAdjustment" to adjustment,
                        "path" to candidate.path.map { describeAction(it.applyAction) },
                        "terminalVisits" to candidate.terminalVisits,
                    ),
                )
            }
        }
        return GlobalPlanSelection(selected, ranked)
    }

    fun searchBestNode(
        war: War, arg: MCTSArg
    ): MutableList<MonteCarloTreeNode> {
        val totalMillisTime = arg.endMillisTime - System.currentTimeMillis()
        val newWar = war.clone()
//        因为对手手牌不可知，所以去除模拟，todo 非正确处理方式
        newWar.rival.handArea.cards.clear()
        val newArg = MCTSArg(
            arg.endMillisTime,
            arg.turnCount,
            arg.turnFactor,
            arg.countPerTurn,
            arg.scoreCalculator,
            false,
            arg.debugName,
            arg.decisionModel,
            arg.experimentalSearch,
            arg.experimentalTurnBudgetMillis,
            arg.experimentalActionBudgetMillis,
            arg.rootSelectionPolicy,
            arg.selectionExplanationObserver,
        )
        val endTime = arg.endMillisTime
        val rootNode = MonteCarloTreeNode(newWar, InitAction, newArg)
        if (arg.debugName.isNotBlank()) {
            val hasNonEndTurnRootAction = rootNode.actions.any { it !== TurnOverAction }
            val rootClassification = when {
                rootNode.actions.isEmpty() -> "NO_LEGAL_ACTION"
                !hasNonEndTurnRootAction && rootNode.actions.any { it === TurnOverAction } -> "END_TURN_ONLY"
                hasNonEndTurnRootAction && rootNode.actions.any { it === TurnOverAction } -> "ACTIONS_AND_END_TURN"
                else -> "ACTIONS_ONLY"
            }
            MctsReplayTrace.record(
                war,
                "search_started",
                "MCTS created a root from the current live state",
                mapOf(
                    "decisionId" to rootNode.rootDecisionId,
                    "strategy" to arg.debugName,
                    "experimentalSearch" to arg.experimentalSearch,
                    "turnCount" to arg.turnCount,
                    "turnFactor" to arg.turnFactor,
                    "countPerTurn" to arg.countPerTurn,
                    "enableMultiThread" to arg.enableMultiThread,
                    "maxDepth" to maxDepth,
                    "legalActionCount" to rootNode.actions.size,
                    "legalActions" to rootNode.actions.map(::describeAction),
                    "hasEndTurn" to rootNode.actions.any { it === TurnOverAction },
                    "rootClassification" to rootClassification,
                ),
            )
            MctsReplayTrace.record(
                war,
                "search_root_classified",
                "root legal-action set classified before MCTS expansion",
                mapOf(
                    "strategy" to arg.debugName,
                    "classification" to rootClassification,
                    "legalActionCount" to rootNode.actions.size,
                    "nonEndTurnActionCount" to rootNode.actions.count { it !== TurnOverAction },
                    "actions" to rootNode.actions.map(::describeAction),
                ),
            )
            if (rootNode.actions.isEmpty()) {
                MctsReplayTrace.record(
                    war,
                    "search_no_legal_action",
                    "root action generation returned no legal action",
                    mapOf("strategy" to arg.debugName),
                )
            }
        }
        val results = Collections.synchronizedList(mutableListOf<MutableList<MonteCarloTreeNode>>())
        val tasks = mutableListOf<CompletableFuture<Void>>()
        val tasker = Function<MonteCarloTreeNode, MutableList<MonteCarloTreeNode>> { newRootNode ->
            var totalCount = 0
            var node: MonteCarloTreeNode

            while (totalCount < newArg.countPerTurn && System.currentTimeMillis() < endTime) {
                node = select(newRootNode, endTime)
                var win: Boolean? = null
                if (!node.isEnd()) {
                    expand(node)?.let {
                        node = it
                        if (newArg.experimentalSearch) {
                            val reward = simulateExperimental(node, newRootNode, endTime)
                            win = reward > 0.0
                            backPropagation(node, win, reward)
                        } else {
                            win = simulate(node, newRootNode, endTime)
                            backPropagation(node, win)
                        }
                    }
                }
                if (!newArg.experimentalSearch) {
                    backPropagation(node, win)
                }
                totalCount++
            }

            buildBest(newRootNode)
        }

        if (arg.enableMultiThread) {
            val maxTaskSize = Runtime.getRuntime().availableProcessors()
            val size = rootNode.actions.size
            val countPerTask = ceil(size / maxTaskSize.toDouble()).toInt()
            var index = 0
            while (index < size && System.currentTimeMillis() < endTime) {
                val endIndex = min(index + countPerTask, size)
                val rootNodesList = mutableListOf<MonteCarloTreeNode>()
                val counts = endIndex - index
                val childArg = MCTSArg(
                    arg.endMillisTime,
                    arg.turnCount,
                    arg.turnFactor,
                    floor(arg.countPerTurn / counts.toDouble()).toInt(),
                    arg.scoreCalculator,
                    false,
                    arg.debugName,
                    arg.decisionModel,
                    arg.experimentalSearch,
                    arg.experimentalTurnBudgetMillis,
                    arg.experimentalActionBudgetMillis,
                    arg.rootSelectionPolicy,
                )
                for (i in index until endIndex) {
                    rootNode.expand(rootNode.actions[i], childArg)?.let { newRootNode ->
                        rootNodesList.add(newRootNode)
                    }
                }
                tasks.add(
                    CompletableFuture.runAsync(
                        LRunnable {
                            for (newRootNode in rootNodesList.reversed()) {
                                results.add(tasker.apply(newRootNode))
                            }
                        }, CALC_THREAD_POOL
                    )
                )
                index = endIndex
            }
        } else {
            results.add(tasker.apply(rootNode))
        }

        if (tasks.isNotEmpty()) {
            try {
                CompletableFuture.allOf(*tasks.toTypedArray()).get(totalMillisTime, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                log.warn(e) { "计算超时" }
                if (arg.debugName.isNotBlank()) {
                    MctsReplayTrace.record(war, "search_runtime_branch", "parallel-search-timeout", mapOf("strategy" to arg.debugName, "error" to e::class.java.simpleName))
                }
            } catch (e: InterruptedException) {
                log.warn(e) { "计算中断" }
                if (arg.debugName.isNotBlank()) {
                    MctsReplayTrace.record(war, "search_runtime_branch", "parallel-search-interrupted", mapOf("strategy" to arg.debugName, "error" to e::class.java.simpleName))
                }
            } catch (e: Exception) {
                log.error(e) { "计算异常" }
                if (arg.debugName.isNotBlank()) {
                    MctsReplayTrace.record(war, "search_runtime_branch", "parallel-search-error", mapOf("strategy" to arg.debugName, "error" to e::class.java.simpleName))
                }
            }
        }

        if (arg.debugName.isNotBlank()) {
            val rootTotal = rootNode.state.visitCount
            val rankedChildren = rootNode.children
                .sortedWith(
                    compareByDescending<MonteCarloTreeNode> { it.state.score }
                        .thenByDescending { it.state.visitCount },
                )
                .take(12)
            logRoutineMctsDetail {
                "MCTS_DEBUG_RANKING strategy=${arg.debugName} " +
                    "legal=${rootNode.actions.size} expanded=${rootNode.children.size} " +
                    "rootVisits=$rootTotal ranking=即时状态评分↓,访问次数↓"
            }
            rankedChildren.forEachIndexed { index, child ->
                val visits = child.state.visitCount
                val winRate = if (visits == 0) 0.0 else child.state.winCount.toDouble() / visits
                val ucb = child.state.calcUCB(rootTotal)
                    logRoutineMctsDetail {
                        "MCTS_DEBUG_CANDIDATE strategy=${arg.debugName} rank=${index + 1} " +
                            "action=${describeAction(child.applyAction)} " +
                            "stateScore=${"%.3f".format(child.state.score)} " +
                            "visits=$visits wins=${child.state.winCount} winRate=${"%.1f".format(winRate * 100)}% " +
                            "ucb=${"%.3f".format(ucb)} " +
                            "simulatedFreeSummons=" +
                            (child.simulatedFreeSummons.joinToString { summon ->
                                "${summon.card.cardId.ifBlank { summon.card.entityName }}(${summon.reason})"
                            }.ifBlank { "none" })
                    }
                    MctsReplayTrace.record(
                        war,
                        "search_candidate",
                        "root candidate ranked by immediate score then visit count",
                        mapOf(
                            "strategy" to arg.debugName,
                            "rank" to index + 1,
                            "action" to describeAction(child.applyAction),
                            "stateScore" to child.state.score,
                            "visits" to visits,
                            "wins" to child.state.winCount,
                            "winRate" to winRate,
                            "ucb" to ucb,
                            "simulatedFreeSummons" to child.simulatedFreeSummons.map {
                                mapOf(
                                    "cardId" to it.card.cardId,
                                    "name" to it.card.entityName,
                                    "reason" to it.reason,
                                )
                            },
                        ),
                    )
            }
        }

        var bestResult: MutableList<MonteCarloTreeNode>? = null
        var selectionMode = when {
            arg.experimentalSearch && arg.rootSelectionPolicy == MctsRootSelectionPolicy.GLOBAL_TURN_PLAN -> "GLOBAL_TURN_PLAN"
            arg.experimentalSearch -> "VISITS_THEN_VALUE"
            else -> "TERMINAL_STATE_SCORE"
        }
        var rankedSelectedActions: List<Action> = emptyList()
        var rankedPolicyEvidence: List<Map<String, Any?>> = emptyList()
        var runnerUpReasonCode = "NO_RUNNER_UP_EVIDENCE"
        var explicitRunnerUpPlanNextAction: String? = null
        if (arg.experimentalSearch) {
            if (arg.rootSelectionPolicy == MctsRootSelectionPolicy.GLOBAL_TURN_PLAN) {
                val selection = selectGlobalTurnPlan(rootNode)
                val selectedPlan = selection.selected
                bestResult = selectedPlan?.path?.toMutableList()
                val distinctPlans = selection.ranked.distinctBy { describeAction(it.rootChild.applyAction) }
                rankedSelectedActions = listOfNotNull(selectedPlan?.rootChild?.applyAction) +
                    distinctPlans.filter { it.rootChild.applyAction !== selectedPlan?.rootChild?.applyAction }
                        .map { it.rootChild.applyAction }
                val orderedPlans = listOfNotNull(selectedPlan) + distinctPlans
                    .filter { it.rootChild.applyAction !== selectedPlan?.rootChild?.applyAction }
                rankedPolicyEvidence = orderedPlans.mapIndexed { index, candidate ->
                    mapOf(
                        "rank" to index + 1,
                        "rootAction" to describeAction(candidate.rootChild.applyAction),
                        "planScore" to candidate.score,
                        "terminalScore" to candidate.path.lastOrNull()?.state?.score,
                        "terminalAverageValue" to candidate.terminalAverageValue,
                        "terminalVisits" to candidate.terminalVisits,
                    )
                }
                explicitRunnerUpPlanNextAction = distinctPlans
                    .firstOrNull { it.rootChild.applyAction !== selectedPlan?.rootChild?.applyAction }
                    ?.path?.getOrNull(1)
                    ?.applyAction?.let(::describeAction)
                runnerUpReasonCode = "LOWER_GLOBAL_PLAN_COMPARATOR_RANK"
                if (arg.debugName.isNotBlank()) {
                    MctsReplayTrace.record(
                        war,
                        "search_selection_branch",
                        if (selectedPlan != null) "global-turn-plan-selected" else "global-turn-plan-no-root-child",
                        mapOf(
                            "strategy" to arg.debugName,
                            "selectedRootAction" to selectedPlan?.let { describeAction(it.rootChild.applyAction) },
                            "selectedPlanScore" to selectedPlan?.score,
                            "selectedPath" to selectedPlan?.path?.map { describeAction(it.applyAction) },
                        ),
                    )
                }
            } else {
                // The master root is the source of truth for the first action.
                // Worker paths may contain a valid descendant path, but selecting
                // one of those paths directly can make the returned first action
                // disagree with the filtered/mandatory root candidates.  Rebuild
                // the path from the selected master-root child so cannon-first,
                // deferred-card, and location-chain constraints survive the
                // worker merge.
                val rootComparator = compareBy<MonteCarloTreeNode> { it.state.visitCount }
                    .thenBy { it.state.averageValue() }
                val rankedRootChildren = rootNode.children.sortedWith(rootComparator).asReversed()
                val selectedRootChild = rootNode.children.maxWithOrNull(rootComparator)
                rankedSelectedActions = listOfNotNull(selectedRootChild?.applyAction) +
                    rankedRootChildren.filterNot { it === selectedRootChild }.map { it.applyAction }
                        .distinctBy(::describeAction)
                rankedPolicyEvidence = rankedSelectedActions.mapIndexedNotNull { index, action ->
                    rootNode.children.firstOrNull { it.applyAction === action }?.let { child ->
                        mapOf(
                            "rank" to index + 1,
                            "action" to describeAction(action),
                            "visits" to child.state.visitCount,
                            "averageValue" to child.state.averageValue(),
                            "stateScore" to child.state.score,
                        )
                    }
                }
                runnerUpReasonCode = "LOWER_VISITS_VALUE_COMPARATOR_RANK"
                bestResult = selectedRootChild?.let { buildBest(it) }
                    ?: if (results.isEmpty()) buildBest(rootNode) else null
                if (arg.debugName.isNotBlank()) {
                    MctsReplayTrace.record(
                        war,
                        "search_selection_branch",
                        when {
                            selectedRootChild != null -> "experimental-master-root-child-selected"
                            results.isEmpty() -> "experimental-root-fallback-because-no-worker-result"
                            else -> "experimental-no-root-child-and-worker-results-present"
                        },
                        mapOf("strategy" to arg.debugName, "hasSelectedRootChild" to (selectedRootChild != null), "workerResultCount" to results.size),
                    )
                }
            }
        } else if (results.isEmpty()) {
            bestResult = buildBest(rootNode)
            val terminals = mutableListOf<MonteCarloTreeNode>()
            var frontier = rootNode.children.toList()
            while (frontier.isNotEmpty()) {
                val next = mutableListOf<MonteCarloTreeNode>()
                frontier.forEach { node ->
                    if (node.isEnd()) terminals += node else next += node.children
                    if (node.isEnd()) next += node.children
                }
                frontier = next
            }
            val rankedTerminals = terminals.sortedByDescending { it.state.score }
            rankedSelectedActions = rankedTerminals.mapNotNull { terminal ->
                var first = terminal
                while (first.parent != null && first.parent !== rootNode) first = first.parent!!
                first.applyAction
            }.distinctBy(::describeAction)
            rankedPolicyEvidence = rankedSelectedActions.mapIndexed { index, action ->
                val terminal = rankedTerminals.firstOrNull { node ->
                    var first = node
                    while (first.parent != null && first.parent !== rootNode) first = first.parent!!
                    first.applyAction === action
                }
                mapOf("rank" to index + 1, "rootAction" to describeAction(action), "terminalScore" to terminal?.state?.score)
            }
            runnerUpReasonCode = "LOWER_TERMINAL_PATH_COMPARATOR_RANK"
        } else {
            val rankedResults = results.filter { it.isNotEmpty() }.sortedByDescending { it.last().state.score }
            bestResult = rankedResults.firstOrNull()
            val distinctResults = rankedResults.distinctBy { it.firstOrNull()?.applyAction?.let(::describeAction) }
            rankedSelectedActions = distinctResults.mapNotNull { it.firstOrNull()?.applyAction }
            rankedPolicyEvidence = distinctResults.mapIndexed { index, path ->
                mapOf(
                    "rank" to index + 1,
                    "rootAction" to path.firstOrNull()?.applyAction?.let(::describeAction),
                    "terminalScore" to path.lastOrNull()?.state?.score,
                )
            }
            runnerUpReasonCode = "LOWER_TERMINAL_PATH_COMPARATOR_RANK"
        }

        var finalResult = bestResult ?: mutableListOf()
        // Action generation can consume the complete experimental action
        // budget (especially while the card parser is still warming up).
        // In that case the root has legal actions but no expanded children,
        // and the old empty path made the live turn-end guard re-plan the
        // same turn until its safety cap was exhausted.  Preserve the
        // model's mandatory/deferred filtering and return one deterministic
        // legal root action so the receding-horizon executor can make real
        // progress even when there was no time for a rollout.
        val hasExecutableResult = finalResult.any {
            it.applyAction !is club.xiaojiawei.hsscriptcardsdk.bean.EmptyAction &&
                it.applyAction !== TurnOverAction
        }
        val hasExecutableRootAction = rootNode.actions.any { it !== TurnOverAction }
        var rootFallbackDispatched = false
        if (arg.experimentalSearch && !hasExecutableResult && hasExecutableRootAction) {
            val previousPath = finalResult.map { describeAction(it.applyAction) }
            val fallbackReason = if (finalResult.isEmpty()) {
                "legal-root-action-without-expanded-child"
            } else {
                "only-end-turn-result-replaced"
            }
            val fallback = rootNode.actions
                .filterNot { it === TurnOverAction }
                .maxWithOrNull(
                    compareBy<Action> { (arg.decisionModel?.actionPrior(it, rootNode.state.war) ?: 0.0) + MctsCardDiagnostics.genericOpaqueFallbackPrior(it) }
                        .thenBy { it.javaClass.simpleName },
                ) ?: rootNode.actions.first()
            rootNode.expand(fallback)?.let { expanded ->
                finalResult = mutableListOf(expanded)
                rootFallbackDispatched = true
                selectionMode = "ROOT_LEGAL_ACTION_FALLBACK"
                val fallbackComparator = compareBy<Action> {
                    (arg.decisionModel?.actionPrior(it, rootNode.state.war) ?: 0.0) +
                        MctsCardDiagnostics.genericOpaqueFallbackPrior(it)
                }.thenBy { it.javaClass.simpleName }
                rankedSelectedActions = listOf(fallback) + rootNode.actions
                    .filter { it !== TurnOverAction && it !== fallback }
                    .sortedWith(fallbackComparator).asReversed()
                rankedPolicyEvidence = rankedSelectedActions.mapIndexed { index, action ->
                    mapOf(
                        "rank" to index + 1,
                        "action" to describeAction(action),
                        "actionPrior" to (arg.decisionModel?.actionPrior(action, rootNode.state.war) ?: 0.0),
                        "opaqueFallbackPrior" to MctsCardDiagnostics.genericOpaqueFallbackPrior(action),
                    )
                }
                runnerUpReasonCode = "LOWER_FALLBACK_COMPARATOR_RANK"
                if (arg.debugName.isNotBlank()) {
                    log.info {
                        "MCTS_DEBUG_ROOT_FALLBACK strategy=${arg.debugName} " +
                            "action=${describeAction(fallback)} " +
                            "reason=$fallbackReason"
                    }
                }
            }
            if (arg.debugName.isNotBlank() && finalResult.isEmpty()) {
                MctsReplayTrace.record(
                    war,
                    "search_runtime_branch",
                    "experimental-root-fallback-could-not-expand",
                    mapOf("strategy" to arg.debugName, "rootLegalActions" to rootNode.actions.map(::describeAction)),
                )
            }
            if (arg.debugName.isNotBlank() && rootFallbackDispatched && !hasExecutableResult) {
                MctsReplayTrace.record(
                    war,
                    "search_runtime_branch",
                    "experimental-only-end-turn-result-replaced",
                    mapOf(
                        "strategy" to arg.debugName,
                        "previousPath" to previousPath,
                        "rootLegalActions" to rootNode.actions.map(::describeAction),
                    ),
                )
            }
        }
        if (arg.debugName.isNotBlank()) {
            logRoutineMctsDetail {
                "MCTS_DEBUG_BEST_PATH strategy=${arg.debugName} " +
                    "path=${finalResult.filter { it.applyAction !is club.xiaojiawei.hsscriptcardsdk.bean.EmptyAction }
                        .joinToString(" -> ") { describeAction(it.applyAction) }
                        .ifBlank { "(empty)" }} " +
                    "selectionRule=${when {
                        arg.experimentalSearch && arg.rootSelectionPolicy == MctsRootSelectionPolicy.GLOBAL_TURN_PLAN ->
                            "best discovered complete turn plan by terminal score plus plan adjustment"
                        arg.experimentalSearch -> "best master-root action by visits/value, then descendant path"
                        else -> "best complete simulated path by final state score"
                    }}"
            }
        }
        val selectedRootAction = finalResult.firstOrNull()?.applyAction
        val rootChildrenByAction = rootNode.children.associateBy { it.applyAction }
        val rootCandidateLimit = 64
        val candidateSummary = rootNode.actions.take(rootCandidateLimit).map { action ->
            val child = rootChildrenByAction[action]
            linkedMapOf<String, Any?>(
                "actionId" to describeAction(action),
                "creatorCardId" to action.creator?.cardId,
                "creatorName" to action.creator?.entityName,
                "creatorEntityId" to action.creator?.entityId,
                "targetEntityId" to (action as? AttackAction)?.targetEntityId,
                "targetIsHero" to (action as? AttackAction)?.targetIsHero,
                "selected" to (action === selectedRootAction),
                "candidateState" to when {
                    action === selectedRootAction -> "SELECTED"
                    child == null -> "LEGAL_NOT_EXPANDED"
                    else -> "LEGAL_SCORED_NOT_SELECTED"
                },
                "visits" to child?.state?.visitCount,
                "value" to child?.state?.averageValue(),
                "stateScore" to child?.state?.score,
                "actionPrior" to (arg.decisionModel?.actionPrior(action, rootNode.state.war) ?: 0.0),
                "actionPriorReason" to arg.decisionModel?.actionPriorReason(action, rootNode.state.war),
                "ucb" to child?.state?.calcUCB(rootNode.state.visitCount),
            )
        }
        val rootScan = rootNode.rootActionScan
        val selectedPlanNextAction = finalResult.getOrNull(1)?.applyAction?.let(::describeAction)
        val runnerUpPlanNextAction = explicitRunnerUpPlanNextAction ?: rankedSelectedActions.getOrNull(1)?.let { secondAction ->
            rootNode.children.firstOrNull { it.applyAction === secondAction }
                ?.let(::buildBest)?.getOrNull(1)?.applyAction?.let(::describeAction)
        }
        val selectedExplanation = MctsDecisionExplanation(
            decisionId = rootNode.rootDecisionId,
            selectionMode = selectionMode,
            selectedAction = selectedRootAction?.let(::describeAction),
            runnerUpAction = rankedSelectedActions.getOrNull(1)?.let(::describeAction),
            selectedActionUi = MctsActionUiText.describe(selectedRootAction),
            runnerUpActionUi = MctsActionUiText.describe(rankedSelectedActions.getOrNull(1)),
            selectedReasonUi = if (selectedRootAction is PlayAction) when (selectionMode) {
                "GLOBAL_TURN_PLAN" -> "本回合计划收益最高"
                "TERMINAL_STATE_SCORE" -> "完整计划评分最高"
                "ROOT_LEGAL_ACTION_FALLBACK" -> "合法动作兜底选择"
                else -> "搜索优先选择"
            } else null,
            selectedPlanNextActionUi = MctsActionUiText.describe(finalResult.getOrNull(1)?.applyAction),
            runnerUpReasonCode = when {
                rankedSelectedActions.size > 1 -> runnerUpReasonCode
                selectedRootAction == null && rootNode.actions.any { it !== TurnOverAction } -> "NO_RUNNER_UP_EVIDENCE"
                rootNode.actions.count { it !== TurnOverAction } > 1 -> "NO_RUNNER_UP_EVIDENCE"
                else -> "NO_SECOND_LEGAL_CANDIDATE"
            },
            selectedPlanNextAction = selectedPlanNextAction,
            runnerUpPlanNextAction = runnerUpPlanNextAction,
            filteredAlternativeCount = rootScan.count { it["outcome"] == "FILTERED" },
            operatorWarnings = MctsOperatorDiagnostics.fromRootScan(rootScan),
            selectedPolicyEvidence = rankedPolicyEvidence.getOrNull(0).orEmpty(),
            runnerUpPolicyEvidence = rankedPolicyEvidence.getOrNull(1).orEmpty(),
            selectedPlanPath = finalResult.map { describeAction(it.applyAction) },
        )
        runCatching { arg.selectionExplanationObserver?.invoke(selectedExplanation) }
        if (arg.debugName.isNotBlank()) {
            MctsReplayTrace.record(
                war,
                "search_decision_explanation",
                "selected action and true runner-up captured from the active selection policy",
                selectedExplanation.toRecord() + mapOf(
                    "selectedPlanPath" to finalResult.map { describeAction(it.applyAction) },
                    "runnerUpRankedBySamePolicy" to (rankedSelectedActions.size > 1),
                    "filteredAlternatives" to rootScan.filter { it["outcome"] == "FILTERED" }.take(128),
                ),
            )
        }
        val handScanByEntity = rootScan
            .filter { it["kind"] == "HAND_CARD" }
            .associateBy { it["entityId"]?.toString().orEmpty() }
        val liveCardsByEntity = war.me.handArea.cards.associateBy { it.entityId }
        val inputStateDiscrepancies = rootNode.state.war.me.handArea.cards.mapNotNull { searchCard ->
            val liveCard = liveCardsByEntity[searchCard.entityId] ?: return@mapNotNull null
            if (liveCard.isUncertain == searchCard.isUncertain) null else mapOf(
                "entityId" to searchCard.entityId,
                "cardId" to searchCard.cardId,
                "liveUncertain" to liveCard.isUncertain,
                "searchRootUncertain" to searchCard.isUncertain,
                "effect" to "search-root-copy-changed-card-uncertainty",
            )
        }
        fun ownHandAudit(cards: List<club.xiaojiawei.hsscriptcardsdk.bean.Card>, attachScan: Boolean) =
            cards.take(64).map { card ->
                mapOf(
                    "cardId" to card.cardId,
                    "name" to card.entityName,
                    "entityId" to card.entityId,
                    "uncertain" to card.isUncertain,
                    "recognition" to when {
                        card.isUncertain -> "UNCERTAIN"
                        card.cardId.isBlank() -> "UNKNOWN_CARD_ID"
                        card.entityName.isBlank() || card.entityName.startsWith("UNKNOWN ENTITY") -> "ID_ONLY"
                        else -> "IDENTIFIED"
                    },
                    "rootGeneration" to if (attachScan) handScanByEntity[card.entityId]?.let { scan ->
                        mapOf(
                            "route" to scan["route"],
                            "outcome" to scan["outcome"],
                            "reason" to scan["reason"],
                            "candidateActions" to scan["candidateActions"],
                        )
                    } else null,
                )
            }
        MctsReplayTrace.record(
            war,
            "root_decision_summary",
            "bounded own-hand, root-generation, filtering, and candidate-value audit",
            mapOf(
                "decisionId" to rootNode.rootDecisionId,
                "strategy" to arg.debugName,
                "liveOwnHand" to ownHandAudit(war.me.handArea.cards, attachScan = false),
                "searchRootOwnHand" to ownHandAudit(rootNode.state.war.me.handArea.cards, attachScan = true),
                "inputStateDiscrepancies" to inputStateDiscrepancies.take(64),
                "inputStateDiscrepanciesTruncated" to (inputStateDiscrepancies.size > 64),
                "liveHandTruncated" to (war.me.handArea.cards.size > 64),
                "searchRootHandTruncated" to (rootNode.state.war.me.handArea.cards.size > 64),
                "candidateCount" to rootNode.actions.size,
                "candidateLimit" to rootCandidateLimit,
                "candidatesTruncated" to (rootNode.actions.size > rootCandidateLimit),
                "candidates" to candidateSummary,
                "filterDecisions" to rootScan.take(128),
                "filterDecisionLimit" to 128,
                "filterDecisionsTruncated" to (rootScan.size > 128),
                "selectedActionId" to selectedRootAction?.let(::describeAction),
                "selectionExplanation" to selectedExplanation.toRecord(),
            ),
        )
        MctsReplayTrace.record(
            war,
            "search_selected",
            if (finalResult.isEmpty()) {
                "search returned no executable path; the caller must inspect whether only EndTurn or no legal action remained"
            } else "selected the best path using the configured MCTS selection rule",
            mapOf(
                "decisionId" to rootNode.rootDecisionId,
                "strategy" to arg.debugName,
                "experimentalSearch" to arg.experimentalSearch,
                "path" to finalResult.filter { it.applyAction !is club.xiaojiawei.hsscriptcardsdk.bean.EmptyAction }
                    .map { describeAction(it.applyAction) },
                "pathLength" to finalResult.size,
                "rootLegalActionCount" to rootNode.actions.size,
                "rootLegalActions" to rootNode.actions.map(::describeAction),
                "selectedRootAction" to selectedRootAction?.let(::describeAction),
                "selectedFinalScore" to finalResult.lastOrNull()?.state?.score,
                "selectionExplanation" to selectedExplanation.toRecord(),
            ),
        )
        return finalResult
    }

    private fun describeAction(action: Action): String {
        if (action === TurnOverAction) return "结束回合"
        val creator = action.creator
        val card = creator?.let {
            "${it.cardId.ifBlank { "NO_ID" }}:${MctsCardDiagnostics.displayName(it)}" +
                "(cost=${it.cost},entity=${it.entityId})"
        } ?: "无来源卡牌"
        val kind = when (action) {
            is PlayAction -> "打出"
            is AttackAction -> "攻击"
            is PowerAction -> "使用技能/效果"
            else -> action.javaClass.simpleName
        }
        return "$kind($card)"
    }

}
