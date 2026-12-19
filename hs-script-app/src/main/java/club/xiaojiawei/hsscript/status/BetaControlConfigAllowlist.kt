package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscript.enums.ConfigEnum
import java.security.MessageDigest

/**
 * Configuration allowlist for the channel control bridge.
 *
 * User direction (2026-12-18): every safe settings action is CLI
 * controllable except password/credentials. Each [ConfigEnum] entry is
 * therefore classified exactly once:
 *
 * - writable spec: read + write through GetConfig/SetConfig, with type
 *   and range validation; [Spec.confirmRequired] keys additionally need
 *   an explicit confirm flag in the request (boot persistence, injection
 *   switches, driver mouse mode, protection mode, strategy/mouse master
 *   switches).
 * - read-only spec ([Spec.writable] = false): paths (read + validate
 *   existence, never written through the bridge), update switches
 *   (AUTO_UPDATE/UPDATE_DEV: enabling auto-download must never happen
 *   silently from the CLI) and internal version bookkeeping.
 * - [excluded]: credentials (PLATFORM_PASSWORD, custom update-server
 *   username), update sources (supply-chain), hotkey JSON, the
 *   anti-cheat-prevention switch, internal/layout JSON, and keys already
 *   covered by a dedicated bridge operation (time CRUD, select,
 *   save-default, plugin enable/disable).
 *
 * A test asserts specs + excluded cover every ConfigEnum entry, so a new
 * config key cannot silently become reachable or unreachable.
 */
object BetaControlConfigAllowlist {
    enum class Type { BOOLEAN, INT, LONG, DOUBLE, ENUM, STRING, PATH }

    data class Spec(
        val config: ConfigEnum,
        val type: Type,
        val min: Long? = null,
        val max: Long? = null,
        val values: Set<String> = emptySet(),
        val writable: Boolean = true,
        val confirmRequired: Boolean = false,
        val pattern: Regex? = null,
    ) {
        val key: String get() = config.name
    }

    private fun bool(config: ConfigEnum, confirm: Boolean = false) =
        Spec(config, Type.BOOLEAN, confirmRequired = confirm)
    private fun int(config: ConfigEnum, min: Int, max: Int) =
        Spec(config, Type.INT, min.toLong(), max.toLong())
    private fun long(config: ConfigEnum, min: Long, max: Long) =
        Spec(config, Type.LONG, min, max)
    private fun double(config: ConfigEnum, min: Double, max: Double) =
        Spec(config, Type.DOUBLE, min.toLong(), max.toLong())
    private fun enum(config: ConfigEnum, values: Set<String>, confirm: Boolean = false) =
        Spec(config, Type.ENUM, values = values, confirmRequired = confirm)
    private fun path(config: ConfigEnum) = Spec(config, Type.PATH, writable = false)
    private fun readOnlyBool(config: ConfigEnum) =
        Spec(config, Type.BOOLEAN, writable = false)

