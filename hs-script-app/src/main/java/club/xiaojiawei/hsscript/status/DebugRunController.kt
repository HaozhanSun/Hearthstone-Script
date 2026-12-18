package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscript.enums.ConfigEnum
import club.xiaojiawei.hsscript.listener.WorkTimeListener
import club.xiaojiawei.hsscript.ocr.OcrRuntime
import club.xiaojiawei.hsscript.status.surrender.NeverSurrenderPolicy
import club.xiaojiawei.hsscript.utils.ConfigUtil
import club.xiaojiawei.hsscriptbase.config.EXTRA_THREAD_POOL
import club.xiaojiawei.hsscriptbase.config.log
import club.xiaojiawei.hsscriptbase.const.BuildChannel
import club.xiaojiawei.hsscriptbase.const.BuildInfo
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Application facade for the one-shot debug/test work-time override. */
object DebugRunController {
    const val MAX_DURATION_MILLIS = DebugRunLease.MAX_DURATION_MILLIS
    const val PREARM_PROPERTY = "hs.script.debugrun.prearm"
    private val timestampFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(ZoneOffset.UTC)
    private val metadataLock = Any()
    private var activeRunId: String? = null
    private var hardCapArmedRunId: String? = null
    private var hardCapArmedDeadlineMillis: Long = 0L
    private var startupDefaultHandled = false
    @Volatile
    private var hardCapRefusalReason: String? = null

    private val lease = DebugRunLease(
        schedule = { delayNanos, task ->
            EXTRA_THREAD_POOL.schedule(Runnable { task() }, delayNanos, TimeUnit.NANOSECONDS)
        },
        onExpired = { snapshot ->
            synchronized(metadataLock) {
                logSnapshot("DEBUG_OVERRIDE_EXPIRED", snapshot, "deadline-expired", activeRunId)
                logRuntime("EXPIRED", snapshot, activeRunId)
                activeRunId = null
            }
            WorkTimeListener.onDebugRunExpired()
        },
    )

    init {
        // The diagnostic switch can be enabled after a Debug Run starts. Keep
        // the external hard cap in sync with that live setting transition.
        ConfigUtil.addBooleanChangeListener { key, enabled ->
            if (key == ConfigEnum.NEVER_SURRENDER) {
                onNeverSurrenderSettingChanged(enabled)
            }
        }
    }

    fun enable(reason: String = "toggle-on", durationMillis: Long = MAX_DURATION_MILLIS): DebugRunLease.Snapshot = synchronized(metadataLock) {
        val wasActive = lease.isActiveWithoutExpiring()
        val snapshot = lease.enable(durationMillis.coerceIn(1L, MAX_DURATION_MILLIS))
        if (snapshot.state == DebugRunLease.State.ACTIVE && !wasActive) {
            activeRunId = UUID.randomUUID().toString()
            hardCapRefusalReason = null
        }
        logSnapshot("DEBUG_OVERRIDE_REQUESTED", snapshot, reason, activeRunId)
        if (hardCapRequired() && (hardCapArmedRunId != activeRunId ||
                hardCapArmedDeadlineMillis != snapshot.endEpochMillis)
        ) {
            val armed = armHardCap(snapshot, reason)
            if (DebugRunHardCapSettingPolicy.mustRefuseUncappedRun(true, armed)) {
                return@synchronized refuseUncappedRun(snapshot, "enable:$reason")
            }
        }
        if (!wasActive) {
            logSnapshot("DEBUG_OVERRIDE_ACTIVE", snapshot, reason, activeRunId)
            logRuntime("ACTIVE", snapshot, activeRunId)
        }
        WorkTimeListener.checkWork()
        WorkTimeListener.tryWork()
        snapshot
    }

