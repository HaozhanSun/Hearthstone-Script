package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscript.bean.CardGroupCard
import club.xiaojiawei.hsscript.bean.CardGroupInfo
import club.xiaojiawei.hsscript.bean.DownloaderParam
import club.xiaojiawei.hsscript.bean.single.WarEx
import club.xiaojiawei.hsscript.builder.buildStarter
import club.xiaojiawei.hsscript.consts.GAME_PROGRAM_NAME
import club.xiaojiawei.hsscript.consts.LIB_HS_BASE_FILE
import club.xiaojiawei.hsscript.consts.LIB_HS_FILE
import club.xiaojiawei.hsscript.controller.javafx.MainController
import club.xiaojiawei.hsscript.dll.CSystemDll
import club.xiaojiawei.hsscript.enums.ConfigEnum
import club.xiaojiawei.hsscript.listener.VersionListener
import club.xiaojiawei.hsscript.starter.InjectGameStarter
import club.xiaojiawei.hsscript.statistics.DailySummary
import club.xiaojiawei.hsscript.statistics.DailySummaryService
import club.xiaojiawei.hsscript.utils.CardGroupUtil
import club.xiaojiawei.hsscript.utils.ConfigExUtil
import club.xiaojiawei.hsscript.utils.ConfigUtil
import club.xiaojiawei.hsscript.utils.GameUtil
import club.xiaojiawei.hsscriptbase.config.log
import club.xiaojiawei.hsscriptcardsdk.CardPlugin
import club.xiaojiawei.hsscriptcardsdk.enums.CardActionEnum
import club.xiaojiawei.hsscriptcardsdk.enums.CardEffectTypeEnum
import club.xiaojiawei.hsscriptpluginsdk.bean.PluginWrapper
import club.xiaojiawei.hsscriptstrategysdk.StrategyPlugin
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDate
import java.util.Base64

/**
 * CLI-remaining bridge operations: stats backup/restore, fenced update
 * download, developer launch/inject buttons, card-group
 * CRUD/import/export, and plugin inventory/control. Policy (confirm,
 * state token, idle fence) is enforced in BetaControlCommandPolicy
 * before dispatch; every function here re-validates its own inputs and
 * verifies the post-state before reporting success.
 */
object BetaControlRemainingOps {
    private val mapper = ObjectMapper()

    val operations = setOf(
        BetaControlOperation.RESET_STATS,
        BetaControlOperation.STATS_SNAPSHOT,
        BetaControlOperation.RESTORE_STATS,
        BetaControlOperation.UPDATE_STATUS,
        BetaControlOperation.DOWNLOAD_UPDATE,
        BetaControlOperation.LAUNCH_GAME,
        BetaControlOperation.LAUNCH_PLATFORM,
        BetaControlOperation.INJECT_GAME,
        BetaControlOperation.INJECT_STATUS,
        BetaControlOperation.CARD_GROUP_LIST,
        BetaControlOperation.CARD_GROUP_GET,
        BetaControlOperation.CARD_GROUP_CREATE,
        BetaControlOperation.CARD_GROUP_UPDATE,
        BetaControlOperation.CARD_GROUP_DELETE,
        BetaControlOperation.CARD_GROUP_COPY,
        BetaControlOperation.CARD_GROUP_IMPORT,
        BetaControlOperation.CARD_GROUP_EXPORT,
        BetaControlOperation.PLUGIN_LIST,
        BetaControlOperation.PLUGIN_SET_ENABLED,
        BetaControlOperation.PLUGIN_CONTROL_LIST,
        BetaControlOperation.PLUGIN_CONTROL_INVOKE,
    )

