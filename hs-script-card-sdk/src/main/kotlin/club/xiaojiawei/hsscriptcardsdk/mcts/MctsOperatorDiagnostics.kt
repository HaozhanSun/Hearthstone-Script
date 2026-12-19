package club.xiaojiawei.hsscriptcardsdk.mcts

import java.util.LinkedHashMap

/** Bounded, human-readable Beta warnings derived from the authoritative root scan. */
data class MctsOperatorWarning(
    val cardKey: String,
    val cardId: String,
    val entityId: String,
    val cardName: String,
    val identityIncomplete: Boolean,
    val reasonCodes: List<String>,
) {
    fun toRecord(): Map<String, Any?> = linkedMapOf(
        "cardId" to cardId,
        "entityId" to entityId,
        "cardName" to cardName,
        "identityIncomplete" to identityIncomplete,
        "reasonCodes" to reasonCodes,
    )

    fun toUiLine(): String = when {
        identityIncomplete -> identityUiLine(cardName, cardId, entityId)
        reasonCodes.any { it == "aredar-brute-not-last-card-in-hand" } ->
            "艾瑞达蛮兵暂未出牌：当前策略暂缓。"
        else -> "${cardName}动作暂缓，请查看脚本日志。"
    }

    companion object {
        /** Preserve the available identity without asserting that a card was skipped. */
        fun identityUiLine(name: String?, cardId: String?, entityId: String?): String {
            val knownName = name?.trim()?.takeIf {
                it.isNotBlank() && !it.startsWith("UNKNOWN", ignoreCase = true) &&
                    it !in setOf("未识别卡牌", "<BLANK>", "<EMPTY>")
            }
            val id = cardId?.trim()?.takeIf { it.matches(Regex("[A-Za-z0-9_]+")) &&
                !it.equals("UNKNOWN", ignoreCase = true) }
            val entity = entityId?.trim()?.takeIf { it.matches(Regex("[A-Za-z0-9_-]+")) &&
                !it.equals("UNKNOWN", ignoreCase = true) }
            val identity = when {
                knownName != null && id != null -> "$knownName ($id)"
                knownName != null -> knownName
                id != null -> "名称未确认 ($id)"
                entity != null -> "名称及卡牌ID未确认 (实体 $entity)"
                else -> "名称及卡牌ID未确认（无可用实体ID）"
            }
            return "识别信息不完整：$identity。"
        }
    }
}

object MctsOperatorDiagnostics {
    private val internalToken = Regex("(?i)(?:[A-Z]{2,5}_?\\d{2,5}[A-Z0-9_]*|entity\\s*=?\\d+)")
    private val ordinaryFilters = setOf(
        "insufficient-mana", "board-full-for-permanent", "minion-board-full",
        "target-unavailable", "no-legal-target", "wrong-phase", "phase-fence",
        "cannot-attack", "cannot-power", "deferred-card-insufficient-mana",
        "deferred-card-board-full", "deferred-card-currently-unplayable",
    )
    private val identityRecognitionCauses = setOf("ID_ONLY", "UNKNOWN_CARD_ID", "UNCERTAIN")
    private val identitySnapshotCauses = setOf(
        "UNKNOWN_ENTITY_NAME", "UNKNOWN_CARD_TYPE", "INVALID_CARD_TYPE", "MISSING_CARD_ID",
    )

