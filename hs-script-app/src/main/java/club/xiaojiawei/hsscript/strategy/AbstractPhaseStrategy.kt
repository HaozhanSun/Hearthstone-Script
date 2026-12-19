package club.xiaojiawei.hsscript.strategy

import club.xiaojiawei.hsscript.bean.log.Block
import club.xiaojiawei.hsscript.bean.log.ExtraEntity
import club.xiaojiawei.hsscript.bean.log.TagChangeEntity
import club.xiaojiawei.hsscript.consts.*
import club.xiaojiawei.hsscript.enums.BlockTypeEnum
import club.xiaojiawei.hsscript.enums.ConfigEnum
import club.xiaojiawei.hsscript.interfaces.closer.ThreadCloser
import club.xiaojiawei.hsscript.listener.WorkTimeListener
import club.xiaojiawei.hsscript.listener.log.PowerLogListener
import club.xiaojiawei.hsscript.status.TaskManager
import club.xiaojiawei.hsscript.status.surrender.NeverSurrenderPolicy
import club.xiaojiawei.hsscript.status.surrender.PowerLogTerminalTailReader
import club.xiaojiawei.hsscript.status.surrender.SurrenderPolicy
import club.xiaojiawei.hsscript.strategy.phase.ReplaceCardPhaseStrategy
import club.xiaojiawei.hsscript.utils.ConfigUtil
import club.xiaojiawei.hsscript.utils.GameUtil
import club.xiaojiawei.hsscript.utils.PowerLogUtil
import club.xiaojiawei.hsscript.utils.PowerLogUtil.dealChangeEntity
import club.xiaojiawei.hsscript.utils.PowerLogUtil.dealFullEntity
import club.xiaojiawei.hsscript.utils.PowerLogUtil.dealShowEntity
import club.xiaojiawei.hsscript.utils.PowerLogUtil.dealTagChange
import club.xiaojiawei.hsscript.utils.PowerLogUtil.isRelevance
import club.xiaojiawei.hsscript.utils.SystemUtil
import club.xiaojiawei.hsscriptbase.config.log
import club.xiaojiawei.hsscriptbase.enums.StepEnum
import club.xiaojiawei.hsscriptbase.enums.WarPhaseEnum
import club.xiaojiawei.hsscriptbase.interfaces.PhaseStrategy
import club.xiaojiawei.hsscriptbase.util.RandomUtil
import club.xiaojiawei.hsscriptbase.util.isTrue
import club.xiaojiawei.hsscriptcardsdk.status.WAR
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/**
 * 游戏阶段抽象类
 * @author 肖嘉威
 * @date 2022/11/26 17:59
 */
abstract class AbstractPhaseStrategy : PhaseStrategy {

    protected val war = WAR
    private val lastTerminalSkipLog = AtomicReference<String?>(null)

    override fun deal(line: String) {
        dealing = true
        try {
            beforeDeal()
            afterDeal(dealLog(line))
        } finally {
            dealing = false
        }
    }