    /**
     * Arms the one-shot lease before WorkTimeListener is launched.  This is
     * intentionally opt-in and is used by the isolated E2E runner so its
     * first schedule poll cannot create a startup-window lease or emit the
     * ordinary outside-hours path before the DebugRun gate exists.
     *
     * Unlike [enable], this method does not call back into WorkTimeListener:
     * callers invoke it before that listener is started.  The first scheduled
     * poll observes the already-active lease and performs the normal runtime
     * reconciliation and suppression logging.
     */
    fun prearmBeforeScheduleChecks(): Boolean {
        if (System.getProperty(PREARM_PROPERTY) != "true") return false
        synchronized(metadataLock) {
            val wasActive = lease.isActiveWithoutExpiring()
            val snapshot = if (wasActive) lease.snapshot() else lease.enable()
            if (!wasActive) {
                activeRunId = UUID.randomUUID().toString()
                hardCapRefusalReason = null
            }
            if (hardCapRequired() && hardCapArmedRunId != activeRunId) {
                val armed = armHardCap(snapshot, "process-prearm")
                if (DebugRunHardCapSettingPolicy.mustRefuseUncappedRun(true, armed)) {
                    refuseUncappedRun(snapshot, "process-prearm")
                    return false
                }
            }
            if (wasActive) return true
            logSnapshot("DEBUG_OVERRIDE_PREARMED", snapshot, "process-prearm", activeRunId)
            logSnapshot("DEBUG_OVERRIDE_ACTIVE", snapshot, "process-prearm", activeRunId)
            logRuntime("ACTIVE", snapshot, activeRunId)
            return true
        }
    }

    fun disable(reason: String = "toggle-off"): DebugRunLease.Snapshot = synchronized(metadataLock) {
        val runId = activeRunId
        val snapshot = lease.disable()
        DebugRunHardCapSupervisor.cancel(reason)
        logSnapshot("DEBUG_OVERRIDE_DISABLED", snapshot, reason, runId)
        logRuntime("STOPPED", snapshot, runId)
        activeRunId = null
        hardCapArmedRunId = null
        hardCapRefusalReason = null
        WorkTimeListener.checkWork()
        if (!WorkTimeListener.canWork()) WorkTimeListener.working = false
        snapshot
    }

    fun enableDefaultAfterRestart(reason: String = "process-start-default"): DebugRunLease.Snapshot =
        synchronized(metadataLock) {
            if (startupDefaultHandled) return@synchronized lease.snapshot()
            startupDefaultHandled = true
            if (System.getProperty(PREARM_PROPERTY) == "true" && lease.isActiveWithoutExpiring()) {
                val snapshot = lease.snapshot()
                if (hardCapRequired() && hardCapArmedRunId != activeRunId) {
                    val armed = armHardCap(snapshot, "process-prearm-retained")
                    if (DebugRunHardCapSettingPolicy.mustRefuseUncappedRun(true, armed)) {
                        return@synchronized refuseUncappedRun(snapshot, "process-prearm-retained")
                    }
                }
                ConfigUtil.putBoolean(ConfigEnum.DEBUG_RUN_MODE, true)
                log.info { "DEBUG_OVERRIDE_UI_PREARM_RETAINED runId=${activeRunId ?: "unknown"}" }
                return@synchronized snapshot
            }

            val guardianStatePath = System.getProperty("hs.script.guardian-state.path")
                ?.takeIf(String::isNotBlank)
                ?.let(java.nio.file.Path::of)
                ?.toAbsolutePath()
                ?.normalize()
            val deploymentId = System.getProperty("hs.script.deployment.id", "")
            val restartDecision = DebugRunLeaseRestartPolicy.decide(
                previous = DebugRunHardCapSupervisor.readPersistedLease(guardianStatePath),
                currentDeploymentId = deploymentId,
                nowEpochMillis = System.currentTimeMillis(),
            )
            if (restartDecision.action == DebugRunLeaseRestartPolicy.Action.RESTORE_EXISTING) {
                val previous = requireNotNull(restartDecision.lease)
                val recovered = lease.restoreAbsoluteWindow(previous.startEpochMillis, previous.endEpochMillis)
                if (recovered.state != DebugRunLease.State.ACTIVE) {
                    ConfigUtil.putBoolean(ConfigEnum.DEBUG_RUN_MODE, false)
                    log.error {
                        "DEBUG_OVERRIDE_STARTUP_REFUSED reason=previous-lease-expired-during-restore " +
                            "runId=${previous.runId} deploymentId=$deploymentId deadlineEpochMs=${previous.endEpochMillis}"
                    }
                    return@synchronized recovered
                }
                activeRunId = previous.runId
                hardCapRefusalReason = null
                if (hardCapRequired()) {
                    val armed = armHardCap(recovered, "process-restart-preserved-deadline")
                    if (DebugRunHardCapSettingPolicy.mustRefuseUncappedRun(true, armed)) {
                        return@synchronized refuseUncappedRun(recovered, "process-restart-preserved-deadline")
                    }
                }
                ConfigUtil.putBoolean(ConfigEnum.DEBUG_RUN_MODE, true)
                logSnapshot("DEBUG_OVERRIDE_RESTORED", recovered, "process-restart-preserved-deadline", activeRunId)
                logRuntime("ACTIVE", recovered, activeRunId)
                WorkTimeListener.checkWork()
                WorkTimeListener.tryWork()
                return@synchronized recovered
            }
            if (restartDecision.action == DebugRunLeaseRestartPolicy.Action.REFUSE_AUTO_START) {
                val stopped = lease.resetForRestart()
                activeRunId = null
                hardCapArmedRunId = null
                ConfigUtil.putBoolean(ConfigEnum.DEBUG_RUN_MODE, false)
                log.error {
                    "DEBUG_OVERRIDE_STARTUP_REFUSED reason=${restartDecision.reason} " +
                        "deploymentId=$deploymentId runId=${restartDecision.lease?.runId ?: "n/a"} " +
                        "deadlineEpochMs=${restartDecision.lease?.endEpochMillis ?: "n/a"} action=NO_AUTO_REARM"
                }
                return@synchronized stopped
            }

            val snapshot = lease.resetForRestart(defaultEnabled = true)
            activeRunId = UUID.randomUUID().toString()
            hardCapRefusalReason = null
            if (hardCapRequired()) {
                val armed = armHardCap(snapshot, reason)
                if (DebugRunHardCapSettingPolicy.mustRefuseUncappedRun(true, armed)) {
                    return@synchronized refuseUncappedRun(snapshot, "startup-default:$reason")
                }
            }
            ConfigUtil.putBoolean(ConfigEnum.DEBUG_RUN_MODE, true)
            logSnapshot("DEBUG_OVERRIDE_DEFAULT_ACTIVE", snapshot, reason, activeRunId)
            logRuntime("ACTIVE", snapshot, activeRunId)
            WorkTimeListener.checkWork()
            WorkTimeListener.tryWork()
            snapshot
        }

