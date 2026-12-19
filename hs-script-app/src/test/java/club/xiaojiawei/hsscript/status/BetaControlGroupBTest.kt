package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscript.bean.WorkTime
import club.xiaojiawei.hsscript.bean.WorkTimeRule
import club.xiaojiawei.hsscript.bean.WorkTimeRuleSet
import club.xiaojiawei.hsscript.enums.ConfigEnum
import club.xiaojiawei.hsscript.enums.OperateEnum
import club.xiaojiawei.hsscript.statistics.Record
import club.xiaojiawei.hsscriptbase.enums.RunModeEnum
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BetaControlGroupBTest {
    private val identity = BetaControlRuntimeIdentity("beta", "v", "t", "a", "d", "h")
    private val strategy = BetaSelectorAllowlist.PIRATE_WARRIOR_MCTS_ID

    private fun state(working: Boolean = false) = BetaControlSafeState(
        "state", true, working, false, false, false, false, false, false,
        "CASUAL", strategy, "Pirate", 2, false, "DISABLED", false, "",
    )

    private fun request(
        operation: String,
        token: String = "state",
        configure: BetaControlRequest.() -> BetaControlRequest = { this },
    ): BetaControlRequest {
        val base = BetaControlRequest(
            "req-b", identity, 44, 10_000, operation, token, "", "", null,
            null, null, "", null, "", "", "",
        )
        return base.configure()
    }

    private fun evaluate(request: BetaControlRequest, working: Boolean = false): String? =
        BetaControlCommandPolicy.evaluate(
            request,
            state(working),
            setOf(strategy),
            mapOf(strategy to setOf(RunModeEnum.CASUAL, RunModeEnum.WILD)),
        )

    @Test
    fun `config allowlist covers every key except credentials and fences`() {
        for (key in listOf(
            "SEND_NOTICE", "RANDOM_EVENT", "RANDOM_EMOTION", "NEVER_SURRENDER",
            "KILLED_SURRENDER", "OPPONENT_HERO_NON_ORIGINAL_SURRENDER",
            "SAVE_OCR_IMG", "WORKING_MINIMIZE", "ONLY_ROBOT", "DISTORTION",
            "ANALYZE_CARD_DESCRIPTION", "ENABLE_CHANGE_WEIGHT", "AUTO_START",
            "STRATEGY", "ENABLE_MOUSE", "POWER_BOOT", "ALLOW_GAME_INJECT",
        )) {
            assertNull(BetaControlConfigAllowlist.validate(key, "true"), key)
            assertEquals("config-value-invalid", BetaControlConfigAllowlist.validate(key, "yes"), key)
        }
        // Paths and update switches are read-only: readable via GetConfig,
        // never written through the bridge.
        for (key in listOf(
            "GAME_PATH", "PLATFORM_PATH", "PADDLEX_OCR_PYTHON",
            "AUTO_UPDATE", "UPDATE_DEV", "CURRENT_VERSION",
        )) {
            assertTrue(key in BetaControlConfigAllowlist.byKey, key)
            assertEquals(
                "config-key-readonly",
                BetaControlConfigAllowlist.validate(key, "true"),
                key,
            )
        }
        // Credentials, update sources, hotkeys and covered/internal keys
        // stay off-bridge with a recorded reason.
        for (key in listOf(
            "PLATFORM_PASSWORD", "CUSTOM_UPDATE_SERVER_DOMAIN",
            "CUSTOM_UPDATE_SERVER_USER", "UPDATE_SOURCE",
            "EXIT_HOT_KEY", "PAUSE_HOT_KEY", "PREVENT_AC",
            "WORK_TIME_RULE_SET", "CHOOSE_DECK_POS", "DEFAULT_DECK_STRATEGY",
            "DECK_PLUGIN_DISABLED", "CARD_PLUGIN_DISABLED",
            "NOT_A_KEY", "",
        )) {
            assertEquals(
                "config-key-not-allowlisted",
                BetaControlConfigAllowlist.validate(key, "true"),
                key,
            )
        }
        // Every ConfigEnum entry is classified exactly once.
        val classified = BetaControlConfigAllowlist.specs.map { it.key } +
            BetaControlConfigAllowlist.excluded.keys
        assertEquals(
            ConfigEnum.entries.map { it.name }.sorted(),
            classified.sorted(),
        )
        assertTrue(
            BetaControlConfigAllowlist.specs.all {
                ConfigEnum.entries.contains(it.config)
            },
        )
        // Confirm-required keys are exactly the fenced set.
        assertEquals(
            setOf(
                "POWER_BOOT", "UNINSTALL_DLL_AFTER_QUIT_SOFT",
                "ALLOW_GAME_INJECT", "ALLOW_PLATFORM_INJECT",
                "STRATEGY", "ENABLE_MOUSE",
                "MOUSE_CONTROL_MODE", "SOFT_PROTECTED_MODE",
            ),
            BetaControlConfigAllowlist.specs
                .filter { it.confirmRequired }.map { it.key }.toSet(),
        )
    }

    @Test
    fun `config ranges and enum values are validated and canonicalized`() {
        assertNull(BetaControlConfigAllowlist.validate("OVER_TURN_SURRENDER", "-1"))
        assertNull(BetaControlConfigAllowlist.validate("OVER_TURN_SURRENDER", "99999"))
        assertEquals(
            "config-value-out-of-range",
            BetaControlConfigAllowlist.validate("OVER_TURN_SURRENDER", "-2"),
        )
        assertEquals(
            "config-value-out-of-range",
            BetaControlConfigAllowlist.validate("OVER_TURN_SURRENDER", "100000"),
        )
        assertEquals(
            "config-value-invalid",
            BetaControlConfigAllowlist.validate("OVER_TURN_SURRENDER", "1.5"),
        )
        assertNull(BetaControlConfigAllowlist.validate("FILE_LOG_LEVEL", "DEBUG"))
        assertEquals(
            "config-value-invalid",
            BetaControlConfigAllowlist.validate("FILE_LOG_LEVEL", "TRACE"),
        )
        assertEquals(
            "config-value-invalid",
            BetaControlConfigAllowlist.validate("FILE_LOG_LEVEL", "debug"),
        )
        assertEquals("7", BetaControlConfigAllowlist.canonical("OVER_TURN_SURRENDER", "007"))
        assertEquals("true", BetaControlConfigAllowlist.canonical("SEND_NOTICE", "true"))
        assertNull(BetaControlConfigAllowlist.canonical("GAME_PATH", "C:\\Games"))
        assertNull(BetaControlConfigAllowlist.validate("GAME_WINDOW_OPACITY", "255"))
        assertEquals(
            "config-value-out-of-range",
            BetaControlConfigAllowlist.validate("GAME_WINDOW_OPACITY", "256"),
        )
        assertEquals("1.5", BetaControlConfigAllowlist.canonical("GAME_WINDOW_REDUCTION_FACTOR", "1.50"))
        assertNull(BetaControlConfigAllowlist.validate("MOUSE_CONTROL_MODE", "DRIVE"))
        assertNull(BetaControlConfigAllowlist.validate("PADDLEX_OCR_DEVICE", "gpu:0"))
        assertEquals(
            "config-value-invalid",
            BetaControlConfigAllowlist.validate("PADDLEX_OCR_DEVICE", "gpu 0; rm"),
        )
    }

    @Test
    fun `config digest changes with any tier one value`() {
        val base = BetaControlConfigAllowlist.specs.associate { it.key to "false" }
        val changed = base + ("NEVER_SURRENDER" to "true")
        assertNotEquals(
            BetaControlConfigAllowlist.digest(base),
            BetaControlConfigAllowlist.digest(changed),
        )
        assertEquals(
            BetaControlConfigAllowlist.digest(base),
            BetaControlConfigAllowlist.digest(base.toMap()),
        )
    }

    @Test
    fun `settings tab is a safe allowlisted ui operation`() {
        for (tab in BetaControlOperation.settingsTabs) {
            assertNull(
                evaluate(
                    request(BetaControlOperation.OPEN_SETTINGS_TAB, token = "") {
                        copy(settingsTab = tab)
                    },
                    working = true,
                ),
                tab,
            )
        }
        assertEquals(
            "settings-tab-not-allowlisted",
            evaluate(
                request(BetaControlOperation.OPEN_SETTINGS_TAB, token = "") {
                    copy(settingsTab = "MAIN")
                },
            ),
        )
        assertEquals(
            "settings-tab-not-allowlisted",
            evaluate(request(BetaControlOperation.OPEN_SETTINGS_TAB, token = "")),
        )
    }

    @Test
    fun `set config keeps token and idle mutation fences`() {
        val setConfig = request(BetaControlOperation.SET_CONFIG) {
            copy(configKey = "NEVER_SURRENDER", configValue = "true")
        }
        assertNull(evaluate(setConfig))
        assertEquals("working", evaluate(setConfig, working = true))
        assertEquals(
            "state-token-mismatch",
            evaluate(setConfig.copy(expectedStateToken = "stale")),
        )
        assertEquals(
            "config-key-not-allowlisted",
            evaluate(setConfig.copy(configKey = "PLATFORM_PASSWORD", configValue = "x")),
        )
        assertEquals(
            "config-value-out-of-range",
            evaluate(
                setConfig.copy(configKey = "OVER_TURN_SURRENDER", configValue = "100000"),
            ),
        )
        // GetConfig is read-only but still allowlist-bound.
        assertNull(
            evaluate(
                request(BetaControlOperation.GET_CONFIG, token = "") {
                    copy(configKey = "SEND_NOTICE")
                },
                working = true,
            ),
        )
        // Paths are readable (read + validate), credentials are not.
        assertNull(
            evaluate(
                request(BetaControlOperation.GET_CONFIG, token = "") {
                    copy(configKey = "GAME_PATH")
                },
                working = true,
            ),
        )
        assertEquals(
            "config-key-not-allowlisted",
            evaluate(
                request(BetaControlOperation.GET_CONFIG, token = "") {
                    copy(configKey = "PLATFORM_PASSWORD")
                },
            ),
        )
        // Confirm-required config writes need the confirm flag.
        assertEquals(
            "config-confirm-required",
            evaluate(
                setConfig.copy(configKey = "POWER_BOOT", configValue = "true"),
            ),
        )
        assertNull(
            evaluate(
                setConfig.copy(
                    configKey = "POWER_BOOT",
                    configValue = "true",
                    confirm = true,
                ),
            ),
        )
    }

    @Test
    fun `statistics filter and summary mirror the statistics window`() {
        val start = LocalDateTime.of(2026, 12, 18, 0, 0)
        fun record(
            result: Boolean?,
            surrendered: Boolean?,
            mode: RunModeEnum,
            strategyId: String,
            experience: Int,
            minutes: Long,
        ) = Record(
            strategyId = strategyId,
            strategyName = strategyId,
            runMode = mode,
            result = result,
            surrendered = surrendered,
            experience = experience,
            startTime = start,
            endTime = start.plusMinutes(minutes),
        )
        val records = listOf(
            record(true, false, RunModeEnum.CASUAL, "a", 100, 10),
            record(false, false, RunModeEnum.CASUAL, "a", 50, 5),
            record(false, true, RunModeEnum.WILD, "b", 10, 2),
            record(false, null, RunModeEnum.PRACTICE, "b", 10, 3),
        )
        val filter = BetaControlStatistics.Filter(
            startInclusive = start,
            endExclusive = start.plusDays(1),
            nonSurrenderOnly = true,
            excludePractice = true,
        )
        assertNull(BetaControlStatistics.validate(filter))
        val filtered = BetaControlStatistics.filter(records, filter)
        assertEquals(2, filtered.size)
        val summary = BetaControlStatistics.summarize(filtered)
        assertEquals(2, summary.total)
        assertEquals(1, summary.wins)
        assertEquals(2, summary.played)
        assertEquals(50.0, summary.playedWinRatePercent)
        assertEquals(150, summary.totalExperience)
        assertEquals(900L, summary.totalDurationSeconds)
        assertEquals(mapOf("CASUAL" to 2), summary.byRunMode)
        assertEquals("a", summary.byStrategy.single().strategyId)

        val all = BetaControlStatistics.summarize(records)
        assertEquals(1, all.surrendered)
        assertEquals(1, all.unknownSurrender)
        assertEquals(2, all.played)

        assertEquals(
            "statistics-range-invalid",
            BetaControlStatistics.validate(filter.copy(endExclusive = start)),
        )
        assertEquals(
            "statistics-range-too-large",
            BetaControlStatistics.validate(filter.copy(endExclusive = start.plusDays(400))),
        )
        assertEquals(
            "statistics-run-mode-invalid",
            BetaControlStatistics.validate(filter.copy(runMode = "ARENA")),
        )
        assertEquals(
            "statistics-result-invalid",
            BetaControlStatistics.validate(filter.copy(result = "draw")),
        )
        // Policy surface: summary is safe/read-only, bad ranges rejected.
        assertNull(
            evaluate(
                request(BetaControlOperation.STATISTICS, token = "") {
                    copy(statsStart = "2026-12-18T00:00", statsEnd = "2026-12-19T00:00")
                },
                working = true,
            ),
        )
        assertEquals(
            "statistics-range-invalid",
            evaluate(
                request(BetaControlOperation.STATISTICS, token = "") {
                    copy(statsStart = "2026-12-19T00:00", statsEnd = "2026-12-18T00:00")
                },
            ),
        )
    }

    private fun preset(id: String, name: String, vararg rules: WorkTimeRule): WorkTimeRuleSet =
        WorkTimeRuleSet(name, rules.toList(), id)

    private fun rule(
        operates: Set<OperateEnum> = setOf(OperateEnum.CLOSE_GAME),
        enabled: Boolean = true,
    ) = WorkTimeRule(
        WorkTime("10:00", "11:00"),
        operates,
        RunModeEnum.CASUAL,
        strategy,
        setOf(3),
        enabled,
    )

    @Test
    fun `time preset crud clones the model and sanitizes copied operates`() {
        val dangerous = rule(
            operates = setOf(OperateEnum.SHUTDOWN, OperateEnum.CLOSE_PLATFORM),
        )
        val presets = listOf(preset("p1", "One", dangerous), preset("", "Empty"))
        val weekday = listOf("p1", "", "", "", "", "", "")

        val created = BetaControlTimeModel.createPreset(
            presets, weekday, "Copy", copyFromPresetId = "p1", jitterSeconds = 60,
        )!!
        assertEquals(3, created.presets.size)
        assertNotEquals("p1", created.presetId)
        val copy = created.presets.single { it.id == created.presetId }
        assertEquals("Copy", copy.getName())
        assertEquals(60, copy.jitterSeconds)
        // Shutdown must not be copied through the bridge.
        assertEquals(
            setOf(OperateEnum.CLOSE_PLATFORM),
            copy.getTimeRules().single().operates,
        )
        // Original model untouched.
        assertEquals(2, presets.size)
        assertTrue(presets[0].getTimeRules().single().operates.contains(OperateEnum.SHUTDOWN))

        val updated = BetaControlTimeModel.updatePreset(
            created.presets, weekday, created.presetId, "Renamed", 30,
        )!!
        assertEquals(
            "Renamed",
            updated.presets.single { it.id == created.presetId }.getName(),
        )
        assertNull(BetaControlTimeModel.updatePreset(presets, weekday, "", "X", null))
        assertNull(BetaControlTimeModel.createPreset(presets, weekday, "  ", "", null))
        assertNull(
            BetaControlTimeModel.createPreset(presets, weekday, "X", "missing", null),
        )

        // In-use and empty presets cannot be deleted.
        assertNull(BetaControlTimeModel.deletePreset(presets, weekday, "p1"))
        assertNull(BetaControlTimeModel.deletePreset(presets, weekday, ""))
        val deleted = BetaControlTimeModel.deletePreset(
            created.presets, weekday, created.presetId,
        )!!
        assertEquals(2, deleted.presets.size)
        val clearedDelete = BetaControlTimeModel.deletePreset(
            presets, weekday, "p1", clearWeekdays = true,
        )!!
        assertEquals("", clearedDelete.weekdayPresetIds[0])
        assertTrue(clearedDelete.presets.none { it.id == "p1" })
    }

    @Test
    fun `time rule crud and weekday assignment stay inside the model`() {
        val presets = listOf(preset("p1", "One", rule()), preset("", "Empty"))
        val weekday = List(7) { "" }

        val created = BetaControlTimeModel.createRule(
            presets, weekday, "p1", "12:00", "13:00",
            RunModeEnum.WILD, strategy, setOf(1, 2), enabled = false,
        )!!
        assertEquals(1, created.ruleIndex)
        val createdRule = created.presets[0].getTimeRules()[1]
        assertEquals(setOf(1, 2), createdRule.deckPos)
        assertFalse(createdRule.enable)
        assertFalse(createdRule.operates.contains(OperateEnum.SHUTDOWN))
        assertEquals(1, presets[0].getTimeRules().size)

        val updated = BetaControlTimeModel.updateRule(
            created.presets, weekday, "p1", 1, "14:00", "15:00",
            RunModeEnum.CASUAL, strategy, deckPos = null, enabled = true,
        )!!
        val updatedRule = updated.presets[0].getTimeRules()[1]
        assertEquals("14:00", updatedRule.workTime.startTime)
        assertEquals(setOf(1, 2), updatedRule.deckPos)

        val copied = BetaControlTimeModel.copyRule(updated.presets, weekday, "p1", 0)!!
        assertEquals(3, copied.presets[0].getTimeRules().size)
        val deleted = BetaControlTimeModel.deleteRule(copied.presets, weekday, "p1", 0)!!
        assertEquals(2, deleted.presets[0].getTimeRules().size)
        assertNull(BetaControlTimeModel.deleteRule(presets, weekday, "p1", 9))
        assertNull(
            BetaControlTimeModel.createRule(
                presets, weekday, "", "12:00", "13:00",
                RunModeEnum.CASUAL, strategy, emptySet(), enabled = true,
            ),
        )

        val assigned = BetaControlTimeModel.setWeekdayPreset(presets, weekday, 0, "p1")!!
        assertEquals("p1", assigned.weekdayPresetIds[0])
        val cleared = BetaControlTimeModel.setWeekdayPreset(
            presets, assigned.weekdayPresetIds, 0, "",
        )!!
        assertEquals("", cleared.weekdayPresetIds[0])
        assertNull(BetaControlTimeModel.setWeekdayPreset(presets, weekday, 7, "p1"))
        assertNull(BetaControlTimeModel.setWeekdayPreset(presets, weekday, 0, "missing"))

        assertEquals(setOf(1, 9), BetaControlTimeModel.parseDeckPos("1,9"))
        assertEquals(emptySet(), BetaControlTimeModel.parseDeckPos(""))
        assertNull(BetaControlTimeModel.parseDeckPos("0"))
        assertNull(BetaControlTimeModel.parseDeckPos("1,1"))
        assertNull(BetaControlTimeModel.parseDeckPos("a"))
    }

    @Test
    fun `time crud policy requires cas and bounded fields`() {
        val createRule = request(BetaControlOperation.TIME_RULE_CREATE) {
            copy(
                presetId = "p1", startTime = "10:00", endTime = "11:00",
                runMode = "CASUAL", strategyId = strategy, enabled = true,
                deckPos = "1,2",
            )
        }
        assertNull(evaluate(createRule))
        assertEquals("deck-pos-invalid", evaluate(createRule.copy(deckPos = "10")))
        assertEquals(
            "schedule-cas-required",
            evaluate(
                createRule.copy(
                    operation = BetaControlOperation.TIME_RULE_DELETE,
                    ruleIndex = 0,
                ),
            ),
        )
        assertNull(
            evaluate(
                createRule.copy(
                    operation = BetaControlOperation.TIME_RULE_DELETE,
                    ruleIndex = 0,
                    expectedRuleToken = "token",
                ),
            ),
        )
        // Weekday assignment folds into TimePresetUpdate + dayIndex.
        assertEquals(
            "day-index-out-of-range",
            evaluate(
                request(BetaControlOperation.TIME_PRESET_UPDATE) {
                    copy(presetId = "p1", dayIndex = 7)
                },
            ),
        )
        assertNull(
            evaluate(
                request(BetaControlOperation.TIME_PRESET_UPDATE) {
                    copy(presetId = "p1", dayIndex = 6)
                },
            ),
        )
        assertNull(
            evaluate(
                request(BetaControlOperation.TIME_PRESET_UPDATE) {
                    copy(dayIndex = 6)
                },
            ),
        )
        // Rule copy folds into TimeRuleCreate + copyFromRuleIndex (CAS).
        assertNull(
            evaluate(
                request(BetaControlOperation.TIME_RULE_CREATE) {
                    copy(
                        presetId = "p1", copyFromRuleIndex = 0,
                        expectedRuleToken = "token",
                    )
                },
            ),
        )
        assertEquals(
            "schedule-cas-required",
            evaluate(
                request(BetaControlOperation.TIME_RULE_CREATE) {
                    copy(presetId = "p1", copyFromRuleIndex = 0)
                },
            ),
        )
        // List operations are read-only safe UI.
        assertNull(evaluate(request(BetaControlOperation.TIME_PRESET_LIST, token = ""), working = true))
        assertNull(evaluate(request(BetaControlOperation.TIME_RULE_LIST, token = ""), working = true))
        assertEquals(
            "statistics-mode-invalid",
            evaluate(
                request(BetaControlOperation.STATISTICS, token = "") {
                    copy(
                        statsStart = "2026-12-18T00:00",
                        statsEnd = "2026-12-19T00:00", statsMode = "reset",
                    )
                },
            ),
        )
        assertEquals(
            "jitter-out-of-range",
            evaluate(
                request(BetaControlOperation.TIME_PRESET_CREATE) {
                    copy(presetName = "New", jitterSeconds = 86_401)
                },
            ),
        )
    }

    @Test
    fun `schema two codec roundtrips group b fields and rejects schema one`() {
        val original = request(BetaControlOperation.SET_CONFIG) {
            copy(
                configKey = "OVER_TURN_SURRENDER", configValue = "12",
                settingsTab = "DEVELOPER_SETTINGS", presetName = "Preset",
                jitterSeconds = 30, deckPos = "1,2", dayIndex = 3,
                statsStart = "2026-12-18T00:00", statsEnd = "2026-12-19T00:00",
                statsNonSurrenderOnly = true, statsResult = "true",
            )
        }
        val encoded = BetaControlCommandCodec.encodeRequest(original)
        assertTrue(encoded.startsWith("schema=2"))
        assertTrue(encoded.contains("paramsJsonB64="))
        assertEquals(original, BetaControlCommandCodec.parseRequest(encoded))
        // Group C client shape: generic op + paramsJsonB64 only, with the
        // short keys hs_debug sends (tab/key/value/preset/name/ruleIndex).
        fun b64(json: String) = java.util.Base64.getEncoder()
            .encodeToString(json.toByteArray(Charsets.UTF_8))
        val generic = request(BetaControlOperation.SET_CONFIG).copy(
            configKey = "NEVER_SURRENDER", configValue = "true",
        )
        val wire = BetaControlCommandCodec.encodeRequest(generic)
            .lineSequence()
            .map { line ->
                if (line.startsWith("paramsJsonB64=")) {
                    "paramsJsonB64=" + b64(
                        "{\"key\":\"NEVER_SURRENDER\",\"value\":true}",
                    )
                } else {
                    line
                }
            }
            .joinToString("\n")
        assertEquals(generic, BetaControlCommandCodec.parseRequest(wire))
        // Unknown params keys (e.g. operates) are rejected by absence.
        val evil = wire.replace(
            Regex("paramsJsonB64=.*"),
            "paramsJsonB64=" + b64("{\"operates\":\"SHUTDOWN\"}"),
        )
        assertFailsWith<IllegalArgumentException> {
            BetaControlCommandCodec.parseRequest(evil)
        }
        assertFailsWith<IllegalArgumentException> {
            BetaControlCommandCodec.parseRequest(encoded.replaceFirst("schema=2", "schema=1"))
        }
        assertFailsWith<IllegalArgumentException> {
            BetaControlCommandCodec.parseRequest(encoded + "operates=SHUTDOWN\n")
        }
    }
}