    val specs: List<Spec> = listOf(
        // --- Paths: read + validate only, never written via bridge. ---
        path(ConfigEnum.GAME_PATH),
        path(ConfigEnum.PLATFORM_PATH),
        path(ConfigEnum.PADDLEX_OCR_PYTHON),
        path(ConfigEnum.PADDLEX_OCR_MODULE_PATH),
        path(ConfigEnum.PADDLEX_OCR_MODEL_CACHE),
        // --- Update switches: read-only (check-only download fence). ---
        readOnlyBool(ConfigEnum.AUTO_UPDATE),
        readOnlyBool(ConfigEnum.UPDATE_DEV),
        Spec(ConfigEnum.CURRENT_VERSION, Type.STRING, writable = false),
        Spec(ConfigEnum.LAST_CHECK_VERSION_TIME, Type.LONG, writable = false),
        // --- Behaviour / window / mouse booleans. ---
        bool(ConfigEnum.WORKING_MINIMIZE),
        bool(ConfigEnum.TOP_GAME_WINDOW),
        bool(ConfigEnum.LIMIT_MOUSE_RANGE),
        bool(ConfigEnum.UPDATE_GAME_WINDOW),
        bool(ConfigEnum.AUTO_REFRESH_GAME_TASK),
        bool(ConfigEnum.BOTTOM_PLACEMENT_PLATFORM_AFTER_START_GAME),
        bool(ConfigEnum.CLOSE_PLATFORM_AFTER_START_GAME),
        bool(ConfigEnum.PREVENT_ADMIN_LAUNCH_GAME),
        bool(ConfigEnum.INIT_CREATE_AOT_CACHE),
        bool(ConfigEnum.AUTO_START),
        bool(ConfigEnum.START_ON_OPEN),
        bool(ConfigEnum.DEBUG_RUN_MODE),
        bool(ConfigEnum.WORK_TIME_RULE_HIGH_PRIORITY),
        // --- Strategy booleans. ---
        bool(ConfigEnum.DISTORTION),
        bool(ConfigEnum.RANDOM_EVENT),
        bool(ConfigEnum.RANDOM_EMOTION),
        bool(ConfigEnum.KILLED_SURRENDER),
        bool(ConfigEnum.OPPONENT_HERO_NON_ORIGINAL_SURRENDER),
        bool(ConfigEnum.NEVER_SURRENDER),
        bool(ConfigEnum.ONLY_ROBOT),
        bool(ConfigEnum.ANALYZE_CARD_DESCRIPTION),
        bool(ConfigEnum.ENABLE_CHANGE_WEIGHT),
        // --- System / developer booleans. ---
        bool(ConfigEnum.SEND_NOTICE),
        bool(ConfigEnum.USE_PROXY),
        bool(ConfigEnum.ONLY_RUNTIME_PROTECT),
        bool(ConfigEnum.PROCESS_PRIVACY_AUDIT),
        bool(ConfigEnum.AUTO_OPEN_GAME_ANALYSIS),
        bool(ConfigEnum.DISPLAY_GAME_RECT_POS),
        bool(ConfigEnum.DISPLAY_MOUSE_TRACK),
        bool(ConfigEnum.SAVE_OCR_IMG),
        bool(ConfigEnum.USE_PADDLEX_OCR),
        bool(ConfigEnum.BETA_RECOVERY_EXTENSIONS_ENABLED),
        bool(ConfigEnum.SCREEN_WATCHDOG_ENABLED),
        bool(ConfigEnum.ENABLE_CONSOLE_HOTKEY),
        bool(ConfigEnum.ENABLE_SETTINGS_SEARCH_SERVICE),
        // --- Confirm-required booleans (persistence / injection / master). ---
        bool(ConfigEnum.POWER_BOOT, confirm = true),
        bool(ConfigEnum.UNINSTALL_DLL_AFTER_QUIT_SOFT, confirm = true),
        bool(ConfigEnum.ALLOW_GAME_INJECT, confirm = true),
        bool(ConfigEnum.ALLOW_PLATFORM_INJECT, confirm = true),
        bool(ConfigEnum.STRATEGY, confirm = true),
        bool(ConfigEnum.ENABLE_MOUSE, confirm = true),
        // --- Bounded integers (ranges mirror FXML where declared). ---
        int(ConfigEnum.PAUSE_STEP, 1, 1_000),
        int(ConfigEnum.GAME_LOG_LIMIT, -1_048_576, 1_048_576),
        int(ConfigEnum.GAME_WINDOW_OPACITY, 0, 255),
        int(ConfigEnum.PLATFORM_WINDOW_OPACITY, 0, 255),
        int(ConfigEnum.GAME_TIMEOUT, 1, 3_600),
        int(ConfigEnum.MATCH_MAXIMUM_TIME, 1, 3_600),
        int(ConfigEnum.IDLE_MAXIMUM_TIME, 1, 1_440),
        int(ConfigEnum.STARTUP_RUN_WINDOW_MINUTES, 0, 1_440),
        int(ConfigEnum.MOUSE_ACTION_INTERVAL, 0, 60_000),
        int(ConfigEnum.OVER_TURN_SURRENDER, -1, 99_999),
        int(ConfigEnum.WAR_TIMEOUT_SURRENDER, -1, 99_999),
        int(ConfigEnum.PADDLEX_OCR_TIMEOUT_MS, 1_000, 600_000),
        int(ConfigEnum.SCREEN_WATCHDOG_STUCK_MS, 1_000, 600_000),
        int(ConfigEnum.SCREEN_WATCHDOG_MAX_RETRIES, 0, 100),
        int(ConfigEnum.SCREEN_WATCHDOG_COOLDOWN_MS, 0, 600_000),
        int(ConfigEnum.SCREEN_RECOVERY_SCREENSHOT_MAX_FILES, 0, 10_000),
        int(ConfigEnum.SCREEN_RECOVERY_SCREENSHOT_COOLDOWN_MS, 0, 600_000),
        long(ConfigEnum.SCREEN_RECOVERY_SCREENSHOT_MAX_BYTES, 0L, 4_294_967_296L),
        // --- Bounded doubles (FXML min 0 max 100, one decimal). ---
        double(ConfigEnum.GAME_WINDOW_REDUCTION_FACTOR, 0.0, 100.0),
        double(ConfigEnum.PLATFORM_WINDOW_REDUCTION_FACTOR, 0.0, 100.0),
        // --- Enums (value sets mirror the settings combo boxes). ---
        enum(
            ConfigEnum.FILE_LOG_LEVEL,
            setOf("OFF", "ERROR", "WARN", "INFO", "DEBUG"),
        ),
        enum(
            ConfigEnum.MOUSE_CONTROL_MODE,
            setOf("MESSAGE", "EVENT", "DRIVE"),
            confirm = true,
        ),
        enum(
            ConfigEnum.SOFT_PROTECTED_MODE,
            setOf("NONE", "NORMAL", "STRONG"),
            confirm = true,
        ),
        enum(
            ConfigEnum.OCR_PROVIDER_MODE,
            setOf("AUTO", "PADDLEX_ONLY", "LEGACY_ONLY"),
        ),
        enum(
            ConfigEnum.DEFAULT_RUN_MODE,
            setOf("STANDARD", "WILD", "CASUAL", "PRACTICE", "CLASSIC", "TWIST", "BACON"),
        ),
        // --- Bounded string. ---
        Spec(
            ConfigEnum.PADDLEX_OCR_DEVICE,
            Type.STRING,
            pattern = Regex("[A-Za-z0-9:._-]{1,32}"),
        ),
    )