    fun apply(
        request: BetaControlRequest,
        controller: MainController?,
    ): Pair<Boolean, String> = runCatching {
        when (request.operation) {
            BetaControlOperation.RESET_STATS -> resetStats(controller)
            BetaControlOperation.STATS_SNAPSHOT -> true to payload(statsMap(statsSnapshot()))
            BetaControlOperation.RESTORE_STATS -> restoreStats(request)
            BetaControlOperation.UPDATE_STATUS -> true to payload(updateStatusMap())
            BetaControlOperation.DOWNLOAD_UPDATE -> downloadUpdate()
            BetaControlOperation.LAUNCH_GAME -> launchGame()
            BetaControlOperation.LAUNCH_PLATFORM -> launchPlatform()
            BetaControlOperation.INJECT_GAME -> injectGame()
            BetaControlOperation.INJECT_STATUS -> true to payload(injectStatusMap())
            BetaControlOperation.CARD_GROUP_LIST -> true to payload(cardGroupList())
            BetaControlOperation.CARD_GROUP_GET,
            BetaControlOperation.CARD_GROUP_EXPORT -> cardGroupGet(request.groupName)
            BetaControlOperation.CARD_GROUP_CREATE -> cardGroupCreate(request, import = false)
            BetaControlOperation.CARD_GROUP_IMPORT -> cardGroupCreate(request, import = true)
            BetaControlOperation.CARD_GROUP_UPDATE -> cardGroupUpdate(request)
            BetaControlOperation.CARD_GROUP_DELETE -> cardGroupDelete(request)
            BetaControlOperation.CARD_GROUP_COPY -> cardGroupCopy(request)
            BetaControlOperation.PLUGIN_LIST -> true to payload(pluginList())
            BetaControlOperation.PLUGIN_SET_ENABLED -> pluginSetEnabled(request)
            BetaControlOperation.PLUGIN_CONTROL_LIST -> pluginControlList(request.pluginId)
            BetaControlOperation.PLUGIN_CONTROL_INVOKE -> pluginControlInvoke(request)
            else -> false to ""
        }
    }.getOrElse { error ->
        log.warn(error) { "BETA_CONTROL_REMAINING_OP_FAILED op=${request.operation}" }
        false to ""
    }

    private fun payload(value: Any?): String =
        Base64.getEncoder().encodeToString(
            mapper.writeValueAsString(value).toByteArray(StandardCharsets.UTF_8),
        )

    // --- Stats backup / reset / restore -----------------------------------

    internal fun statsSnapshot(): BetaControlStatsBackup.Snapshot {
        val daily = DailySummaryService.current()
        return BetaControlStatsBackup.Snapshot(
            warCount = WarEx.warCount,
            winCount = WarEx.winCount,
            playedCount = WarEx.playedCount,
            playedWinCount = WarEx.playedWinCount,
            winStreak = WarEx.winStreak,
            hangingTime = WarEx.hangingTime,
            hangingEXP = WarEx.hangingEXP,
            dailyDate = daily.date.toString(),
            dailyTotalGames = daily.totalGames,
            dailyRealGames = daily.realGames,
            dailyWins = daily.wins,
            dailyPlayDurationMinutes = daily.playDurationMinutes,
            dailyPlayDurationSeconds = daily.playDurationSeconds,
            dailyExperience = daily.experience,
            dailyTimedExperience = daily.timedExperience,
            dailyRecordIds = daily.recordIds.sorted(),
            dailyResetAt = daily.resetAt?.toString().orEmpty(),
        )
    }

    private fun statsMap(snapshot: BetaControlStatsBackup.Snapshot): Map<String, Any?> =
        linkedMapOf(
            "warCount" to snapshot.warCount,
            "winCount" to snapshot.winCount,
            "playedCount" to snapshot.playedCount,
            "playedWinCount" to snapshot.playedWinCount,
            "winStreak" to snapshot.winStreak,
            "hangingTime" to snapshot.hangingTime,
            "hangingEXP" to snapshot.hangingEXP,
            "dailyDate" to snapshot.dailyDate,
            "dailyTotalGames" to snapshot.dailyTotalGames,
            "dailyRealGames" to snapshot.dailyRealGames,
            "dailyWins" to snapshot.dailyWins,
            "dailyPlayDurationMinutes" to snapshot.dailyPlayDurationMinutes,
            "dailyPlayDurationSeconds" to snapshot.dailyPlayDurationSeconds,
            "dailyExperience" to snapshot.dailyExperience,
            "dailyTimedExperience" to snapshot.dailyTimedExperience,
            "dailyRecordIds" to snapshot.dailyRecordIds,
            "dailyResetAt" to snapshot.dailyResetAt,
        )

    /** Backup first: the response payload is the pre-reset snapshot. */
    private fun resetStats(controller: MainController?): Pair<Boolean, String> {
        val backup = statsSnapshot()
        if (BetaControlStatsBackup.validate(backup) != null) return false to ""
        val accepted = controller?.betaControlResetStatistics() == true
        return if (accepted) true to payload(statsMap(backup)) else false to ""
    }