    private fun dealLog(line: String): Boolean {
        val logFile = PowerLogListener.logFile
        logFile ?: return false
        var l: String? = line
        var firstObservedLine = true
        // A phase handler may consume the tail of the file while it waits for
        // the next state transition. Bound one pass so one malformed or very
        // large power-log burst cannot monopolize the listener forever.
        val deadlineNanos = System.nanoTime() + 2_000_000_000L
        var processedLines = 0
        while (WorkTimeListener.working && processedLines++ < 2_000 && System.nanoTime() < deadlineNanos) {
            try {
                // dealNewLog observes its triggering line before entering this
                // phase handler. Every later line here is read directly from
                // the shared cursor and must also reach the terminal tracker;
                // otherwise phase transitions can consume surrender proof
                // before the outer listener sees it.
                if (firstObservedLine) {
                    firstObservedLine = false
                } else if (l != null) {
                    PowerLogListener.observeCurrentGameTerminalEvidenceLine(l)
                }
                if (l == null) {
                    SystemUtil.delay(RandomUtil.getInteractionDelay(100))
                } else if (isRelevance(l)) {
                    if (log.isDebugEnabled()) {
                        log.debug { l }
                    }
                    if (l.contains(TAG_CHANGE)) {
                        val phaseTransitionDetected = dealTagChangeThenIsOver(l, dealTagChange(l))
                        if (surrenderImmediatelyForPlayedOpponentCard()) return true
                        if (surrenderImmediatelyForResolvedOpponentHero()) return true
                        if (surrenderImmediatelyForCurrentRank()) return true
                        if (phaseTransitionDetected || war.currentTurnStep == StepEnum.FINAL_GAMEOVER) {
                            if (war.currentTurnStep == StepEnum.FINAL_GAMEOVER) {
                                val tailResult = PowerLogTerminalTailReader.observeUntilComplete(
                                    file = logFile,
                                    maxLines = 256,
                                    deadlineNanos = System.nanoTime() + 100_000_000L,
                                    observeLine = PowerLogListener::observeCurrentGameTerminalEvidenceLine,
                                )
                                log.info {
                                    "POWER_LOG_TERMINAL_TAIL_DRAIN result=${tailResult.stopReason} " +
                                        "lines=${tailResult.linesRead}"
                                }
                            }
                            return true
                        }
                    } else if (l.contains(SHOW_ENTITY)) {
                        val phaseTransitionDetected = dealShowEntityThenIsOver(l, dealShowEntity(l, logFile))
                        if (surrenderImmediatelyForPlayedOpponentCard()) return true
                        if (surrenderImmediatelyForResolvedOpponentHero()) return true
                        if (surrenderImmediatelyForCurrentRank()) return true
                        if (phaseTransitionDetected) return true
                    } else if (l.contains(FULL_ENTITY)) {
                        val phaseTransitionDetected = dealFullEntityThenIsOver(l, dealFullEntity(l, logFile))
                        if (surrenderImmediatelyForPlayedOpponentCard()) return true
                        if (surrenderImmediatelyForResolvedOpponentHero()) return true
                        if (surrenderImmediatelyForCurrentRank()) return true
                        if (phaseTransitionDetected) return true
                    } else if (l.contains(CHANGE_ENTITY)) {
                        val phaseTransitionDetected = dealChangeEntityThenIsOver(l, dealChangeEntity(l, logFile))
                        if (surrenderImmediatelyForPlayedOpponentCard()) return true
                        if (surrenderImmediatelyForResolvedOpponentHero()) return true
                        if (surrenderImmediatelyForCurrentRank()) return true
                        if (phaseTransitionDetected) return true
                    } else if (l.contains(BLOCK_TYPE) || l.contains(BLOCK_START_NULL)) {
                        val phaseTransitionDetected = dealBlockIsOver(l, PowerLogUtil.dealBlock(l))
                        if (surrenderImmediatelyForPlayedOpponentCard()) return true
                        if (surrenderImmediatelyForResolvedOpponentHero()) return true
                        if (surrenderImmediatelyForCurrentRank()) return true
                        if (phaseTransitionDetected) return true
                    } else if (l.contains(BLOCK_END) || l.contains(BLOCK_END_NULL)) {
                        val phaseTransitionDetected = dealBlockEndIsOver(l, PowerLogUtil.dealBlockEnd(l))
                        if (surrenderImmediatelyForPlayedOpponentCard()) return true
                        if (surrenderImmediatelyForResolvedOpponentHero()) return true
                        if (surrenderImmediatelyForCurrentRank()) return true
                        if (phaseTransitionDetected) return true
                    } else {
                        val phaseTransitionDetected = dealOtherThenIsOver(l)
                        if (surrenderImmediatelyForPlayedOpponentCard()) return true
                        if (surrenderImmediatelyForResolvedOpponentHero()) return true
                        if (surrenderImmediatelyForCurrentRank()) return true
                        if (phaseTransitionDetected) return true
                    }
                }
                l = logFile.readLine()
            } catch (e: IOException) {
                log.warn(e) {
                    "POWER_LOG_PHASE_READ_FAILED phase=${WarPhaseEnum.find(this@AbstractPhaseStrategy)?.name ?: "UNKNOWN"} " +
                        "action=yield-and-rescan"
                }
                return false
            }
        }
        return false
    }

