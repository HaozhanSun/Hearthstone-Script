package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import javafx.scene.control.Button
import javafx.scene.control.CheckBox
import javafx.scene.control.Label
import javafx.scene.control.TextField
import javafx.scene.layout.VBox
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BetaControlRemainingTest {
    private val identity = BetaControlRuntimeIdentity("beta", "v", "t", "a", "d", "h")
    private val strategy = BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID

    private fun state(
        working: Boolean = false,
        gameAlive: Boolean = false,
    ) = BetaControlSafeState(
        "state", true, working, gameAlive, false, false, false, false, false,
        "CASUAL", strategy, "Pirate", 2, false, "DISABLED", false, "",
    )

    private fun request(
        operation: String,
        token: String = "state",
        configure: BetaControlRequest.() -> BetaControlRequest = { this },
    ): BetaControlRequest = BetaControlRequest(
        "req-r", identity, 44, 10_000, operation, token, "", "", null,
        null, null, "", null, "", "", "",
    ).configure()

    private fun evaluate(
        request: BetaControlRequest,
        working: Boolean = false,
        gameAlive: Boolean = false,
    ): String? = BetaControlCommandPolicy.evaluate(
        request,
        state(working, gameAlive),
        setOf(strategy),
        mapOf(strategy to setOf(RunModeEnum.CASUAL, RunModeEnum.WILD)),
    )

    @Test
    fun `download and launch are confirm fenced, check stays check only`() {
        assertEquals(
            "download-update-confirm-required",
            evaluate(request(BetaControlOperation.DOWNLOAD_UPDATE)),
        )
        assertNull(
            evaluate(request(BetaControlOperation.DOWNLOAD_UPDATE) {
                copy(confirm = true)
            }),
        )
        assertEquals(
            "working",
            evaluate(
                request(BetaControlOperation.DOWNLOAD_UPDATE) { copy(confirm = true) },
                working = true,
            ),
        )
        // CheckUpdate / UpdateStatus never need confirm and never download.
        assertNull(evaluate(request(BetaControlOperation.CHECK_UPDATE), working = true))
        assertNull(
            evaluate(
                request(BetaControlOperation.UPDATE_STATUS, token = ""),
                working = true,
            ),
        )
        for (op in listOf(
            BetaControlOperation.LAUNCH_GAME,
            BetaControlOperation.LAUNCH_PLATFORM,
            BetaControlOperation.INJECT_GAME,
        )) {
            assertEquals("launch-confirm-required", evaluate(request(op)), op)
            // Game already alive is allowed for launch/inject (UI chain),
            // working is not.
            assertNull(
                evaluate(request(op) { copy(confirm = true) }, gameAlive = true),
                op,
            )
            assertEquals(
                "working",
                evaluate(request(op) { copy(confirm = true) }, working = true),
                op,
            )
        }
    }

    @Test
    fun `reset and restore stats require confirm and a valid backup`() {
        assertEquals(
            "reset-stats-confirm-required",
            evaluate(request(BetaControlOperation.RESET_STATS)),
        )
        assertNull(
            evaluate(request(BetaControlOperation.RESET_STATS) { copy(confirm = true) }),
        )
        assertEquals(
            "restore-stats-confirm-required",
            evaluate(request(BetaControlOperation.RESTORE_STATS)),
        )
        assertEquals(
            "stats-backup-required",
            evaluate(request(BetaControlOperation.RESTORE_STATS) { copy(confirm = true) }),
        )
        val snapshot = BetaControlStatsBackup.Snapshot(
            warCount = 10, winCount = 6, playedCount = 8, playedWinCount = 5,
            winStreak = 2, hangingTime = 90, hangingEXP = 400,
            dailyDate = "2026-12-18", dailyTotalGames = 10, dailyRealGames = 8,
            dailyWins = 5, dailyPlayDurationMinutes = 90,
            dailyPlayDurationSeconds = 5400, dailyExperience = 400,
            dailyTimedExperience = 380, dailyRecordIds = listOf(1, 2, 3),
            dailyResetAt = "",
        )
        assertNull(BetaControlStatsBackup.validate(snapshot))
        assertEquals(
            "stats-backup-inconsistent",
            BetaControlStatsBackup.validate(snapshot.copy(winCount = 11)),
        )
        assertEquals(
            "stats-backup-date-invalid",
            BetaControlStatsBackup.validate(snapshot.copy(dailyDate = "18/12/2026")),
        )
        // Backup JSON round-trips through the restore parser.
        val json = """{"warCount":10,"winCount":6,"playedCount":8,"playedWinCount":5,""" +
            """"winStreak":2,"hangingTime":90,"hangingEXP":400,"dailyDate":"2026-12-18",""" +
            """"dailyTotalGames":10,"dailyRealGames":8,"dailyWins":5,""" +
            """"dailyPlayDurationMinutes":90,"dailyPlayDurationSeconds":5400,""" +
            """"dailyExperience":400,"dailyTimedExperience":380,""" +
            """"dailyRecordIds":[1,2,3],"dailyResetAt":""}"""
        val parsed = BetaControlRemainingOps.parseBackup(
            Base64.getEncoder().encodeToString(json.toByteArray()),
        )
        assertEquals(snapshot, parsed)
        assertNull(BetaControlRemainingOps.parseBackup("not-base64!!"))
        // Snapshot read is safe-UI (no token, even while working).
        assertNull(
            evaluate(
                request(BetaControlOperation.STATS_SNAPSHOT, token = ""),
                working = true,
            ),
        )
    }

    @Test
    fun `card group crud validation and confirm fences`() {
        assertTrue(BetaControlCardGroups.validGroupName("cli-temp-group"))
        assertFalse(BetaControlCardGroups.validGroupName("../escape"))
        assertFalse(BetaControlCardGroups.validGroupName("a/b"))
        assertFalse(BetaControlCardGroups.validGroupName(""))
        assertFalse(BetaControlCardGroups.validGroupName("x".repeat(65)))

        val card = BetaControlCardGroups.CardEntry(cardId = "CS2_231", dbfId = 123)
        assertNull(BetaControlCardGroups.validateCards(listOf(card)))
        assertEquals(
            "card-group-card-duplicate",
            BetaControlCardGroups.validateCards(listOf(card, card)),
        )
        assertEquals(
            "card-group-action-invalid",
            BetaControlCardGroups.validateCards(
                listOf(card.copy(playActions = listOf("FLY"))),
            ),
        )
        assertEquals(
            "card-group-weight-out-of-range",
            BetaControlCardGroups.validateCards(listOf(card.copy(weight = 101.0))),
        )

        assertNull(
            evaluate(request(BetaControlOperation.CARD_GROUP_CREATE) {
                copy(groupName = "cli-temp-group")
            }),
        )
        assertEquals(
            "card-group-name-invalid",
            evaluate(request(BetaControlOperation.CARD_GROUP_CREATE) {
                copy(groupName = "../escape")
            }),
        )
        assertEquals(
            "card-group-delete-confirm-required",
            evaluate(request(BetaControlOperation.CARD_GROUP_DELETE) {
                copy(groupName = "cli-temp-group")
            }),
        )
        assertEquals(
            "card-group-import-confirm-required",
            evaluate(request(BetaControlOperation.CARD_GROUP_IMPORT) {
                copy(groupName = "cli-temp-group")
            }),
        )
        assertNull(
            evaluate(request(BetaControlOperation.CARD_GROUP_IMPORT) {
                copy(groupName = "cli-temp-group", confirm = true, overwrite = true)
            }),
        )
        // List/get/export are safe reads.
        assertNull(
            evaluate(
                request(BetaControlOperation.CARD_GROUP_LIST, token = ""),
                working = true,
            ),
        )
        assertNull(
            evaluate(
                request(BetaControlOperation.CARD_GROUP_EXPORT, token = "") {
                    copy(groupName = "cli-temp-group")
                },
                working = true,
            ),
        )
        // Cards JSON parses into validated entries.
        val parsed = BetaControlRemainingOps.parseCards(
            """[{"cardId":"CS2_231","dbfId":123,"weight":1.5}]""",
        )
        assertEquals(1, parsed?.size)
        assertEquals("CS2_231", parsed?.single()?.cardId)
        assertNull(BetaControlRemainingOps.parseCards("{not json"))
    }

    @Test
    fun `plugin controls enumerate classify and invoke safely`() {
        // Pure classification always runs.
        assertEquals("toggle", BetaControlPluginControls.invokeKindForType("CheckBox"))
        assertEquals("button-confirm", BetaControlPluginControls.invokeKindForType("Button"))
        assertEquals("list-only", BetaControlPluginControls.invokeKindForType("TextField"))
        // Live JavaFX controls need the toolkit; start it when a display
        // is available (laptop), skip the live part when headless.
        val toolkitReady = runCatching {
            val latch = java.util.concurrent.CountDownLatch(1)
            javafx.application.Platform.startup { latch.countDown() }
            latch.await(10, java.util.concurrent.TimeUnit.SECONDS)
        }.getOrDefault(false)
        if (!toolkitReady) return
        val check = CheckBox("enable thing").apply { isSelected = true }
        val button = Button("do thing")
        val field = TextField("secret-ish content")
        val pane = VBox(Label("title"), check, button, field)
        val enumerated = BetaControlPluginControls.enumerate(pane)
        assertEquals(5, enumerated.size)
        val byType = enumerated.associate { it.second.type to it.second }
        assertEquals("toggle", byType.getValue("CheckBox").invokeKind)
        assertEquals(true, byType.getValue("CheckBox").selected)
        assertEquals("button-confirm", byType.getValue("Button").invokeKind)
        assertEquals("list-only", byType.getValue("TextField").invokeKind)
        // Text field contents are never surfaced.
        assertEquals("", byType.getValue("TextField").text)

        // Toggle invoke reports the previous state for restore.
        val previous = BetaControlPluginControls.invoke(check, false)
        assertEquals(true, previous)
        assertFalse(check.isSelected)
        BetaControlPluginControls.invoke(check, previous)
        assertTrue(check.isSelected)

        // Policy fences.
        assertEquals(
            "plugin-control-confirm-required",
            evaluate(request(BetaControlOperation.PLUGIN_CONTROL_INVOKE) {
                copy(pluginId = "p1", controlIndex = 1)
            }),
        )
        assertNull(
            evaluate(request(BetaControlOperation.PLUGIN_CONTROL_INVOKE) {
                copy(pluginId = "p1", controlIndex = 1, confirm = true)
            }),
        )
        assertEquals(
            "plugin-set-enabled-confirm-required",
            evaluate(request(BetaControlOperation.PLUGIN_SET_ENABLED) {
                copy(pluginId = "p1", enabled = false)
            }),
        )
        assertNull(
            evaluate(
                request(BetaControlOperation.PLUGIN_LIST, token = ""),
                working = true,
            ),
        )
        assertEquals(
            "plugin-id-required",
            evaluate(request(BetaControlOperation.PLUGIN_CONTROL_LIST, token = "")),
        )
    }

    @Test
    fun `generic params round trip new fields`() {
        val original = request(BetaControlOperation.CARD_GROUP_IMPORT) {
            copy(
                confirm = true,
                groupName = "cli-temp-group",
                overwrite = true,
                cardsJson = """[{"cardId":"CS2_231"}]""",
                pluginId = "p1",
                controlIndex = 2,
                controlValue = false,
            )
        }
        val parsed = BetaControlCommandCodec.parseRequest(
            BetaControlCommandCodec.encodeRequest(original),
        )
        assertEquals(true, parsed.confirm)
        assertEquals("cli-temp-group", parsed.groupName)
        assertEquals(true, parsed.overwrite)
        assertTrue(parsed.cardsJson.contains("CS2_231"))
        assertEquals("p1", parsed.pluginId)
        assertEquals(2, parsed.controlIndex)
        assertEquals(false, parsed.controlValue)
    }
}