    internal fun parseBackup(backupJsonB64: String): BetaControlStatsBackup.Snapshot? =
        runCatching {
            val json = String(Base64.getDecoder().decode(backupJsonB64), StandardCharsets.UTF_8)
            val root = mapper.readTree(json)
            fun int(name: String) = root.path(name).takeIf { it.isIntegralNumber }?.asInt()
                ?: error("missing $name")
            BetaControlStatsBackup.Snapshot(
                warCount = int("warCount"),
                winCount = int("winCount"),
                playedCount = int("playedCount"),
                playedWinCount = int("playedWinCount"),
                winStreak = int("winStreak"),
                hangingTime = int("hangingTime"),
                hangingEXP = int("hangingEXP"),
                dailyDate = root.path("dailyDate").asText(""),
                dailyTotalGames = int("dailyTotalGames"),
                dailyRealGames = int("dailyRealGames"),
                dailyWins = int("dailyWins"),
                dailyPlayDurationMinutes = int("dailyPlayDurationMinutes"),
                dailyPlayDurationSeconds = root.path("dailyPlayDurationSeconds")
                    .takeIf { it.isIntegralNumber }?.asLong() ?: error("missing seconds"),
                dailyExperience = int("dailyExperience"),
                dailyTimedExperience = int("dailyTimedExperience"),
                dailyRecordIds = root.path("dailyRecordIds")
                    .takeIf { it.isArray }?.map { it.asInt() } ?: emptyList(),
                dailyResetAt = root.path("dailyResetAt").asText(""),
            )
        }.getOrNull()

    private fun restoreStats(request: BetaControlRequest): Pair<Boolean, String> {
        val snapshot = parseBackup(request.backupJsonB64) ?: return false to ""
        if (BetaControlStatsBackup.validate(snapshot) != null) return false to ""
        // Only today's summary may be restored; a stale backup must not
        // rewrite a previous day.
        if (snapshot.dailyDate != DailySummaryService.current().date.toString()) {
            return false to ""
        }
        WarEx.warCount = snapshot.warCount
        WarEx.winCount = snapshot.winCount
        WarEx.playedCount = snapshot.playedCount
        WarEx.playedWinCount = snapshot.playedWinCount
        WarEx.winStreak = snapshot.winStreak
        WarEx.hangingTime = snapshot.hangingTime
        WarEx.hangingEXP = snapshot.hangingEXP
        WarEx.effectiveGameCountProperty.set(snapshot.warCount)
        DailySummaryService.restoreToday(
            DailySummary(
                date = LocalDate.parse(snapshot.dailyDate),
                totalGames = snapshot.dailyTotalGames,
                realGames = snapshot.dailyRealGames,
                wins = snapshot.dailyWins,
                playDurationMinutes = snapshot.dailyPlayDurationMinutes,
                playDurationSeconds = snapshot.dailyPlayDurationSeconds,
                experience = snapshot.dailyExperience,
                timedExperience = snapshot.dailyTimedExperience,
                recordIds = snapshot.dailyRecordIds.toSet(),
                resetAt = snapshot.dailyResetAt.takeIf { it.isNotEmpty() }
                    ?.let(Instant::parse),
            ),
        )
        val restored = statsSnapshot()
        return if (restored == snapshot) {
            true to payload(statsMap(restored))
        } else {
            false to ""
        }
    }

    // --- Update check / fenced download -----------------------------------

    private fun updateStatusMap(): Map<String, Any?> = linkedMapOf(
        "checking" to VersionListener.checking,
        "canUpdate" to VersionListener.canUpdate,
        "downloading" to VersionListener.downloading,
        "updating" to VersionListener.updating,
        "currentVersion" to VersionListener.currentRelease.tagName,
        "latestVersion" to VersionListener.latestRelease?.tagName.orEmpty(),
        "lastCheckResult" to VersionListener.lastCheckResult,
        "lastCheckedAtEpochMs" to VersionListener.lastCheckedAtEpochMs,
        "autoUpdate" to ConfigUtil.getBoolean(ConfigEnum.AUTO_UPDATE),
        "updateDev" to ConfigUtil.getBoolean(ConfigEnum.UPDATE_DEV),
    )

