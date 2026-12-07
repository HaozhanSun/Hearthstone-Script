package club.xiaojiawei.hsscriptcardsdk.mcts

import club.xiaojiawei.hsscriptcardsdk.bean.Card
import club.xiaojiawei.hsscriptcardsdk.CardAction
import club.xiaojiawei.hsscriptcardsdk.bean.MCTSArg
import club.xiaojiawei.hsscriptcardsdk.bean.MctsRootSelectionPolicy
import club.xiaojiawei.hsscriptcardsdk.bean.Player
import club.xiaojiawei.hsscriptcardsdk.bean.PlayAction
import club.xiaojiawei.hsscriptcardsdk.bean.TestCardAction
import club.xiaojiawei.hsscriptcardsdk.bean.War
import club.xiaojiawei.hsscriptbase.enums.WarPhaseEnum
import club.xiaojiawei.hsscriptcardsdk.enums.CardTypeEnum
import java.nio.file.Files
import java.util.function.Consumer
import java.util.function.Function
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MctsRootDecisionTelemetryTest {
    @Test
    fun `root scan warns for partial identity and dedupes repeated card warning per game turn`() {
        val war = testWar().apply { me.resources = 10; me.turn = 12; startTime = 1796623898642L }
        val idOnly = Card(GeneratedPlayAction()).apply {
            cardId = "VAC_938"
            entityName = "UNKNOWN ENTITY [cardType=MINION]"
            entityId = "entity-vac-938"
            cost = 1
            cardType = CardTypeEnum.MINION
            atc = 3
            health = 3
            action.belongCard = this
        }
        war.addCard(idOnly, war.me.handArea)
        val node = MonteCarloTreeNode(
            war,
            club.xiaojiawei.hsscriptcardsdk.bean.InitAction,
            MCTSArg(Long.MAX_VALUE, 1, 0.5, 1, Function { 0.0 }, false),
        )
        val handRow = node.rootActionScan.single { it["kind"] == "HAND_CARD" && it["cardId"] == "VAC_938" }
        assertEquals("ID_ONLY", handRow["recognition"])
        assertEquals("UNKNOWN_ENTITY_NAME", handRow["snapshotStatus"])
        assertEquals("ADDED", handRow["outcome"])
        val warnings = MctsOperatorDiagnostics.fromRootScan(node.rootActionScan)
        assertEquals(1, warnings.size)
        assertTrue(warnings.single().identityIncomplete)
        assertEquals(listOf("ID_ONLY", "UNKNOWN_ENTITY_NAME"), warnings.single().reasonCodes)
        assertEquals(
            listOf("ID_ONLY", "UNKNOWN_ENTITY_NAME"),
            warnings.single().toRecord()["reasonCodes"],
        )
        assertFalse(warnings.single().toUiLine().contains("VAC_938"))
        assertFalse(warnings.single().toUiLine().contains("entity-vac-938"))

        val deduper = MctsOperatorWarningDeduper()
        assertTrue(deduper.shouldEmit(war.startTime.toString(), warnings.single()))
        assertFalse(deduper.shouldEmit(war.startTime.toString(), warnings.single()))
        val otherEntity = warnings.single().copy(cardKey = "entity-vac-copy")
        assertTrue(deduper.shouldEmit(war.startTime.toString(), otherEntity))
        assertTrue(deduper.shouldEmit("next-game", warnings.single()))
        assertFalse(deduper.shouldEmit("next-game", warnings.single()))
    }

    @Test
    fun `database display name does not erase incomplete authoritative hand identity`() {
        val warning = MctsOperatorDiagnostics.fromRootScan(
            listOf(
                mapOf(
                    "kind" to "HAND_CARD",
                    "cardId" to "GDB_320",
                    "entityId" to "entity-34",
                    "name" to "艾瑞达蛮兵",
                    "identityName" to "艾瑞达蛮兵",
                    "recognition" to "ID_ONLY",
                    "snapshotStatus" to "UNKNOWN_ENTITY_NAME",
                ),
            ),
        ).single()

        assertEquals("艾瑞达蛮兵", warning.cardName)
        assertTrue(warning.identityIncomplete)
        assertEquals(listOf("ID_ONLY", "UNKNOWN_ENTITY_NAME"), warning.reasonCodes)
        assertEquals(true, warning.toRecord()["identityIncomplete"])
    }

    @Test
    fun `identity causes are allowlisted from root scan recognition and snapshot status`() {
        val warnings = MctsOperatorDiagnostics.fromRootScan(
            listOf(
                mapOf(
                    "kind" to "HAND_CARD", "cardId" to "GDB_320", "entityId" to "e1",
                    "name" to "艾瑞达蛮兵", "recognition" to "ID_ONLY",
                    "snapshotStatus" to "UNKNOWN_ENTITY_NAME",
                ),
                mapOf(
                    "kind" to "HAND_CARD", "cardId" to "INVALID", "entityId" to "e2",
                    "name" to "测试牌", "recognition" to "IDENTIFIED",
                    "snapshotStatus" to "INVALID_CARD_TYPE",
                ),
                mapOf(
                    "kind" to "HAND_CARD", "cardId" to "", "entityId" to "e3",
                    "name" to "未知卡牌", "recognition" to "UNKNOWN_CARD_ID",
                    "snapshotStatus" to "MISSING_CARD_ID",
                ),
                mapOf(
                    "kind" to "HAND_CARD", "cardId" to "UNTRUSTED", "entityId" to "e4",
                    "name" to "测试牌", "recognition" to "UNRECOGNIZED_VENDOR_TOKEN",
                    "snapshotStatus" to "UNRECOGNIZED_VENDOR_STATUS",
                ),
            ),
        )

        assertEquals(3, warnings.size)
        assertEquals(listOf("ID_ONLY", "UNKNOWN_ENTITY_NAME"), warnings[0].reasonCodes)
        assertEquals(listOf("INVALID_CARD_TYPE"), warnings[1].reasonCodes)
        assertEquals(listOf("UNKNOWN_CARD_ID", "MISSING_CARD_ID"), warnings[2].reasonCodes)
        assertFalse(warnings.any { it.cardId == "UNTRUSTED" })
    }

    @Test
    fun `root scan warning captures generated play rejected by model and ignores insufficient mana`() {
        val war = testWar().apply { me.resources = 2; me.turn = 5 }
        val rejected = Card(GeneratedPlayAction()).apply {
            cardId = "MODEL_REJECTED"
            entityId = "entity-model-rejected"
            entityName = "模型过滤测试牌"
            cardType = CardTypeEnum.MINION
            cost = 1
            action.belongCard = this
        }
        val unaffordable = Card(GeneratedPlayAction()).apply {
            cardId = "TOO_EXPENSIVE"
            entityId = "entity-too-expensive"
            entityName = "高费测试牌"
            cardType = CardTypeEnum.MINION
            cost = 9
            action.belongCard = this
        }
        war.addCard(rejected, war.me.handArea)
        war.addCard(unaffordable, war.me.handArea)
        val model = object : MctsDecisionModel {
            override fun isActionLegal(action: club.xiaojiawei.hsscriptcardsdk.bean.Action, war: War): Boolean =
                action.creator?.entityId != rejected.entityId

            override fun actionFilterReason(
                action: club.xiaojiawei.hsscriptcardsdk.bean.Action,
                war: War,
            ): String? = if (action.creator?.entityId == rejected.entityId) "test-model-veto" else null
        }
        val node = MonteCarloTreeNode(
            war,
            club.xiaojiawei.hsscriptcardsdk.bean.InitAction,
            MCTSArg(Long.MAX_VALUE, 1, 0.5, 1, Function { 0.0 }, false, decisionModel = model),
        )
        val warnings = MctsOperatorDiagnostics.fromRootScan(node.rootActionScan)
        assertEquals(1, warnings.size)
        assertEquals("entity-model-rejected", warnings.single().entityId)
        assertEquals(listOf("test-model-veto"), warnings.single().reasonCodes)
        assertEquals("模型过滤测试牌动作暂缓，请查看脚本日志。", warnings.single().toUiLine())
        assertFalse(warnings.single().toUiLine().contains("MODEL_REJECTED"))
        assertTrue(node.rootActionScan.any { it["reason"] == "insufficient-mana" })
    }

    @Test
    fun `global plan explanation uses distinct root actions and preserves separate plan continuations`() {
        val rootDir = Files.createTempDirectory("mcts-global-explanation-").toFile()
        val oldRoot = System.getProperty("hs.script.mcts-replay.dir")
        System.setProperty("hs.script.mcts-replay.dir", rootDir.absolutePath)
        try {
            val war = testWar().apply {
                me.resources = 2
                me.turn = 3
                startTime = 987656L
            }
            war.addCard(minion("TEST_GLOBAL_A", "Global A", "global-a", 1), war.me.handArea)
            war.addCard(minion("TEST_GLOBAL_B", "Global B", "global-b", 1), war.me.handArea)
            val idOnly = Card(GeneratedPlayAction()).apply {
                cardId = "VAC_938"
                entityName = "UNKNOWN ENTITY [cardType=MINION]"
                entityId = "entity-vac-938-global"
                cost = 1
                cardType = CardTypeEnum.MINION
                atc = 1
                health = 2
                action.belongCard = this
            }
            war.addCard(idOnly, war.me.handArea)
            var explanation: MctsDecisionExplanation? = null
            val result = MonteCarloTreeSearch().searchBestNode(
                war,
                MCTSArg(
                    endMillisTime = System.currentTimeMillis() + 1_500L,
                    turnCount = 1,
                    turnFactor = 0.5,
                    countPerTurn = 100,
                    scoreCalculator = Function { it.me.playArea.cards.size.toDouble() },
                    enableMultiThread = false,
                    debugName = "global-explanation-test",
                    experimentalSearch = true,
                    experimentalActionBudgetMillis = 1_500L,
                    rootSelectionPolicy = MctsRootSelectionPolicy.GLOBAL_TURN_PLAN,
                    selectionExplanationObserver = { explanation = it },
                ),
            )

            assertTrue(result.isNotEmpty())
            assertEquals("GLOBAL_TURN_PLAN", explanation?.selectionMode)
            assertEquals("LOWER_GLOBAL_PLAN_COMPARATOR_RANK", explanation?.runnerUpReasonCode)
            val identityWarning = explanation?.operatorWarnings.orEmpty().single {
                it.entityId == "entity-vac-938-global"
            }
            assertTrue(identityWarning.identityIncomplete)
            assertEquals(listOf("ID_ONLY", "UNKNOWN_ENTITY_NAME"), identityWarning.reasonCodes)
            assertEquals(
                listOf("ID_ONLY", "UNKNOWN_ENTITY_NAME"),
                identityWarning.toRecord()["reasonCodes"],
            )
            val replay = rootDir.walkTopDown().first { it.name == "decisions.jsonl" }.readLines()
            val summary = replay.first { it.contains("\"event\":\"root_decision_summary\"") }
            val selectedActionId = Regex("\\\"selectedActionId\\\":\\\"([^\\\"]+)\\\"")
                .find(summary)?.groupValues?.get(1)
            assertEquals(selectedActionId, explanation?.selectedAction)
            assertTrue(!explanation?.runnerUpAction.isNullOrBlank())
            assertTrue(explanation?.runnerUpAction != explanation?.selectedAction)
        } finally {
            if (oldRoot == null) System.clearProperty("hs.script.mcts-replay.dir")
            else System.setProperty("hs.script.mcts-replay.dir", oldRoot)
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun `root summary distinguishes identified generated and blocked own-hand cards and correlates selected dispatch outcome`() {
        val rootDir = Files.createTempDirectory("mcts-root-decision-").toFile()
        val oldRoot = System.getProperty("hs.script.mcts-replay.dir")
        System.setProperty("hs.script.mcts-replay.dir", rootDir.absolutePath)
        try {
            val war = testWar()
            var explanation: MctsDecisionExplanation? = null
            war.me.resources = 2
            war.me.turn = 4
            war.startTime = 987654L
            val playable = minion("TEST_PLAYABLE", "Known Test Minion", "playable", 1)
            val playableSecond = minion("TEST_PLAYABLE_2", "Second Test Minion", "playable-2", 1)
            val opaque = Card(TestCardAction()).apply {
                cardId = "TEST_OPAQUE"
                entityName = "Opaque Test Spell"
                entityId = "opaque"
                cost = 1
                cardType = CardTypeEnum.SPELL
            }
            val unaffordable = minion("TEST_COSTLY", "Costly Test Minion", "costly", 3)
            val uncertain = minion("", "UNKNOWN ENTITY", "uncertain", 1).apply { isUncertain = true }
            war.addCard(playable, war.me.handArea)
            war.addCard(playableSecond, war.me.handArea)
            war.addCard(opaque, war.me.handArea)
            war.addCard(unaffordable, war.me.handArea)
            war.addCard(uncertain, war.me.handArea)

            val arg = MCTSArg(
                endMillisTime = System.currentTimeMillis() + 2_500L,
                turnCount = 1,
                turnFactor = 0.5,
                countPerTurn = 100,
                scoreCalculator = Function { 0.0 },
                enableMultiThread = false,
                debugName = "telemetry-test",
                decisionModel = object : MctsDecisionModel {
                    override fun canCreateOpaqueAction(card: Card, war: War): Boolean = card.cardId == "TEST_OPAQUE"
                },
                experimentalSearch = true,
                experimentalActionBudgetMillis = 2_500L,
                selectionExplanationObserver = { explanation = it },
            )
            val result = MonteCarloTreeSearch().searchBestNode(war, arg)
            assertTrue(result.isNotEmpty())

            val replay = rootDir.walkTopDown().first { it.name == "decisions.jsonl" }.readLines()
            val summary = replay.first { it.contains("\"event\":\"root_decision_summary\"") }
            assertTrue(summary.contains("\"decisionId\":"))
            assertTrue(summary.contains("\"cardId\":\"TEST_PLAYABLE\""))
            assertTrue(summary.contains("\"recognition\":\"IDENTIFIED\""))
            assertTrue(summary.contains("\"route\":\"PARSED\""))
            assertTrue(summary.contains("\"route\":\"OPAQUE_FALLBACK\""))
            assertTrue(summary.contains("\"cardId\":\"TEST_COSTLY\""))
            assertTrue(summary.contains("\"reason\":\"insufficient-mana\""))
            assertTrue(summary.contains("\"recognition\":\"UNCERTAIN\""))
            assertTrue(summary.contains("\"candidateState\":\"SELECTED\""))
            assertTrue(summary.contains("LEGAL_SCORED_NOT_SELECTED"))
            assertTrue(summary.contains("\"liveOwnHand\":"))
            assertTrue(summary.contains("\"searchRootOwnHand\":"))
            assertTrue(summary.contains("search-root-copy-changed-card-uncertainty"))
            assertFalse(summary.contains("\"opponentHand\""))

            val decisionId = Regex("\\\"decisionId\\\":\\\"([^\\\"]+)\\\"")
                .find(summary)?.groupValues?.get(1)
            assertTrue(!decisionId.isNullOrBlank())
            val selected = replay.first { it.contains("\"event\":\"search_selected\"") }
            assertTrue(selected.contains("\"decisionId\":\"$decisionId\""))
            assertEquals(decisionId, explanation?.decisionId)
            assertEquals("VISITS_THEN_VALUE", explanation?.selectionMode)
            val selectedActionId = Regex("\\\"selectedActionId\\\":\\\"([^\\\"]+)\\\"")
                .find(summary)?.groupValues?.get(1)
            assertEquals(selectedActionId, explanation?.selectedAction)
            assertTrue(!explanation?.runnerUpAction.isNullOrBlank())
            assertTrue(explanation?.runnerUpReasonCode == "LOWER_VISITS_VALUE_COMPARATOR_RANK")
            val explanationRecord = replay.first { it.contains("\"event\":\"search_decision_explanation\"") }
            assertTrue(explanationRecord.contains("\"decisionId\":\"$decisionId\""))
            assertTrue(explanationRecord.contains("\"reasonSource\":\"MCTS_SELECTION_COMPARATOR\""))

            val action = result.first()
            val dispatch = MctsReplayTrace.actionOutcomeDetails(action, "DISPATCHED")
            val confirmed = MctsReplayTrace.actionOutcomeDetails(action, "CONFIRMED")
            val unconfirmed = MctsReplayTrace.actionOutcomeDetails(action, "UNCONFIRMED")
            assertEquals(dispatch["decisionId"], confirmed["decisionId"])
            assertEquals(dispatch["decisionId"], unconfirmed["decisionId"])
            assertEquals("DISPATCHED", dispatch["outcome"])
            assertEquals("CONFIRMED", confirmed["outcome"])
            assertEquals("UNCONFIRMED", unconfirmed["outcome"])
            assertEquals("MCTS_PATH", dispatch["selectionSource"])

            val liveFallback = PlayAction(Consumer {}, Consumer {}, minion(
                "TEST_LIVE_FALLBACK",
                "Live fallback minion",
                "live-fallback-entity",
                1,
            ))
            val fallbackOutcomes = listOf("DISPATCHED", "CALLBACK_RETURNED", "UNCONFIRMED", "CONFIRMED")
                .map { outcome ->
                    MctsReplayTrace.actionOutcomeDetails(emptyList(), liveFallback, outcome)
                }
            assertEquals(listOf("DISPATCHED", "CALLBACK_RETURNED", "UNCONFIRMED", "CONFIRMED"),
                fallbackOutcomes.map { it["outcome"] })
            assertTrue(fallbackOutcomes.all { it["decisionId"] == null })
            assertTrue(fallbackOutcomes.all { it["selectionSource"] == "LIVE_FALLBACK" })
            assertTrue(fallbackOutcomes.all { it["creatorCardId"] == "TEST_LIVE_FALLBACK" })
            assertTrue(fallbackOutcomes.all { it["creatorEntityId"] == "live-fallback-entity" })

            // A non-empty search path can still contain EndTurn when a fresh
            // live scan replaces it. Never attribute that fallback to the
            // unrelated search decision.
            val mismatchedFallback = MctsReplayTrace.actionOutcomeDetails(
                result,
                liveFallback,
                "DISPATCHED",
            )
            assertEquals(null, mismatchedFallback["decisionId"])
            assertEquals("LIVE_FALLBACK", mismatchedFallback["selectionSource"])

            MctsReplayTrace.record(
                war,
                "action_dispatched",
                "selected test action dispatch",
                dispatch + mapOf("stateBefore" to "ownHand=2"),
                rootDir,
            )
            MctsReplayTrace.record(
                war,
                "action_confirmed",
                "selected test action confirmed",
                confirmed + mapOf("stateBefore" to "ownHand=2", "stateAfter" to "ownHand=1"),
                rootDir,
            )
            MctsReplayTrace.record(
                war,
                "action_unconfirmed",
                "selected test action remains unconfirmed",
                unconfirmed + mapOf("stateBefore" to "ownHand=2", "stateAfter" to "ownHand=2"),
                rootDir,
            )
            val outcomes = rootDir.walkTopDown().first { it.name == "decisions.jsonl" }.readLines()
                .filter { it.contains("\"event\":\"action_dispatched\"") ||
                    it.contains("\"event\":\"action_confirmed\"") ||
                    it.contains("\"event\":\"action_unconfirmed\"") }
            assertEquals(3, outcomes.size)
            assertTrue(outcomes.all { it.contains("\"decisionId\":\"${dispatch["decisionId"]}\"") })
            assertTrue(outcomes.any { it.contains("\"stateAfter\":\"ownHand=1\"") })
            assertTrue(outcomes.any { it.contains("\"stateAfter\":\"ownHand=2\"") })
        } finally {
            if (oldRoot == null) System.clearProperty("hs.script.mcts-replay.dir")
            else System.setProperty("hs.script.mcts-replay.dir", oldRoot)
            rootDir.deleteRecursively()
        }
    }

    private fun testWar(): War {
        val war = War()
        val me = Player(playerId = "me", war = war)
        val rival = Player(playerId = "rival", war = war)
        war.me = me
        war.rival = rival
        war.player1 = me
        war.player2 = rival
        war.currentPlayer = me
        war.isMyTurn = true
        war.currentPhase = WarPhaseEnum.GAME_TURN
        val myHero = Card(TestCardAction()).apply {
            entityId = "my-hero"
            cardId = "HERO_TEST"
            cardType = CardTypeEnum.HERO
            health = 30
        }
        val rivalHero = Card(TestCardAction()).apply {
            entityId = "rival-hero"
            cardId = "RIVAL_HERO_TEST"
            cardType = CardTypeEnum.HERO
            health = 30
        }
        war.addCard(myHero, me.playArea)
        war.addCard(rivalHero, rival.playArea)
        return war
    }

    private fun minion(cardId: String, name: String, entityId: String, cost: Int) =
        Card(TestCardAction()).apply {
            this.cardId = cardId
            entityName = name
            this.entityId = entityId
            this.cost = cost
            cardType = CardTypeEnum.MINION
            health = 2
        }

    private class GeneratedPlayAction : CardAction(createDefaultAction = false, common = false) {
        override fun getCardId(): Array<String> = emptyArray()
        override fun generatePlayActions(war: War, player: Player): List<PlayAction> =
            belongCard?.let { listOf(PlayAction({}, {}, it)) }.orEmpty()
        override fun createNewInstance(): CardAction = this
        override fun execPower(): Boolean = true
        override fun execPower(card: Card): Boolean = true
        override fun execPower(index: Int): Boolean = true
        override fun execAttack(card: Card): Boolean = true
        override fun execAttackHero(): Boolean = true
        override fun execPointTo(card: Card, click: Boolean): Boolean = true
        override fun execPointTo(index: Int, click: Boolean): Boolean = true
        override fun execLClick(): Boolean = true
        override fun execLaunch(): Boolean = true
        override fun execTrade(): Boolean = true
        override fun execChooseOne(index: Int): Boolean = true
        override fun execForge(): Boolean = true
    }
}