    fun snapshot(): DebugRunLease.Snapshot = lease.snapshot()

    fun isActive(): Boolean = lease.isActiveWithoutExpiring()

    fun hardCapRefusalReason(): String? = hardCapRefusalReason

    fun currentOverrideInfo(): ScheduleOverrideInfo? = synchronized(metadataLock) {
        val snapshot = lease.snapshot()
        if (snapshot.state != DebugRunLease.State.ACTIVE) return@synchronized null
        ScheduleOverrideInfo(
            source = "debug-run",
            runId = activeRunId ?: "unknown",
            deadline = Instant.ofEpochMilli(snapshot.endEpochMillis),
            mode = currentMode(),
            provider = currentProvider(),
        )
    }

    /** A persisted checkbox must never resurrect a live lease after restart. */
    fun resetAfterRestart() {
        synchronized(metadataLock) {
            if (System.getProperty(PREARM_PROPERTY) == "true" && lease.isActiveWithoutExpiring()) {
                log.info { "DEBUG_OVERRIDE_UI_PREARM_RETAINED runId=${activeRunId ?: "unknown"}" }
                return
            }
            DebugRunHardCapSupervisor.cancel("process-restart-no-live-lease")
            hardCapArmedRunId = null
            val snapshot = lease.resetForRestart()
            ConfigUtil.putBoolean(ConfigEnum.DEBUG_RUN_MODE, false)
            logSnapshot("DEBUG_OVERRIDE_DISABLED", snapshot, "process-restart-no-live-lease", activeRunId)
            activeRunId = null
            hardCapRefusalReason = null
        }
    }

    private fun logSnapshot(event: String, snapshot: DebugRunLease.Snapshot, reason: String, runId: String?) {
        val start = if (snapshot.startEpochMillis == 0L) "n/a" else timestampFormatter.format(Instant.ofEpochMilli(snapshot.startEpochMillis))
        val end = if (snapshot.endEpochMillis == 0L) "n/a" else timestampFormatter.format(Instant.ofEpochMilli(snapshot.endEpochMillis))
        log.info {
            "$event source=debug-run runId=${runId ?: "n/a"} start=$start end=$end " +
                "mode=${currentMode()} provider=${currentProvider()} reason=$reason remainingMs=${snapshot.remainingMillis}"
        }
    }