    /**
     * Download only, never execute: the callback deliberately does not
     * call VersionListener.execUpdate. Policy already required confirm.
     */
    private fun downloadUpdate(): Pair<Boolean, String> {
        if (!VersionListener.canUpdate || VersionListener.downloading ||
            VersionListener.latestRelease == null
        ) {
            return false to ""
        }
        VersionListener.asyncDownloadLatestRelease(false, DownloaderParam()) { path ->
            log.info { "BETA_CONTROL_DOWNLOAD_UPDATE_DONE downloaded=${path != null}" }
        }
        return true to payload(updateStatusMap() + ("download" to "started"))
    }

    // --- Developer launch / inject buttons --------------------------------

    private fun launchGame(): Pair<Boolean, String> {
        // Same starter chain as DeveloperSettingsController.launchGame.
        buildStarter {
            platform()
            game()
            injectGame()
        }.start()
        return true to payload(mapOf("launch" to "game", "outcome" to "queued"))
    }

    private fun launchPlatform(): Pair<Boolean, String> {
        buildStarter {
            platform()
            injectPlatform()
        }.start()
        return true to payload(mapOf("launch" to "platform", "outcome" to "queued"))
    }

    private fun injectGame(): Pair<Boolean, String> {
        if (!GameUtil.isAliveOfGame()) return false to ""
        InjectGameStarter(force = true).start()
        return true to payload(mapOf("inject" to "game", "outcome" to "queued"))
    }

    private fun injectStatusMap(): Map<String, Any?> {
        val gamePid = CSystemDll.INSTANCE.findProcessId(GAME_PROGRAM_NAME, true)
        return linkedMapOf(
            "gameAlive" to (gamePid != 0L),
            "gamePid" to gamePid,
            "hsDllLoaded" to (gamePid != 0L &&
                CSystemDll.INSTANCE.isDllLoadedInProcess(gamePid, LIB_HS_FILE.name)),
            "hsBaseDllLoaded" to (gamePid != 0L &&
                CSystemDll.INSTANCE.isDllLoadedInProcess(gamePid, LIB_HS_BASE_FILE.name)),
        )
    }

    // --- Card groups --------------------------------------------------------

    private fun cardGroupSummary(group: CardGroupInfo): Map<String, Any?> = linkedMapOf(
        "name" to group.name,
        "enabled" to group.enabled,
        "cardCount" to group.cards.size,
    )

    private fun cardGroupList(): List<Map<String, Any?>> =
        CardGroupUtil.loadAllCardGroups()
            .sortedBy { it.name }
            .map(::cardGroupSummary)

    private fun cardGroupExportMap(group: CardGroupInfo): Map<String, Any?> = linkedMapOf(
        "name" to group.name,
        "enabled" to group.enabled,
        "cards" to group.cards.map { card ->
            linkedMapOf<String, Any?>(
                "cardId" to card.cardId,
                "dbfId" to card.dbfId,
                "name" to card.name,
                "effectType" to card.effectType.name,
                "playActions" to card.playActions.map { it.name },
                "powerActions" to card.powerActions.map { it.name },
                "weight" to card.weight,
                "powerWeight" to card.powerWeight,
                "changeWeight" to card.changeWeight,
            )
        },
    )

    private fun findCardGroup(name: String): CardGroupInfo? =
        CardGroupUtil.loadAllCardGroups().firstOrNull { it.name == name }

    private fun cardGroupGet(name: String): Pair<Boolean, String> {
        val group = findCardGroup(name) ?: return false to ""
        return true to payload(cardGroupExportMap(group))
    }

    internal fun parseCards(cardsJson: String): List<BetaControlCardGroups.CardEntry>? {
        if (cardsJson.isBlank()) return emptyList()
        return runCatching {
            val root = mapper.readTree(cardsJson)
            require(root.isArray)
            root.map { node ->
                fun strings(field: String): List<String> =
                    node.path(field).takeIf { it.isArray }?.map { it.asText() }
                        ?: emptyList()
                BetaControlCardGroups.CardEntry(
                    cardId = node.path("cardId").asText(""),
                    dbfId = node.path("dbfId").asInt(0),
                    name = node.path("name").asText(""),
                    effectType = node.path("effectType")
                        .asText(CardEffectTypeEnum.UNKNOWN.name),
                    playActions = strings("playActions")
                        .ifEmpty { listOf(CardActionEnum.NO_POINT.name) },
                    powerActions = strings("powerActions"),
                    weight = node.path("weight").asDouble(1.0),
                    powerWeight = node.path("powerWeight").asDouble(1.0),
                    changeWeight = node.path("changeWeight").asDouble(0.0),
                )
            }
        }.getOrNull()
    }