    fun fromRootScan(rows: List<Map<String, Any?>>): List<MctsOperatorWarning> {
        data class Entry(
            val cardId: String,
            val entityId: String,
            var name: String,
            var identityIncomplete: Boolean = false,
            val reasons: LinkedHashSet<String> = linkedSetOf(),
        )
        val byCard = linkedMapOf<String, Entry>()
        fun entry(cardId: String, entityId: String, name: String): Entry {
            val key = entityId.ifBlank { cardId.ifBlank { "unknown" } }
            val item = byCard.getOrPut(key) { Entry(cardId, entityId, safeName(name)) }
            val candidateName = safeName(name)
            if (candidateName != "未识别卡牌") item.name = candidateName
            return item
        }

        rows.forEach { row ->
            when (row["kind"]?.toString()) {
                "HAND_CARD" -> {
                    val recognition = row["recognition"]?.toString().orEmpty()
                    val status = row["snapshotStatus"]?.toString().orEmpty()
                    val cardId = row["cardId"].toStringOrEmpty()
                    val resolvedName = row["identityName"]?.toString()?.takeIf(String::isNotBlank)
                        ?: row["name"].toStringOrEmpty()
                    val item = entry(cardId, row["entityId"].toStringOrEmpty(), resolvedName)
                    // Auto-heal (Dec 18, 2026 logs: 713/713 IDENTITY_FILTERED
                    // warnings): Power.log often leaves entityName as
                    // "UNKNOWN ENTITY" while cardId + DB/catalog resolve a
                    // real name and the root scan still adds the play action.
                    // That is a resolved identity, not an operator warning.
                    // Only unresolved names, unknown/missing card ids, and
                    // unknown/invalid card types stay incomplete.
                    val identityResolved = cardId.isNotBlank() &&
                        safeName(resolvedName) != "未识别卡牌" &&
                        recognition !in setOf("UNKNOWN_CARD_ID", "UNCERTAIN") &&
                        status !in setOf("UNKNOWN_CARD_TYPE", "INVALID_CARD_TYPE", "MISSING_CARD_ID")
                    val incomplete = !identityResolved && (
                        recognition in setOf("ID_ONLY", "UNKNOWN_CARD_ID", "UNCERTAIN") ||
                            status in setOf(
                                "UNKNOWN_ENTITY_NAME", "UNKNOWN_CARD_TYPE",
                                "INVALID_CARD_TYPE", "MISSING_CARD_ID",
                            )
                        )
                    if (incomplete) {
                        item.identityIncomplete = true
                        if (recognition in identityRecognitionCauses) item.reasons.add(recognition)
                        if (status in identitySnapshotCauses) item.reasons.add(status)
                    }
                }
                "ACTION_FILTER" -> {
                    val actionClass = row["actionClass"]?.toString().orEmpty()
                    val reason = (row["reason"] ?: row["modelReason"])?.toString().orEmpty()
                    val playAction = actionClass.endsWith("PlayAction") || row["source"] == "engine-generated-play-action"
                    val specific = reason.isNotBlank() && reason !in ordinaryFilters &&
                        (reason.startsWith("aredar-brute-") ||
                            row["timingLegal"] == false || row["modelLegal"] == false ||
                            row["source"] == "engine-generated-play-action")
                    if (playAction && specific) {
                        entry(row["creatorCardId"].toStringOrEmpty(), row["creatorEntityId"].toStringOrEmpty(),
                            row["cardName"]?.toString() ?: row["name"]?.toString().orEmpty())
                            .reasons.add(reason)
                    }
                }
            }
        }
        return byCard.values.mapNotNull { item ->
            val safeName = safeName(item.name)
            if (!item.identityIncomplete && item.reasons.isEmpty()) return@mapNotNull null
            MctsOperatorWarning(
                cardKey = item.entityId.ifBlank { item.cardId.ifBlank { "unknown" } },
                cardId = item.cardId,
                entityId = item.entityId,
                cardName = safeName,
                identityIncomplete = item.identityIncomplete,
                reasonCodes = item.reasons.toList(),
            )
        }.take(32)
    }

    private fun safeName(value: String): String = value.trim().takeIf {
        it.isNotBlank() && !it.startsWith("UNKNOWN", ignoreCase = true) && !internalToken.containsMatchIn(it)
    } ?: "未识别卡牌"

    private fun Any?.toStringOrEmpty(): String = this?.toString().orEmpty()
}

/** Keeps repeated root scans for one card/turn from flooding the Beta operator feed. */
class MctsOperatorWarningDeduper(private val maxEntries: Int = 512) {
    private val emitted = LinkedHashMap<String, Unit>()
    private var activeGameKey: String? = null

    /** Summary counters so repetitive noise is visible without flooding. */
    @Volatile var emittedCount: Long = 0L
        private set
    @Volatile var suppressedCount: Long = 0L
        private set

    @Synchronized
    fun shouldEmit(gameKey: String, warning: MctsOperatorWarning): Boolean {
        if (activeGameKey != gameKey) {
            emitted.clear()
            activeGameKey = gameKey
        }
        val warningClass = if (warning.identityIncomplete) "IDENTITY" else "FILTERED_PLAY"
        val key = "${warning.cardKey}|$warningClass"
        if (emitted.containsKey(key)) {
            suppressedCount++
            return false
        }
        emittedCount++
        emitted[key] = Unit
        while (emitted.size > maxEntries.coerceAtLeast(1)) emitted.remove(emitted.keys.first())
        return true
    }
}
