package club.xiaojiawei.hsscriptcardsdk.mcts

import club.xiaojiawei.hsscriptcardsdk.CardAction
import club.xiaojiawei.hsscriptcardsdk.bean.Card
import club.xiaojiawei.hsscriptcardsdk.bean.InitAction
import club.xiaojiawei.hsscriptcardsdk.bean.MCTSArg
import club.xiaojiawei.hsscriptcardsdk.bean.PlayAction
import club.xiaojiawei.hsscriptcardsdk.bean.Player
import club.xiaojiawei.hsscriptcardsdk.bean.War
import club.xiaojiawei.hsscriptcardsdk.enums.CardTypeEnum
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MctsCardDiagnosticsTest {

    @Test
    fun `known id with invalid entity snapshot is fail closed even when name is catalogued`() {
        val card = card("TOY_370", CardTypeEnum.INVALID, "UNKNOWN ENTITY [cardType=INVALID]")

        val status = MctsCardDiagnostics.snapshotStatus(card)

        assertEquals(MctsCardSnapshotStatus.INVALID_CARD_TYPE, status)
        assertTrue(MctsCardDiagnostics.isFatalSnapshot(status))
        assertEquals(
            "FAIL_CLOSED_INVALID_SNAPSHOT",
            MctsCardDiagnostics.actionRoute(status, false, true, 1, false, true),
        )
        assertEquals("SKIP_UNRECOGNIZED", MctsCardDiagnostics.safeAction("FAIL_CLOSED_INVALID_SNAPSHOT"))
        assertEquals("三芯诡烛", MctsCardDiagnostics.displayName(card))
    }

    @Test
    fun `unknown display name is nonfatal when id and type are valid`() {
        val card = card("TTN_095", CardTypeEnum.MINION, "UNKNOWN ENTITY [cardType=INVALID]")

        assertEquals(MctsCardSnapshotStatus.UNKNOWN_ENTITY_NAME, MctsCardDiagnostics.snapshotStatus(card))
        assertFalse(MctsCardDiagnostics.isFatalSnapshot(MctsCardDiagnostics.snapshotStatus(card)))
        assertEquals("流水档案管理员", MctsCardDiagnostics.displayName(card))
    }

    @Test
    fun `uncertain non-battlecry minion and weapon may use brave opaque fallback`() {
        val minion = card("NEW_MINION", CardTypeEnum.MINION, "UNKNOWN ENTITY [cardType=MINION]").apply {
            entityId = "entity-minion"
            cost = 2
            atc = 2
            health = 3
            isUncertain = true
        }
        val weapon = card("NEW_WEAPON", CardTypeEnum.WEAPON, "UNKNOWN ENTITY [cardType=WEAPON]").apply {
            entityId = "entity-weapon"
            cost = 2
            isUncertain = true
        }

        assertTrue(MctsCardDiagnostics.braveOpaqueFallbackAllowed(minion))
        assertTrue(MctsCardDiagnostics.braveOpaqueFallbackAllowed(weapon))

        minion.isBattlecry = true
        assertTrue(MctsCardDiagnostics.braveOpaqueFallbackAllowed(minion))
        assertEquals(null, MctsCardDiagnostics.opaqueFallbackBlockReason(minion))
    }

    @Test
    fun `unknown minion with missing or zero stats remains fail closed`() {
        val missing = card("UNKNOWN_MISSING_STATS", CardTypeEnum.MINION, "UNKNOWN ENTITY [cardType=MINION]").apply {
            entityId = "entity-missing-stats"
            cost = 3
            isUncertain = true
        }
        val zeroAttack = missing.clone() as Card
        zeroAttack.entityId = "entity-zero-attack"
        zeroAttack.atc = 0
        zeroAttack.health = 3
        val zeroHealth = missing.clone() as Card
        zeroHealth.entityId = "entity-zero-health"
        zeroHealth.atc = 2
        zeroHealth.health = 0

        assertFalse(MctsCardDiagnostics.hasUsableUnknownMinionStats(missing))
        assertFalse(MctsCardDiagnostics.hasUsableUnknownMinionStats(zeroAttack))
        assertFalse(MctsCardDiagnostics.hasUsableUnknownMinionStats(zeroHealth))
        assertEquals("missing-or-invalid-minion-stats", MctsCardDiagnostics.opaqueFallbackBlockReason(missing))
        assertFalse(MctsCardDiagnostics.braveOpaqueFallbackAllowed(missing))
    }

    @Test
    fun `metadata-absent low-cost unknown minion gets bounded brave fallback`() {
        val card = card("NEW_CARD_WITHOUT_DB_ROW", CardTypeEnum.MINION, "UNKNOWN ENTITY [cardType=MINION]").apply {
            entityId = "entity-new-card"
            cost = 2
            atc = 0
            health = 0
            isUncertain = true
        }

        assertTrue(MctsCardDiagnostics.metadataAbsentMinionFallbackAllowed(card))
        assertTrue(MctsCardDiagnostics.braveOpaqueFallbackAllowed(card))
        assertEquals(
            "metadata-absent-cost-bounded-fallback",
            MctsCardDiagnostics.opaqueFallbackBlockReason(card),
        )
    }

    @Test
    fun `uncertain discover battlecry and trade spell remain late generic candidates`() {
        val discover = card("NEW_DISCOVER", CardTypeEnum.SPELL, "UNKNOWN ENTITY [cardType=SPELL]").apply {
            entityId = "entity-discover"
            cost = 2
            isUncertain = true
            isDiscover = true
        }
        val battlecry = card("NEW_BATTLECRY", CardTypeEnum.SPELL, "UNKNOWN ENTITY [cardType=SPELL]").apply {
            entityId = "entity-battlecry"
            cost = 2
            isUncertain = true
            isBattlecry = true
        }

        assertFalse(MctsCardDiagnostics.braveOpaqueFallbackAllowed(discover))
        assertFalse(MctsCardDiagnostics.braveOpaqueFallbackAllowed(battlecry))
        assertEquals("unsafe-target-or-choice", MctsCardDiagnostics.opaqueFallbackBlockReason(discover))
        assertEquals("unknown-effect-metadata", MctsCardDiagnostics.opaqueFallbackBlockReason(battlecry))
    }

    @Test
    fun `unknown spell without explicit metadata remains fail closed`() {
        val spell = card("UNKNOWN_SPELL", CardTypeEnum.SPELL, "UNKNOWN ENTITY [cardType=SPELL]").apply {
            entityId = "entity-unknown-spell"
            cost = 1
            isUncertain = true
        }

        assertFalse(MctsCardDiagnostics.braveOpaqueFallbackAllowed(spell))
        assertEquals("unknown-effect-metadata", MctsCardDiagnostics.opaqueFallbackBlockReason(spell))
    }

    @Test
    fun `common opaque fallback is last priority while modeled action keeps normal prior`() {
        val unknown = card("UNKNOWN_OPAQUE", CardTypeEnum.MINION, "UNKNOWN ENTITY [cardType=MINION]").apply {
            entityId = "entity-opaque"
            cost = 1
            atc = 2
            health = 2
            isUncertain = true
        }
        val opaque = PlayAction({}, {}, unknown, recalculate = true)
        val modeled = PlayAction({}, {}, card("MODELED", CardTypeEnum.MINION, "modeled"))

        assertEquals(MctsCardDiagnostics.GENERIC_OPAQUE_FALLBACK_PRIOR, MctsCardDiagnostics.genericOpaqueFallbackPrior(opaque))
        assertEquals(0.0, MctsCardDiagnostics.genericOpaqueFallbackPrior(modeled))
    }

    @Test
    fun `battlecry minion may use body fallback while targeted spell fails closed`() {
        val battlecry = card("UNKNOWN_BATTLECRY", CardTypeEnum.MINION, "UNKNOWN ENTITY [cardType=MINION]").apply {
            entityId = "entity-battlecry-minion"
            cost = 2
            atc = 3
            health = 2
            isBattlecry = true
            isUncertain = true
        }
        val targeted = card("UNKNOWN_TARGETED", CardTypeEnum.SPELL, "对一个敌方随从造成伤害").apply {
            entityId = "entity-targeted-spell"
            cost = 2
            isUncertain = true
        }

        assertTrue(MctsCardDiagnostics.braveOpaqueFallbackAllowed(battlecry))
        assertEquals(null, MctsCardDiagnostics.opaqueFallbackBlockReason(battlecry))
        assertFalse(MctsCardDiagnostics.braveOpaqueFallbackAllowed(targeted))
        assertEquals("unsafe-target-or-choice", MctsCardDiagnostics.opaqueFallbackBlockReason(targeted))
        assertEquals(MctsCardDiagnostics.GENERIC_OPAQUE_FALLBACK_PRIOR, MctsCardDiagnostics.genericOpaqueFallbackPrior(PlayAction({}, {}, battlecry, recalculate = true)))
        assertEquals(0.0, MctsCardDiagnostics.genericOpaqueFallbackPrior(PlayAction({}, {}, targeted, recalculate = true)))
    }

    @Test
    fun `engine legal unknown spell action bypasses missing parser metadata`() {
        val war = testWar().apply { me.resources = 2 }
        val spell = Card(EngineLegalAction()).apply {
            entityId = "entity-engine-spell"
            cardId = "GDB_303"
            entityName = "UNKNOWN ENTITY [cardType=SPELL]"
            cardType = CardTypeEnum.SPELL
            cost = 2
            damage = 4
            isUncertain = true
            action.belongCard = this
        }
        war.addCard(spell, war.me.handArea)
        assertEquals(1, spell.action.generatePlayActions(war, war.me).size)

        val node = rootNode(war)

        assertTrue(
            node.actions.any { it.creator?.entityId == spell.entityId },
            node.actions.map { it.creator?.entityId ?: it::class.simpleName }.toString(),
        )
    }

    @Test
    fun `known targeted spell needs engine legal target action`() {
        val war = testWar().apply { me.resources = 1 }
        val targeted = Card(EngineLegalAction()).apply {
            entityId = "entity-targeted-spell"
            cardId = "CS2_029"
            entityName = "UNKNOWN ENTITY [cardType=SPELL]"
            cardType = CardTypeEnum.SPELL
            cost = 1
            isUncertain = true
            action.belongCard = this
        }
        war.addCard(targeted, war.me.handArea)
        assertTrue(rootNode(war).actions.any { it.creator?.entityId == targeted.entityId })

        val noLegalTarget = rootNode(war, object : MctsDecisionModel {
            override fun isActionLegal(action: club.xiaojiawei.hsscriptcardsdk.bean.Action, war: War): Boolean = false
        })
        assertFalse(noLegalTarget.actions.any { it.creator?.entityId == targeted.entityId })
    }

    @Test
    fun `engine generated action model rejection is recorded while accepted action remains available`() {
        val war = testWar().apply { me.resources = 2 }
        val rejected = Card(EngineLegalAction()).apply {
            entityId = "entity-engine-rejected"
            cardId = "ENGINE_REJECTED_ACTION"
            entityName = "Engine rejected action"
            cardType = CardTypeEnum.SPELL
            cost = 1
            action.belongCard = this
        }
        val accepted = Card(EngineLegalAction()).apply {
            entityId = "entity-engine-accepted"
            cardId = "ENGINE_ACCEPTED_ACTION"
            entityName = "Engine accepted action"
            cardType = CardTypeEnum.SPELL
            cost = 1
            action.belongCard = this
        }
        war.addCard(rejected, war.me.handArea)
        war.addCard(accepted, war.me.handArea)

        val node = rootNode(war, object : MctsDecisionModel {
            override fun isActionLegal(
                action: club.xiaojiawei.hsscriptcardsdk.bean.Action,
                war: War,
            ): Boolean = action.creator?.cardId != rejected.cardId

            override fun actionFilterReason(
                action: club.xiaojiawei.hsscriptcardsdk.bean.Action,
                war: War,
            ): String? = if (action.creator?.cardId == rejected.cardId) "test-model-veto" else null
        })

        assertTrue(node.actions.any { it.creator?.entityId == accepted.entityId })
        assertFalse(node.actions.any { it.creator?.entityId == rejected.entityId })
        val rejection = node.rootActionScan.single {
            it["kind"] == "ACTION_FILTER" && it["source"] == "engine-generated-play-action"
        }
        assertEquals("FILTERED", rejection["outcome"])
        assertTrue(rejection["timingLegal"] == true)
        assertEquals(false, rejection["modelLegal"])
        assertEquals("test-model-veto", rejection["actionFilterReason"])
        assertEquals("test-model-veto", rejection["modelReason"])
        assertEquals("ENGINE_REJECTED_ACTION", rejection["creatorCardId"])
        assertEquals("entity-engine-rejected", rejection["creatorEntityId"])
    }

    @Test
    fun `engine legal targeted battlecry action is retained but illegal target is blocked`() {
        val war = testWar().apply { me.resources = 2 }
        val minion = Card(EngineLegalAction()).apply {
            entityId = "entity-engine-battlecry"
            cardId = "UNKNOWN_BATTLECRY_MINION"
            entityName = "UNKNOWN ENTITY [cardType=MINION]"
            cardType = CardTypeEnum.MINION
            cost = 2
            isBattlecry = true
            isUncertain = true
            action.belongCard = this
        }
        war.addCard(minion, war.me.handArea)
        assertTrue(rootNode(war).actions.any { it.creator?.entityId == minion.entityId })

        val blocked = rootNode(war, object : MctsDecisionModel {
            override fun isActionLegal(action: club.xiaojiawei.hsscriptcardsdk.bean.Action, war: War): Boolean =
                action.creator?.entityId != minion.entityId
        })
        assertFalse(blocked.actions.any { it.creator?.entityId == minion.entityId })
    }

    @Test
    fun `common parser placeholders for observed elemental minions use database-backed late fallback`() {
        listOf(
            "GDB_303" to 3, // 爆炎流星
            "TTN_095" to 2, // 流水档案管理员
            "DEEP_034" to 2, // 页岩蛛
            "DMF_100" to 2, // 甜点飓风
        ).forEach { (cardId, cost) ->
            val war = testWar().apply { me.resources = cost }
            val placeholder = card(
                cardId,
                CardTypeEnum.MINION,
                "UNKNOWN ENTITY [cardType=MINION]",
            ).apply {
                entityId = "entity-$cardId"
                this.cost = cost
                // Reproduce the Power.log placeholder: the card identity is
                // known, but the live entity snapshot carried no stats.
                atc = 0
                health = 0
                isUncertain = true
            }
            war.addCard(placeholder, war.me.handArea)

            assertTrue(MctsCardDiagnostics.hasUsableUnknownMinionStats(placeholder), cardId)
            assertTrue(MctsCardDiagnostics.braveOpaqueFallbackAllowed(placeholder), cardId)
            assertTrue(rootNode(war).actions.any { it.creator?.entityId == placeholder.entityId }, cardId)
        }
    }

    @Test
    fun `database-known parser-unresolved common minion remains eligible when uncertainty flag is false`() {
        val war = testWar().apply { me.resources = 3 }
        val placeholder = card(
            "GDB_303",
            CardTypeEnum.MINION,
            "UNKNOWN ENTITY [cardType=INVALID]",
        ).apply {
            entityId = "entity-gdb-303-live"
            cost = 3
            atc = 3
            health = 4
            isUncertain = false
        }
        war.addCard(placeholder, war.me.handArea)

        assertTrue(placeholder.action.common)
        assertTrue(MctsCardDiagnostics.braveOpaqueFallbackAllowed(placeholder))
        assertTrue(rootNode(war).actions.any { it.creator?.entityId == placeholder.entityId })
    }

    @Test
    fun `only affordable parser-unresolved card is selected instead of ending the turn`() {
        val war = testWar().apply { me.resources = 3 }
        val placeholder = card(
            "GDB_303",
            CardTypeEnum.MINION,
            "UNKNOWN ENTITY [cardType=INVALID]",
        ).apply {
            entityId = "entity-gdb-303-only-action"
            cost = 3
            atc = 3
            health = 4
            isBattlecry = true
            isUncertain = false
        }
        war.addCard(placeholder, war.me.handArea)

        val arg = MCTSArg(
            endMillisTime = System.currentTimeMillis() + 500L,
            turnCount = 1,
            turnFactor = 0.5,
            countPerTurn = 2,
            scoreCalculator = { 0.0 },
            enableMultiThread = false,
            decisionModel = object : MctsDecisionModel {},
            experimentalSearch = true,
            experimentalActionBudgetMillis = 100L,
        )
        val root = rootNode(war, arg.decisionModel!!)
        assertTrue(root.actions.none { it === club.xiaojiawei.hsscriptcardsdk.bean.TurnOverAction })
        assertTrue(root.actions.any { it.creator?.entityId == placeholder.entityId && it.recalculate })

        val selected = MonteCarloTreeSearch(maxDepth = 3).searchBestNode(war, arg)
        assertTrue(selected.isNotEmpty())
        assertEquals(placeholder.entityId, selected.first().applyAction.creator?.entityId)
    }

    @Test
    fun `known no-choice spell may use brave opaque fallback`() {
        // AT_016 is present in hs_cards.db and has no directed target.  The
        // policy should allow a brave click only when this positive metadata
        // evidence exists; an unknown ID is covered by the corner-case test.
        val spell = card("AT_016", CardTypeEnum.SPELL, "UNKNOWN ENTITY [cardType=SPELL]").apply {
            entityId = "entity-spell"
            cost = 2
            isUncertain = true
        }

        assertTrue(MctsCardDiagnostics.braveOpaqueFallbackAllowed(spell))
        assertEquals(
            "OPAQUE_FALLBACK",
            MctsCardDiagnostics.actionRoute(
                MctsCardSnapshotStatus.UNKNOWN_ENTITY_NAME,
                requiresDescriptionAction = true,
                actionIsCommon = true,
                parsedActionCount = 0,
                opaqueFallbackAllowed = true,
                decisionModelInstalled = false,
            ),
        )
    }

    @Test
    fun `parser-sensitive common action cannot enter model without explicit opaque permission`() {
        val status = MctsCardSnapshotStatus.VALID

        assertEquals(
            "FAIL_CLOSED_PARSER_UNAVAILABLE",
            MctsCardDiagnostics.actionRoute(status, true, true, 1, false, true),
        )
        assertEquals(
            "OPAQUE_FALLBACK",
            MctsCardDiagnostics.actionRoute(status, true, true, 1, true, true),
        )
        assertEquals(
            "COMMON_GENERIC",
            MctsCardDiagnostics.actionRoute(status, false, true, 1, false, true),
        )
    }

    @Test
    fun `live scan preserves root route and cannot resurrect fail closed parser action`() {
        assertFalse(MctsCardDiagnostics.isLiveActionableRoute("FAIL_CLOSED_PARSER_UNAVAILABLE", true))
        assertFalse(MctsCardDiagnostics.isLiveActionableRoute("FAIL_CLOSED_INVALID_SNAPSHOT", true))
        assertFalse(MctsCardDiagnostics.isLiveActionableRoute("PARSED", false))
        assertTrue(MctsCardDiagnostics.isLiveActionableRoute("PARSED", true))
        assertTrue(MctsCardDiagnostics.isLiveActionableRoute("OPAQUE_FALLBACK", false))
    }

    @Test
    fun `planner skips invalid entity instead of treating it as generic minion`() {
        val war = testWar()
        war.me.resources = 2
        val invalid = card("TOY_370", CardTypeEnum.INVALID, "UNKNOWN ENTITY [cardType=INVALID]")
        invalid.cost = 2
        war.addCard(invalid, war.me.handArea)

        val model = object : MctsDecisionModel {}
        val node = MonteCarloTreeNode(
            war,
            InitAction,
            MCTSArg(
                endMillisTime = Long.MAX_VALUE,
                turnCount = 1,
                turnFactor = 0.5,
                countPerTurn = 1,
                scoreCalculator = { 0.0 },
                enableMultiThread = false,
                decisionModel = model,
                experimentalSearch = true,
            ),
        )

        assertTrue(node.actions.none { it.creator?.cardId == "TOY_370" })
        assertTrue(node.actions.any { it === club.xiaojiawei.hsscriptcardsdk.bean.TurnOverAction })
    }

    @Test
    fun `planner includes uncertain minion as brave generic action`() {
        val war = testWar()
        war.me.resources = 2
        val unknown = card("NEW_MINION", CardTypeEnum.MINION, "UNKNOWN ENTITY [cardType=MINION]").apply {
            entityId = "entity-minion"
            cost = 2
            atc = 2
            health = 3
            isUncertain = true
        }
        war.addCard(unknown, war.me.handArea)

        val node = MonteCarloTreeNode(
            war,
            InitAction,
            MCTSArg(
                endMillisTime = Long.MAX_VALUE,
                turnCount = 1,
                turnFactor = 0.5,
                countPerTurn = 1,
                scoreCalculator = { 0.0 },
                enableMultiThread = false,
                decisionModel = object : MctsDecisionModel {},
                experimentalSearch = true,
            ),
        )

        assertTrue(node.actions.any { it.creator?.cardId == "NEW_MINION" })
    }

    @Test
    fun `planner excludes unknown minion when unaffordable or board is full`() {
        val unaffordableWar = testWar().apply { me.resources = 1 }
        val expensive = card("EXPENSIVE_UNKNOWN_MINION", CardTypeEnum.MINION, "UNKNOWN ENTITY [cardType=MINION]").apply {
            entityId = "entity-expensive"
            cost = 2
            atc = 2
            health = 3
            isUncertain = true
        }
        unaffordableWar.addCard(expensive, unaffordableWar.me.handArea)
        assertTrue(rootNode(unaffordableWar).actions.none { it.creator?.cardId == expensive.cardId })

        val fullWar = testWar().apply { me.resources = 2 }
        repeat(fullWar.me.playArea.maxSize) { index ->
            fullWar.addCard(card("BOARD_$index", CardTypeEnum.MINION, "board-$index").apply {
                entityId = "board-entity-$index"
                atc = 1
                health = 1
            }, fullWar.me.playArea)
        }
        val blocked = card("FULL_BOARD_UNKNOWN_MINION", CardTypeEnum.MINION, "UNKNOWN ENTITY [cardType=MINION]").apply {
            entityId = "entity-full-board"
            cost = 1
            atc = 2
            health = 2
            isUncertain = true
        }
        fullWar.addCard(blocked, fullWar.me.handArea)
        assertTrue(rootNode(fullWar).actions.none { it.creator?.cardId == blocked.cardId })
    }

    private fun rootNode(
        war: War,
        model: MctsDecisionModel = object : MctsDecisionModel {},
    ): MonteCarloTreeNode = MonteCarloTreeNode(
        war,
        InitAction,
        MCTSArg(
            endMillisTime = Long.MAX_VALUE,
            turnCount = 1,
            turnFactor = 0.5,
            countPerTurn = 1,
            scoreCalculator = { 0.0 },
            enableMultiThread = false,
            decisionModel = model,
            experimentalSearch = true,
        ),
    )

    private class EngineLegalAction : CardAction(createDefaultAction = false, common = false) {
        override fun getCardId(): Array<String> = emptyArray()

        override fun generatePlayActions(war: War, player: Player): List<PlayAction> = listOf(
            PlayAction(
                { },
                { newWar ->
                    newWar.me.usedResources += belongCard?.cost ?: 0
                    belongCard?.entityId?.let(newWar.me.handArea::removeByEntityId)
                },
                belongCard,
            ),
        )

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

    private fun card(id: String, type: CardTypeEnum, name: String): Card =
        Card(object : CardAction(createDefaultAction = false, common = true) {
            override fun getCardId(): Array<String> = arrayOf(id)
            override fun execPower(): Boolean = true
            override fun execPower(card: Card): Boolean = true
            override fun execPower(index: Int): Boolean = true
            override fun execAttack(card: Card): Boolean = true
            override fun execAttackHero(): Boolean = true
            override fun execPointTo(card: Card, click: Boolean): Boolean = true
            override fun execPointTo(index: Int, click: Boolean): Boolean = true
            override fun createNewInstance(): CardAction = this
            override fun execLClick(): Boolean = true
            override fun execLaunch(): Boolean = true
            override fun execTrade(): Boolean = true
            override fun execChooseOne(index: Int): Boolean = true
            override fun execForge(): Boolean = true
        }).apply {
            cardId = id
            cardType = type
            entityName = name
        }

    private fun testWar(): War {
        val war = War()
        val me = Player(playerId = "me", gameId = "game", war = war)
        val rival = Player(playerId = "rival", gameId = "rival", war = war)
        war.me = me
        war.rival = rival
        war.player1 = me
        war.player2 = rival
        war.currentPlayer = me
        war.isMyTurn = true
        return war
    }
}