    private fun toCardGroup(
        name: String,
        enabled: Boolean,
        entries: List<BetaControlCardGroups.CardEntry>,
    ): CardGroupInfo = CardGroupInfo(
        name,
        enabled,
        entries.map { entry ->
            CardGroupCard(
                cardId = entry.cardId,
                dbfId = entry.dbfId,
                name = entry.name,
                effectType = CardEffectTypeEnum.valueOf(entry.effectType),
                playActions = entry.playActions.map(CardActionEnum::valueOf),
                powerActions = entry.powerActions.map(CardActionEnum::valueOf),
                weight = entry.weight,
                powerWeight = entry.powerWeight,
                changeWeight = entry.changeWeight,
            )
        },
    )

    private fun saveAndVerify(group: CardGroupInfo): Pair<Boolean, String> {
        CardGroupUtil.saveCardGroup(group)
        CardGroupUtil.applyEnabledCardGroups()
        val reloaded = findCardGroup(group.name) ?: return false to ""
        val ok = reloaded.enabled == group.enabled &&
            reloaded.cards.map { it.cardId } == group.cards.map { it.cardId }
        return if (ok) true to payload(cardGroupExportMap(reloaded)) else false to ""
    }

    private fun cardGroupCreate(
        request: BetaControlRequest,
        import: Boolean,
    ): Pair<Boolean, String> {
        val existing = findCardGroup(request.groupName)
        if (existing != null && !(import && request.overwrite)) return false to ""
        val entries = parseCards(request.cardsJson) ?: return false to ""
        if (BetaControlCardGroups.validateCards(entries) != null) return false to ""
        return saveAndVerify(
            toCardGroup(request.groupName, request.enabled ?: true, entries),
        )
    }

    private fun cardGroupUpdate(request: BetaControlRequest): Pair<Boolean, String> {
        val existing = findCardGroup(request.groupName) ?: return false to ""
        val entries = if (request.cardsJson.isBlank()) {
            existing.cards.map { card ->
                BetaControlCardGroups.CardEntry(
                    card.cardId, card.dbfId, card.name, card.effectType.name,
                    card.playActions.map { it.name },
                    card.powerActions.map { it.name },
                    card.weight, card.powerWeight, card.changeWeight,
                )
            }
        } else {
            parseCards(request.cardsJson) ?: return false to ""
        }
        if (BetaControlCardGroups.validateCards(entries) != null) return false to ""
        val targetName = request.newGroupName.ifEmpty { request.groupName }
        if (targetName != request.groupName && findCardGroup(targetName) != null) {
            return false to ""
        }
        val updated = toCardGroup(
            targetName,
            request.enabled ?: existing.enabled,
            entries,
        )
        val result = saveAndVerify(updated)
        if (!result.first) return result
        if (targetName != request.groupName) {
            if (!CardGroupUtil.deleteCardGroup(request.groupName)) return false to ""
            CardGroupUtil.applyEnabledCardGroups()
        }
        return result
    }

    private fun cardGroupDelete(request: BetaControlRequest): Pair<Boolean, String> {
        val existing = findCardGroup(request.groupName) ?: return false to ""
        val backup = cardGroupExportMap(existing)
        if (!CardGroupUtil.deleteCardGroup(request.groupName)) return false to ""
        CardGroupUtil.applyEnabledCardGroups()
        if (findCardGroup(request.groupName) != null) return false to ""
        // Payload is the deleted group export, so the caller can restore
        // it with CardGroupImport.
        return true to payload(backup)
    }

    private fun cardGroupCopy(request: BetaControlRequest): Pair<Boolean, String> {
        val existing = findCardGroup(request.groupName) ?: return false to ""
        if (findCardGroup(request.newGroupName) != null) return false to ""
        val copy = existing.clone().also { it.name = request.newGroupName }
        return saveAndVerify(copy)
    }

    // --- Plugins ------------------------------------------------------------

    private fun allPluginWrappers(): List<PluginWrapper<*>> =
        (PluginManager.DECK_STRATEGY_PLUGINS.values.flatten() +
            PluginManager.CARD_ACTION_PLUGINS.values.flatten())
            .distinctBy { it.plugin.id() to it.plugin.javaClass.name }