    /**
     * A live Power.log event can reveal a registered opponent card before the
     * next turn-start callback. Dispatch it immediately through the same
     * surrender executor as the hero/rank policies. Historical replay is
     * state-only and must never generate a live surrender click.
     */
    private fun surrenderImmediatelyForPlayedOpponentCard(): Boolean {
        if (PowerLogListener.replayingExistingLog ||
            SurrenderPolicy.opponentCardSurrenderWasTriggered()
        ) {
            return false
        }
        val result = SurrenderPolicy.evaluateOpponentPlayedCard(war) ?: return false
        SurrenderPolicy.markOpponentCardSurrenderTriggered()
        log.warn {
            "立即投降：检测到对手已打出的注册卡牌 " +
                "rule=${result.ruleId} reason=${result.reason ?: "none"}"
        }
        return dispatchSurrenderDecision(result, source = "opponent-card-played")
    }

    /**
     * The opponent portrait can become known while the initial hand is still
     * on screen.  Handle that event at the common log boundary so every early
     * phase gets the same behavior, canceling a delayed mulligan worker before
     * it can click anything.
     */
    private fun surrenderImmediatelyForResolvedOpponentHero(): Boolean {
        if (GameUtil.isTerminalGameState()) {
            val marker = "${war.currentPhase.name}|${war.currentTurnStep?.name ?: "NONE"}|" +
                "${war.won}|${war.lost}|${war.conceded}"
            if (lastTerminalSkipLog.getAndSet(marker) != marker) {
                log.info {
                    "SURRENDER_POLICY_SKIPPED reason=terminal-state-priority " +
                        "phase=${war.currentPhase.name} step=${war.currentTurnStep?.name ?: "NONE"}"
                }
            }
            return true
        }
        lastTerminalSkipLog.set(null)
        val result = SurrenderPolicy.evaluateOpponentHeroBeforeMulligan(war) ?: return false
        return dispatchSurrenderDecision(result, "opponent-hero")
    }

    private fun surrenderImmediatelyForCurrentRank(): Boolean {
        if (GameUtil.isTerminalGameState()) return true
        if (war.currentPhase == WarPhaseEnum.REPLACE_CARD) {
            // The rank read belongs to ReplaceCardPhaseStrategy's bounded
            // asynchronous preflight.  Never let PaddleX or Tesseract block
            // the Power.log listener or consume the mulligan window here.
            return false
        }
        val result = SurrenderPolicy.evaluateCurrentRankBeforeMulligan() ?: return false
        return dispatchSurrenderDecision(result, "current-rank")
    }