    val byKey: Map<String, Spec> = specs.associateBy { it.key }

    /** ConfigEnum entries deliberately not reachable, with the reason. */
    val excluded: Map<String, String> = mapOf(
        "PLATFORM_PASSWORD" to "credential: password, never read or written via bridge",
        "CUSTOM_UPDATE_SERVER_USER" to "credential: update-server username",
        "CUSTOM_UPDATE_SERVER_DOMAIN" to "update-source: supply-chain fence",
        "UPDATE_SOURCE" to "update-source: supply-chain fence",
        "EXIT_HOT_KEY" to "hotkey-json: lockout risk, UI only",
        "PAUSE_HOT_KEY" to "hotkey-json: lockout risk, UI only",
        "PREVENT_AC" to "anti-cheat-prevention switch: fenced, UI only",
        "GAME_STARTUP_MODE" to "startup-mode array JSON: fenced, UI only",
        "WORK_TIME_RULE_SET" to "covered by time preset/rule CRUD operations",
        "WORK_TIME_SETTING" to "covered by time preset weekday assignment",
        "CHOOSE_DECK_POS" to "covered by Select/SaveDefaultDeck operations",
        "DEFAULT_DECK_STRATEGY" to "covered by Select operation",
        "STRATEGY_DEFAULT_DECK_SLOTS" to "covered by SaveDefaultDeck operation",
        "DECK_PLUGIN_DISABLED" to "covered by PluginSetEnabled operation",
        "CARD_PLUGIN_DISABLED" to "covered by PluginSetEnabled operation",
        "GAME_TASK_STATUS" to "internal state JSON",
        "WINDOW_CONFIG" to "internal layout JSON",
        "CARD_SEARCH_TABLE_COLUMNS" to "layout JSON, UI only",
        "CARD_GROUP_TABLE_COLUMNS" to "layout JSON, UI only",
        "CARD_GROUP_SETTINGS_PAGE_LAYOUT" to "layout JSON, UI only",
    )