    /** Hard-stop ownership is required for a Beta Never Surrender Debug Run. */
    private fun hardCapRequired(): Boolean =
        BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta" && NeverSurrenderPolicy.enabled()

    private fun armHardCap(snapshot: DebugRunLease.Snapshot, reason: String): Boolean {
        if (!hardCapRequired()) return true
        val runId = activeRunId ?: return false
        val armed = DebugRunHardCapSupervisor.arm(
            snapshot = snapshot,
            runId = runId,
            betaChannel = true,
            neverSurrenderEnabled = true,
            reason = reason,
        )
        if (armed) {
            hardCapArmedRunId = runId
            hardCapArmedDeadlineMillis = snapshot.endEpochMillis
            hardCapRefusalReason = null
        }
        return armed
    }

    private fun onNeverSurrenderSettingChanged(enabled: Boolean) = synchronized(metadataLock) {
        val snapshot = lease.snapshot()
        when (DebugRunHardCapSettingPolicy.action(
            neverSurrenderEnabled = enabled,
            leaseActive = snapshot.state == DebugRunLease.State.ACTIVE,
        )) {
            DebugRunHardCapSettingPolicy.Action.ARM ->
                if (hardCapArmedRunId != activeRunId ||
                    hardCapArmedDeadlineMillis != snapshot.endEpochMillis
                ) {
                    val armed = armHardCap(snapshot, "never-surrender-enabled-during-debug-run")
                    if (DebugRunHardCapSettingPolicy.mustRefuseUncappedRun(true, armed)) {
                        refuseUncappedRun(snapshot, "never-surrender-enabled-during-debug-run")
                    }
                }
            DebugRunHardCapSettingPolicy.Action.NO_OP -> Unit
        }
    }

    /** A refused cap must not leave the Debug Run or automation active without process-stop protection. */
    private fun refuseUncappedRun(snapshot: DebugRunLease.Snapshot, reason: String): DebugRunLease.Snapshot {
        val runId = activeRunId
        val disabled = lease.disable()
        DebugRunHardCapSupervisor.cancel("hard-cap-arm-failed:$reason")
        activeRunId = null
        hardCapArmedRunId = null
        hardCapRefusalReason = "Hard-cap watchdog could not be armed; Debug Run was refused."
        ConfigUtil.putBoolean(ConfigEnum.DEBUG_RUN_MODE, false)
        PauseStatus.setManualPause(true)
        WorkTimeListener.working = false
        logSnapshot("DEBUG_OVERRIDE_REFUSED", disabled, reason, runId)
        log.info { "DEBUG_OVERRIDE_REFUSAL_CONTEXT requestedEndEpochMs=${snapshot.endEpochMillis} activeBeforeRefusal=${snapshot.state}" }
        logRuntime("STOPPED", disabled, runId)
        log.error { "DEBUG_RUN_HARD_CAP_REFUSED reason=$reason runId=${runId ?: "n/a"} action=LEASE_DISABLED pause=MANUAL" }
        WorkTimeListener.checkWork()
        return disabled
    }

    private fun logRuntime(event: String, snapshot: DebugRunLease.Snapshot, runId: String?) {
        log.info {
            "SCHEDULE_RUNTIME timestamp=${Instant.now()} event=$event source=debug-run " +
                "runId=${runId ?: "n/a"} deadline=${if (snapshot.endEpochMillis == 0L) "n/a" else timestampFormatter.format(Instant.ofEpochMilli(snapshot.endEpochMillis))} " +
                "mode=${currentMode()} provider=${currentProvider()} remainingMs=${snapshot.remainingMillis}"
        }
    }

    private fun currentMode(): String = runCatching {
        (Mode.currMode ?: Mode.nextMode)?.name ?: "UNKNOWN"
    }.getOrDefault("UNKNOWN")

    private fun currentProvider(): String = runCatching {
        OcrRuntime.currentProvider().name
    }.getOrDefault("UNKNOWN")
}