    private fun pluginKind(wrapper: PluginWrapper<*>): String = when (wrapper.plugin) {
        is StrategyPlugin -> "deck-strategy"
        is CardPlugin -> "card-action"
        else -> "other"
    }

    private fun pluginList(): List<Map<String, Any?>> =
        allPluginWrappers()
            .sortedBy { it.plugin.id() }
            .map { wrapper ->
                linkedMapOf<String, Any?>(
                    "id" to wrapper.plugin.id(),
                    "name" to wrapper.plugin.name(),
                    "version" to wrapper.plugin.version(),
                    "author" to wrapper.plugin.author(),
                    "kind" to pluginKind(wrapper),
                    "enabled" to wrapper.isEnabled(),
                    "spiCount" to wrapper.spiInstance.size,
                )
            }

    private fun findPlugin(pluginId: String): PluginWrapper<*>? =
        allPluginWrappers().singleOrNull { it.plugin.id() == pluginId }

    private fun pluginSetEnabled(request: BetaControlRequest): Pair<Boolean, String> {
        val wrapper = findPlugin(request.pluginId) ?: return false to ""
        val enabled = request.enabled ?: return false to ""
        val previous = wrapper.isEnabled()
        // Same persistence as the PluginItem enable checkbox.
        val isDeck = wrapper.plugin is StrategyPlugin
        val disabled = if (isDeck) {
            ConfigExUtil.getDeckPluginDisabled()
        } else {
            ConfigExUtil.getCardPluginDisabled()
        }
        if (enabled) disabled.remove(wrapper.plugin.id()) else disabled.add(wrapper.plugin.id())
        if (isDeck) {
            ConfigExUtil.storeDeckPluginDisabled(disabled.distinct())
        } else {
            ConfigExUtil.storeCardPluginDisabled(disabled.distinct())
        }
        wrapper.setEnabled(enabled)
        val persisted = if (isDeck) {
            ConfigExUtil.getDeckPluginDisabled()
        } else {
            ConfigExUtil.getCardPluginDisabled()
        }
        val ok = wrapper.isEnabled() == enabled &&
            (wrapper.plugin.id() in persisted) == !enabled
        return if (ok) {
            true to payload(
                mapOf(
                    "id" to wrapper.plugin.id(),
                    "enabled" to enabled,
                    "previousEnabled" to previous,
                ),
            )
        } else {
            false to ""
        }
    }

    private fun pluginControlList(pluginId: String): Pair<Boolean, String> {
        val wrapper = findPlugin(pluginId) ?: return false to ""
        val pane = wrapper.plugin.graphicDescription()
        val controls = if (pane == null) {
            emptyList()
        } else {
            BetaControlPluginControls.enumerate(pane).map { (_, info) ->
                linkedMapOf<String, Any?>(
                    "index" to info.index,
                    "path" to info.path,
                    "type" to info.type,
                    "text" to info.text,
                    "id" to info.id,
                    "disabled" to info.disabled,
                    "selected" to info.selected,
                    "invokeKind" to info.invokeKind,
                )
            }
        }
        return true to payload(
            linkedMapOf<String, Any?>(
                "id" to wrapper.plugin.id(),
                "hasGraphicDescription" to (pane != null),
                "controls" to controls,
            ),
        )
    }

    private fun pluginControlInvoke(request: BetaControlRequest): Pair<Boolean, String> {
        val wrapper = findPlugin(request.pluginId) ?: return false to ""
        val pane = wrapper.plugin.graphicDescription() ?: return false to ""
        val enumerated = BetaControlPluginControls.enumerate(pane)
        val (node, info) = enumerated.getOrNull(request.controlIndex ?: return false to "")
            ?: return false to ""
        if (info.invokeKind == "list-only") return false to ""
        val previous = runCatching {
            BetaControlPluginControls.invoke(node, request.controlValue)
        }.getOrElse { return false to "" }
        return true to payload(
            linkedMapOf<String, Any?>(
                "id" to wrapper.plugin.id(),
                "index" to info.index,
                "type" to info.type,
                "text" to info.text,
                "invokeKind" to info.invokeKind,
                "previousSelected" to previous,
                "selected" to BetaControlPluginControls.enumerate(pane)
                    .getOrNull(info.index)?.second?.selected,
            ),
        )
    }
}
