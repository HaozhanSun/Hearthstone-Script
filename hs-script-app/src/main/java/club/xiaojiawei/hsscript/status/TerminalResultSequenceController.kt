package club.xiaojiawei.hsscript.status

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Keeps terminal-page Continue inputs on an independent retry clock while one
 * serial observer classifies the known defeat -> rank-progress -> destination flow.
 */
internal class TerminalResultSequenceController(
    private val observerExecutor: ScheduledExecutorService,
    private val inputExecutor: ScheduledExecutorService,
    initialInputCount: Int,
    private val initialRetryIntervalMillis: Long,
    private val retryIntervalMillis: () -> Long,
    private val observerIntervalMillis: Long,
    private val monitorIntervalMillis: Long,
    private val maxDurationMillis: Long,
    private val observe: () -> ResultScreenObservation,
    private val terminalProofValid: () -> Boolean,
    private val paused: () -> Boolean,
    private val sameGame: () -> Boolean,
    private val dispatchContinue: (Page, Int, plannedIntervalMillis: Long, recordDispatch: () -> Long?) -> DispatchOutcome,
    private val confirmDestination: (ResultScreenObservation) -> Boolean,
    private val onStopped: (reason: String, destinationConfirmed: Boolean) -> Unit,
    private val observeContinueBoundary: (ContinueBoundaryTrace) -> Unit = {},
) {
    enum class Page { DEFEAT, RANK_PROGRESS }

    /** Structured seam for verifying fresh observation-to-input eligibility without dispatching real input. */
    data class ContinueBoundaryTrace(
        val boundary: String,
        val captureAuthorized: Boolean?,
        val continueControlVisible: Boolean?,
        val observationAgeMs: Long?,
        val actionable: Boolean?,
        val scheduled: Boolean?,
        val continueBandVisible: Boolean? = continueControlVisible,
        val continueDispatchAuthorized: Boolean? = continueControlVisible,
    )

    /** Separates an attempted input from the OS input API's dispatch result. */
    data class DispatchOutcome(val attempted: Boolean, val dispatchAccepted: Boolean)

    data class Snapshot(
        val stopped: Boolean,
        val page: Page,
        val inputs: Int,
        val probes: Int,
        val stopReason: String?,
        val lastDispatchAccepted: Boolean?,
    )

    companion object {
        const val MAX_CONTINUE_INPUTS = 4
        const val MAX_OBSERVATIONS = 40
        // Avoid burning the bounded observation episode on repeated fast visual
        // frames before the independent Continue clock reaches its next retry.
        // The fast visual path still returns immediately, without OCR latency.
        const val MIN_OBSERVER_INTERVAL_MS = 1_500L
        /** A wait-only animation frame earns one prompt fresh capture, never an input. */
        const val FRESH_TRANSITION_RECHECK_MS = 50L
        const val DEFAULT_OBSERVER_INTERVAL_MS = MIN_OBSERVER_INTERVAL_MS
        const val DEFAULT_MONITOR_INTERVAL_MS = 50L
        const val DEFAULT_MAX_DURATION_MS = 120_000L
    }

    private val lock = Any()
    private val stopped = AtomicBoolean(false)
    private val destinationDetected = AtomicBoolean(false)
    private val inputCount = AtomicInteger(initialInputCount.coerceAtLeast(0))
    private val probeCount = AtomicInteger(0)
    private val latestObservation = java.util.concurrent.atomic.AtomicReference<ResultScreenObservation?>()
    private val latestObservationAtNanos = java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE)
    private val lastInputAtNanos = java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE)
    private val lastDispatchAccepted = java.util.concurrent.atomic.AtomicReference<Boolean?>()
    private val inputScheduled = AtomicBoolean(false)
    private val scheduledTasks = CopyOnWriteArrayList<ScheduledFuture<*>>()

    @Volatile private var page = Page.DEFEAT
    @Volatile private var stopReason: String? = null
    @Volatile private var plannedIntervalMillis = initialRetryIntervalMillis

    fun start(): List<ScheduledFuture<*>> {
        scheduleObserver()
        scheduleEligibilityMonitor()
        scheduledTasks += inputExecutor.schedule({ stop("episode-deadline", destinationConfirmed = false) }, maxDurationMillis, TimeUnit.MILLISECONDS)
        return scheduledTasks.toList()
    }

    fun snapshot(): Snapshot = Snapshot(stopped.get(), page, inputCount.get(), probeCount.get(), stopReason, lastDispatchAccepted.get())

    fun cancel(reason: String) = stop(reason, destinationConfirmed = false)

    private fun scheduleObserver() {
        scheduleObserverAfter(25L)
    }

    private fun scheduleObserverAfter(delayMillis: Long) {
        if (stopped.get()) return
        val task = observerExecutor.schedule({
            observeOnce()
            if (!stopped.get()) {
                val waitOnlyTransition = latestObservation.get()?.ocrSkippedForFreshTransition == true
                scheduleObserverAfter(
                    if (waitOnlyTransition) FRESH_TRANSITION_RECHECK_MS
                    else observerIntervalMillis.coerceAtLeast(MIN_OBSERVER_INTERVAL_MS),
                )
            }
        }, delayMillis.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        scheduledTasks += task
    }

    private fun scheduleEligibilityMonitor() {
        scheduledTasks += inputExecutor.scheduleWithFixedDelay(
            {
                when {
                    paused() -> stop("paused", destinationConfirmed = false)
                    !sameGame() -> stop("new-game-detected", destinationConfirmed = false)
                    !terminalProofValid() -> stop("terminal-proof-invalid", destinationConfirmed = false)
                }
            },
            10L,
            monitorIntervalMillis,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun observeOnce() {
        if (stopped.get()) return
        when {
            paused() -> return stop("paused", destinationConfirmed = false)
            !sameGame() -> return stop("new-game-detected", destinationConfirmed = false)
            !terminalProofValid() -> return stop("terminal-proof-invalid", destinationConfirmed = false)
        }
        if (probeCount.incrementAndGet() > MAX_OBSERVATIONS) {
            return stop("observation-budget-exhausted", destinationConfirmed = false)
        }
        val observation = runCatching(observe).getOrElse { error ->
            observeContinueBoundary(ContinueBoundaryTrace(
                boundary = "observer-failed:${error.javaClass.simpleName}",
                captureAuthorized = null,
                continueControlVisible = null,
                observationAgeMs = null,
                actionable = false,
                scheduled = false,
            ))
            return
        }
        if (stopped.get()) return
        latestObservation.set(observation)
        latestObservationAtNanos.set(observation.capturedAtNanos)
        if (TerminalResultMenuOverlayPolicy.shouldBlockContinue(observation)) {
            System.getLogger(TerminalResultSequenceController::class.java.name).log(
                System.Logger.Level.INFO,
                "TERMINAL_RESULT_MENU_BLOCKED reason=continue-control-not-freshly-visible action=NO_INPUT",
            )
            return
        }
        if (observation.gameMenuOverlayVisible) {
            System.getLogger(TerminalResultSequenceController::class.java.name).log(
                System.Logger.Level.INFO,
                "TERMINAL_RESULT_MENU_CONTINUE action=FRESH_VISIBLE_CONTINUE_BUTTON_CLICK input=BOUNDED",
            )
        }
        // Destination veto uses raw pixel evidence; dispatch below uses the
        // observer's separate authorization bit.
        val resultPageEvidenceVisible = observation.resultVisible == true ||
            observation.rankProgressVisible || observation.continueBandVisible
        val destinationConfirmed = FreshPostResultDestinationPolicy.isConfirmed(
            observation.destinationScreen,
            observation.destinationConfidence,
            observation.captureAuthorized,
            resultPageEvidenceVisible = resultPageEvidenceVisible,
        )
        if (destinationConfirmed) {
            destinationDetected.set(true)
            val confirmed = runCatching { confirmDestination(observation) }.getOrDefault(false)
            return stop(
                if (confirmed) "destination-confirmed" else "destination-observed-unconfirmed",
                destinationConfirmed = confirmed,
            )
        }
        if (!observation.destinationScreen.isNullOrBlank() && !resultPageEvidenceVisible) {
            destinationDetected.set(true)
            return stop("positive-destination-unconfirmed", destinationConfirmed = false)
        }
        when {
            observation.rankProgressVisible -> page = Page.RANK_PROGRESS
            observation.resultVisible == true -> page = Page.DEFEAT
            // UNKNOWN keeps the known two-page sequence eligible. The timer is
            // authorized by terminal proof, not by OCR completing on time.
        }
        val lastInputAt = lastInputAtNanos.get()
        val now = System.nanoTime()
        val actionable = TerminalResultSequenceTimingPolicy.actionable(observation, lastInputAt, now)
        if (observation.continueBandVisible) {
            val scheduled = actionable && scheduleInput(0L, plannedIntervalMillis)
            observeContinueBoundary(ContinueBoundaryTrace(
                boundary = if (observation.continueDispatchAuthorized) {
                    "observer-eligibility"
                } else {
                    "observer-band-unauthorized"
                },
                captureAuthorized = observation.captureAuthorized,
                continueControlVisible = observation.continueControlVisible,
                observationAgeMs = TimeUnit.NANOSECONDS.toMillis(now - observation.capturedAtNanos),
                actionable = actionable,
                scheduled = scheduled,
                continueBandVisible = observation.continueBandVisible,
                continueDispatchAuthorized = observation.continueDispatchAuthorized,
            ))
        }
    }

    private fun scheduleInput(delayMillis: Long, plannedMillis: Long = delayMillis): Boolean {
        if (stopped.get() || inputCount.get() >= MAX_CONTINUE_INPUTS || !inputScheduled.compareAndSet(false, true)) return false
        plannedIntervalMillis = plannedMillis
        val task = inputExecutor.schedule({
            inputScheduled.set(false)
            dispatchNext()
        }, delayMillis.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        scheduledTasks += task
        if (stopped.get()) task.cancel(false)
        return !task.isCancelled
    }

    private fun dispatchNext() {
        if (stopped.get() || destinationDetected.get()) return
        when {
            paused() -> return stop("paused", destinationConfirmed = false)
            !sameGame() -> return stop("new-game-detected", destinationConfirmed = false)
            !terminalProofValid() -> return stop("terminal-proof-invalid", destinationConfirmed = false)
        }
        val attempt = synchronized(lock) {
            if (stopped.get() || destinationDetected.get()) return
            val next = inputCount.get() + 1
            if (next > MAX_CONTINUE_INPUTS) return
            next
        }
        val observed = latestObservation.get()
        val lastInputAt = lastInputAtNanos.get()
        // After authoritative same-game terminal proof, a fresh authorized
        // frame with the calibrated Continue band is enough to retry the
        // result transition even when OCR cannot name a victory variant.
        // This is deliberately narrower than accepting UNKNOWN pixels alone:
        // the lower-center control must be visibly present in this frame.
        if (!TerminalResultSequenceTimingPolicy.actionable(observed, lastInputAt, System.nanoTime())) {
            if (observed?.continueBandVisible == true) observeContinueBoundary(ContinueBoundaryTrace(
                boundary = "input-recheck-rejected",
                captureAuthorized = observed.captureAuthorized,
                continueControlVisible = observed.continueControlVisible,
                observationAgeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - observed.capturedAtNanos),
                actionable = false,
                scheduled = false,
                continueBandVisible = observed.continueBandVisible,
                continueDispatchAuthorized = observed.continueDispatchAuthorized,
            ))
            // Only a fresh authorized capture with the calibrated visible
            // Continue control can trigger an input. The next observer event
            // will reconsider; timer expiry never grants click authority.
            return
        }
        if (observed?.continueBandVisible == true) observeContinueBoundary(ContinueBoundaryTrace(
            boundary = "input-recheck-accepted",
            captureAuthorized = observed.captureAuthorized,
            continueControlVisible = observed.continueControlVisible,
            observationAgeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - observed.capturedAtNanos),
            actionable = true,
            scheduled = true,
            continueBandVisible = observed.continueBandVisible,
            continueDispatchAuthorized = observed.continueDispatchAuthorized,
        ))
        when {
            stopped.get() || destinationDetected.get() -> return
            paused() -> return stop("paused", destinationConfirmed = false)
            !sameGame() -> return stop("new-game-detected", destinationConfirmed = false)
            !terminalProofValid() -> return stop("terminal-proof-invalid", destinationConfirmed = false)
        }
        val targetPage = if (observed?.rankProgressVisible == true) Page.RANK_PROGRESS else Page.DEFEAT
        val dispatchStartedAtNanos = System.nanoTime()
        var markedDispatchAtNanos: Long? = null
        var dispatchGapMillis: Long? = null
        val outcome = runCatching {
            dispatchContinue(targetPage, attempt, plannedIntervalMillis) {
                val now = System.nanoTime()
                dispatchGapMillis = markedDispatchAtNanos?.let {
                    TimeUnit.NANOSECONDS.toMillis(now - it)
                }
                markedDispatchAtNanos = now
                dispatchGapMillis
            }
        }.getOrDefault(DispatchOutcome(attempted = false, dispatchAccepted = false))
        if (!outcome.attempted) return stop("continue-dispatch-failed", destinationConfirmed = false)
        val actualDispatchAt = markedDispatchAtNanos ?: dispatchStartedAtNanos
        lastInputAtNanos.set(actualDispatchAt)
        lastDispatchAccepted.set(outcome.dispatchAccepted)
        synchronized(lock) {
            if (stopped.get() || destinationDetected.get()) return
            inputCount.set(attempt)
            page = targetPage
        }
        if (attempt < MAX_CONTINUE_INPUTS) {
            plannedIntervalMillis = TerminalResultSequenceTimingPolicy.retryInterval(retryIntervalMillis())
        }
    }

    private fun stop(reason: String, destinationConfirmed: Boolean) {
        if (!stopped.compareAndSet(false, true)) return
        stopReason = reason
        scheduledTasks.forEach { it.cancel(false) }
        inputExecutor.shutdownNow()
        runCatching { onStopped(reason, destinationConfirmed) }
    }
}

internal object TerminalResultMenuOverlayPolicy {
    fun shouldBlockContinue(observation: ResultScreenObservation): Boolean =
        observation.gameMenuOverlayVisible &&
            (!observation.captureAuthorized || !observation.continueControlVisible ||
                !observation.continueDispatchAuthorized || observation.resultVisible == false)
}