    /**
     * Returns a rejection reason, or null when [value] is acceptable for
     * a write to [key]. Read-only and excluded keys are rejected here;
     * reads go through [byKey] membership instead.
     */
    fun validate(key: String, value: String): String? {
        val spec = byKey[key] ?: return "config-key-not-allowlisted"
        if (!spec.writable) return "config-key-readonly"
        return when (spec.type) {
            Type.BOOLEAN ->
                if (value.toBooleanStrictOrNull() == null) "config-value-invalid" else null
            Type.INT -> {
                val parsed = value.toIntOrNull() ?: return "config-value-invalid"
                if (parsed.toLong() !in (spec.min ?: Long.MIN_VALUE)..(spec.max ?: Long.MAX_VALUE)) {
                    "config-value-out-of-range"
                } else {
                    null
                }
            }
            Type.LONG -> {
                val parsed = value.toLongOrNull() ?: return "config-value-invalid"
                if (parsed !in (spec.min ?: Long.MIN_VALUE)..(spec.max ?: Long.MAX_VALUE)) {
                    "config-value-out-of-range"
                } else {
                    null
                }
            }
            Type.DOUBLE -> {
                val parsed = value.toDoubleOrNull() ?: return "config-value-invalid"
                if (!parsed.isFinite() ||
                    parsed < (spec.min ?: Long.MIN_VALUE).toDouble() ||
                    parsed > (spec.max ?: Long.MAX_VALUE).toDouble()
                ) {
                    "config-value-out-of-range"
                } else {
                    null
                }
            }
            Type.ENUM ->
                if (value !in spec.values) "config-value-invalid" else null
            Type.STRING ->
                if (spec.pattern != null && !spec.pattern.matches(value)) {
                    "config-value-invalid"
                } else if (value.length > 256 || value.any { it.isISOControl() }) {
                    "config-value-invalid"
                } else {
                    null
                }
            Type.PATH -> "config-key-readonly"
        }
    }

    /** Canonical stored form of an already-validated value, or null if invalid. */
    fun canonical(key: String, value: String): String? {
        if (validate(key, value) != null) return null
        val spec = byKey.getValue(key)
        return when (spec.type) {
            Type.BOOLEAN -> value.toBooleanStrict().toString()
            Type.INT -> value.toInt().toString()
            Type.LONG -> value.toLong().toString()
            Type.DOUBLE -> {
                val parsed = value.toDouble()
                if (parsed == parsed.toLong().toDouble()) {
                    parsed.toLong().toString()
                } else {
                    // FXML fields carry one decimal; keep at most one.
                    "%.1f".format(java.util.Locale.ROOT, parsed)
                }
            }
            Type.ENUM, Type.STRING, Type.PATH -> value
        }
    }

    /**
     * Digest over the current allowlisted values. The watcher folds this
     * into the state token so a config change invalidates previously
     * issued mutation tokens (compare-and-swap boundary).
     */
    fun digest(values: Map<String, String>): String {
        val canonical = specs.joinToString("|") { spec -> "${spec.key}=${values[spec.key].orEmpty()}" }
        return MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
