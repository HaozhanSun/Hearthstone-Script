package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscript.enums.ConfigEnum
import java.security.MessageDigest

/**
 * Tier-1 configuration allowlist for the Beta control bridge.
 *
 * Only the keys listed here may be read or written through the bridge.
 * Paths, credentials, update sources, injection switches, boot/hotkey
 * settings, mouse/driver modes and every other [ConfigEnum] entry are
 * deliberately absent and therefore rejected by absence, not by a
 * denylist that could drift out of date.
 */
object BetaControlConfigAllowlist {
    enum class Type { BOOLEAN, INT, ENUM }

    data class Spec(
        val config: ConfigEnum,
        val type: Type,
        val min: Int? = null,
        val max: Int? = null,
        val values: Set<String> = emptySet(),
    ) {
        val key: String get() = config.name
    }

    private fun bool(config: ConfigEnum) = Spec(config, Type.BOOLEAN)
    private fun int(config: ConfigEnum, min: Int, max: Int) = Spec(config, Type.INT, min, max)

    val specs: List<Spec> = listOf(
        // Notifications and in-game flavour behaviour.
        bool(ConfigEnum.SEND_NOTICE),
        bool(ConfigEnum.RANDOM_EVENT),
        bool(ConfigEnum.RANDOM_EMOTION),
        // Surrender policy toggles.
        bool(ConfigEnum.NEVER_SURRENDER),
        bool(ConfigEnum.KILLED_SURRENDER),
        bool(ConfigEnum.OPPONENT_HERO_NON_ORIGINAL_SURRENDER),
        // Diagnostics with no external side effect.
        bool(ConfigEnum.SAVE_OCR_IMG),
        // Bounded integer.
        int(ConfigEnum.OVER_TURN_SURRENDER, -1, 99_999),
        // File log level, written through ConfigExUtil.storeFileLogLevel.
        // The value set mirrors the developer-settings combo box exactly.
        Spec(
            ConfigEnum.FILE_LOG_LEVEL,
            Type.ENUM,
            values = setOf("OFF", "ERROR", "WARN", "INFO", "DEBUG"),
        ),
    )

    val byKey: Map<String, Spec> = specs.associateBy { it.key }

    /** Returns a rejection reason, or null when [value] is acceptable for [key]. */
    fun validate(key: String, value: String): String? {
        val spec = byKey[key] ?: return "config-key-not-allowlisted"
        return when (spec.type) {
            Type.BOOLEAN ->
                if (value.toBooleanStrictOrNull() == null) "config-value-invalid" else null
            Type.INT -> {
                val parsed = value.toIntOrNull() ?: return "config-value-invalid"
                if (parsed !in (spec.min ?: Int.MIN_VALUE)..(spec.max ?: Int.MAX_VALUE)) {
                    "config-value-out-of-range"
                } else {
                    null
                }
            }
            Type.ENUM ->
                if (value !in spec.values) "config-value-invalid" else null
        }
    }

    /** Canonical stored form of an already-validated value, or null if invalid. */
    fun canonical(key: String, value: String): String? {
        if (validate(key, value) != null) return null
        val spec = byKey.getValue(key)
        return when (spec.type) {
            Type.BOOLEAN -> value.toBooleanStrict().toString()
            Type.INT -> value.toInt().toString()
            Type.ENUM -> value
        }
    }

    /**
     * Digest over the current tier-1 values. The watcher folds this into
     * the state token so a config change invalidates previously issued
     * mutation tokens (compare-and-swap boundary).
     */
    fun digest(values: Map<String, String>): String {
        val canonical = specs.joinToString("|") { spec -> "${spec.key}=${values[spec.key].orEmpty()}" }
        return MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