    /**
     * Keep policy intent separate from client input. A non-surrender result
     * blocks only that surrender request; it must never pause the runtime or
     * cancel the normal phase worker. The game continues through its ordinary
     * phase handling.
     */
    protected fun dispatchSurrenderDecision(
        result: club.xiaojiawei.hsscript.status.surrender.SurrenderRuleResult,
        source: String,
        rankSurrenderCapability: club.xiaojiawei.hsscript.status.surrender.MulliganRankDispatchBarrier.SurrenderCapability? = null,
    ): Boolean {
        if (result.shouldSurrender && !SurrenderPolicy.isAutomatedSurrenderAllowed()) {
            log.warn {
                "SURRENDER_ACTION_BLOCKED source=$source rule=${result.ruleId} " +
                    "reason=selected-casual-mode pause=false dispatch=false continue=true"
            }
            return false
        }
        if (result.blocksAutomaticSurrender || !result.shouldSurrender) {
            log.warn {
                "SURRENDER_ACTION_BLOCKED source=$source rule=${result.ruleId} " +
                    "reason=${result.reason ?: "none"} pause=false dispatch=false continue=true"
            }
            return false
        }
        cancelAllTask()
        if (war.currentPhase == WarPhaseEnum.REPLACE_CARD) {
            ReplaceCardPhaseStrategy.cancelRankPreflight("surrender-requested-$source")
        }
        log.warn {
            "SURRENDER_ACTION_REQUESTED source=$source rule=${result.ruleId} " +
                "reason=${result.reason ?: "none"} dispatch=requested"
        }
        val dispatched = GameUtil.surrender(
            skipEndTurn = true,
            reason = result.reason,
            mandatoryRank = NeverSurrenderPolicy.isMandatoryRankDispatch(source, result.ruleId),
            rankSurrenderCapability = rankSurrenderCapability,
        )
        if (!dispatched) {
            log.warn {
                "SURRENDER_ACTION_BLOCKED source=$source rule=${result.ruleId} " +
                    "reason=surrender-executor-rejected requestedReason=${result.reason ?: "none"} " +
                    "pause=false dispatch=false continue=true"
            }
        }
        return dispatched
    }

    protected fun beforeDeal() {
        WarPhaseEnum.find(this)?.let {
            log.info { "当前处于：" + it.comment }
        }
    }

    protected fun afterDeal(phaseTransitionDetected: Boolean) {
        WarPhaseEnum.find(this)?.let {
            if (phaseTransitionDetected) {
                log.info { it.comment + " -> 阶段转换已确认" }
            } else {
                log.info { it.comment + "本次日志批处理结束，等待新的阶段事件" }
            }
        }
    }

    protected open fun dealTagChangeThenIsOver(line: String, tagChangeEntity: TagChangeEntity): Boolean {
        return false
    }

    protected open fun dealShowEntityThenIsOver(line: String, extraEntity: ExtraEntity): Boolean {
        return false
    }

    protected open fun dealFullEntityThenIsOver(line: String, extraEntity: ExtraEntity): Boolean {
        return false
    }

    protected open fun dealChangeEntityThenIsOver(line: String, extraEntity: ExtraEntity): Boolean {
        return false
    }

    protected open fun dealBlockIsOver(line: String, block: Block): Boolean {
        return false
    }

    protected open fun dealBlockEndIsOver(line: String, block: Block?): Boolean {
        if (ConfigUtil.getBoolean(ConfigEnum.KILLED_SURRENDER) && !WAR.isMyTurn && block != null) {
            if (block.blockType === BlockTypeEnum.ATTACK || block.blockType === BlockTypeEnum.POWER) {
                GameUtil.triggerReachingMyHeroDeadLine()
            }
        }
        return false
    }

    protected open fun dealOtherThenIsOver(line: String): Boolean {
        return false
    }

    companion object : ThreadCloser {

        init {
            TaskManager.addTask(this)
        }

        var dealing = false
        private val tasks: MutableList<Thread> = mutableListOf()

        fun addTask(task: Thread) {
            tasks.add(task)
        }

        fun cancelAllTask() = cancelAllTask(null)

        fun cancelAllTask(origin: club.xiaojiawei.hsscriptcardsdk.mcts.PhaseCancellationOrigin?) {
            val toList = tasks.toList()
            tasks.clear()
            toList.forEach {
                it.isAlive.isTrue {
                    // Best-effort evidence must never prevent or replace the interrupt.
                    val evidence = runCatching {
                        club.xiaojiawei.hsscriptcardsdk.mcts.ControllerCancellationCorrelation.beforeInterrupt(it, origin)
                    }.getOrNull()
                    try {
                        it.interrupt()
                    } catch (error: Throwable) {
                        runCatching {
                            club.xiaojiawei.hsscriptcardsdk.mcts.ControllerCancellationCorrelation.interruptFailed(it, evidence)
                        }
                        throw error
                    }
                }
            }
        }

        override fun stopAll() {
            cancelAllTask()
        }
    }

}
