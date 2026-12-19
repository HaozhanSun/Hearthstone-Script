package club.xiaojiawei.hsscript.utils

import club.xiaojiawei.hsscript.bean.isDiscoverCardThread
import club.xiaojiawei.hsscript.bean.single.WarEx
import club.xiaojiawei.hsscript.config.DRIVER_LOCK
import club.xiaojiawei.hsscript.dll.CSystemDll
import club.xiaojiawei.hsscript.dll.Win32ProcessImagePath
import club.xiaojiawei.hsscript.dll.User32ExDll
import club.xiaojiawei.hsscript.dll.User32RawDll
import club.xiaojiawei.hsscript.dll.User32PostMessageDll
import club.xiaojiawei.hsscript.enums.ConfigEnum
import club.xiaojiawei.hsscript.enums.MouseControlModeEnum
import club.xiaojiawei.hsscript.listener.WorkTimeListener
import club.xiaojiawei.hsscript.listener.log.PowerLogListener
import club.xiaojiawei.hsscript.status.Mode
import club.xiaojiawei.hsscript.status.ActionDispatchGate
import club.xiaojiawei.hsscript.status.GameWindowReadiness
import club.xiaojiawei.hsscript.status.EventQuestOverlayRecoveryContextPolicy
import club.xiaojiawei.hsscript.status.LifecycleTrace
import club.xiaojiawei.hsscript.status.PauseStatus
import club.xiaojiawei.hsscript.status.ScriptStatus
import club.xiaojiawei.hsscript.status.StartupInputReadiness
import club.xiaojiawei.hsscript.status.SeasonRankAwardRecoveryPolicy
import club.xiaojiawei.hsscript.status.StartupModeEntryDispatchPolicy
import club.xiaojiawei.hsscript.status.BetaStartupResultConfirmationPolicy
import club.xiaojiawei.hsscriptbase.const.BuildChannel
import club.xiaojiawei.hsscriptbase.const.BuildInfo
import club.xiaojiawei.hsscriptbase.util.DiagnosticLogChannelPolicy
import club.xiaojiawei.hsscript.status.StartupNoticeRecoveryPolicy
import club.xiaojiawei.hsscript.status.StartupQuestOverlayDismissAuthorization
import club.xiaojiawei.hsscript.status.StartupQuestOverlayDismissPermitStore
import club.xiaojiawei.hsscript.status.StartupQuestOverlayDismissPolicy
import club.xiaojiawei.hsscript.status.StartupQuestOverlayRecoveryFence
import club.xiaojiawei.hsscript.status.ScreenStateRecovery
import club.xiaojiawei.hsscript.status.ResultCapturePhaseTrace
import club.xiaojiawei.hsscript.utils.GameUtil
import club.xiaojiawei.hsscript.status.surrender.MandatoryRankSurrenderGuard
import club.xiaojiawei.hsscriptbase.config.log
import club.xiaojiawei.hsscriptbase.enums.ModeEnum
import club.xiaojiawei.hsscriptbase.util.RandomUtil
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.platform.win32.WinUser.SW_RESTORE
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.ptr.IntByReference
import java.awt.Robot
import java.awt.MouseInfo
import java.awt.event.InputEvent
import java.awt.Point
import java.util.concurrent.Executors
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 鼠标工具类
 * @author 肖嘉威
 * @date 2022/11/24 11:18
 */
object MouseUtil {

    private inline fun logRoutineE2eInput(crossinline message: () -> String) {
        if (DiagnosticLogChannelPolicy.betaNoiseReductionEnabled(BuildInfo.RELEASE_CHANNEL)) {
            log.debug { message() }
        } else {
            log.info { message() }
        }
    }

    // A SetForegroundWindow request can be rejected while another process
    // owns the foreground lock. A bounded topmost -> normal z-order pulse is
    // a safer recovery than sending Robot input to the unrelated foreground
    // window. The handles are the documented Win32 HWND_TOPMOST/NOTOPMOST
    // sentinels; the window is returned to its normal non-topmost state.
    private val HWND_TOPMOST = Pointer.createConstant(-1L)
    private val HWND_NOTOPMOST = Pointer.createConstant(-2L)
    private val HWND_BOTTOM = Pointer.createConstant(1L)
    private const val SWP_NOSIZE = 0x0001
    private const val SWP_NOMOVE = 0x0002
    private const val SWP_SHOWWINDOW = 0x0040
    private const val GWL_EXSTYLE = -20
    private const val WS_EX_TOPMOST = 0x00000008

    internal data class RecoveryForegroundResult<T>(
        val foregroundConfirmed: Boolean,
        val value: T?,
    )

    private fun e2eInputEnabled(): Boolean =
        System.getProperty("hs.script.e2e.real-input") == "true" ||
            System.getProperty("hs.script.safe-native") == "true"

    /**
     * Java AWT Robot is useful as a safe fallback, but Hearthstone may ignore
     * its desktop events when the client and JVM have different input
     * integrity/focus state.  The supervised E2E runner can opt into the
     * project's native click path, which is the same path used by normal
     * gameplay, while keeping Robot as the default safe path.
     */
    private fun e2eNativeClickEnabled(): Boolean =
        System.getProperty("hs.script.e2e.native-click") == "true"

    private fun hwndIsValid(hwnd: HWND?): Boolean =
        hwnd != null && User32.INSTANCE.IsWindow(hwnd)

    /**
     * AWT Robot crosses into native desktop input.  Creating and using a new
     * Robot for every click made the E2E run vulnerable to a native call that
     * never returned (the last observed process disappearance stopped between
     * CLICK_ATTEMPT and ROBOT_SENT).  Keep one Robot on one dedicated thread,
     * bound the call.  The E2E harness deliberately avoids the native DLL
     * fallback because a native helper failure can terminate the JVM without
     * running any Java shutdown hook.
     */
    private val e2eRobotExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "E2E Robot Input").apply {
            isDaemon = true
            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { thread, error ->
                log.error(error) { "E2E_INPUT_ROBOT_THREAD_FAILED thread=${thread.name}" }
            }
        }
    }

    private val e2eRobotLock = Any()
    private val e2eRobot: Robot by lazy { Robot() }

    /**
     * Robot sends input to the foreground window.  The script window can stay
     * above Hearthstone while the game is loading, so a successful Robot
     * mousePress is not enough evidence that Hearthstone received the click.
     * Restore/activate the game immediately before each E2E click and keep
     * the result in the trace so focus failures are distinguishable from bad
     * coordinates.
     */
    private fun focusE2EWindow(
        hwnd: HWND,
        allowE2EWindowRefresh: Boolean = true,
        recovery: Boolean = false,
    ): Boolean = runCatching {
        // Keep the already-validated game HWND on the normal click path.
        // Re-discovering the window before every click can enter the platform
        // discovery path while Hearthstone is transitioning screens. That
        // blocks the single Robot worker long enough for its caller timeout,
        // which strands the queued E2E clicks and makes a turn appear stuck.
        // Refresh only when the cached HWND is actually invalid; recovery and
        // the next state observation will then acquire the replacement handle.
        if (!User32.INSTANCE.IsWindow(hwnd)) {
            // A manual or recovery restart replaces the Unity window and
            // leaves the old handle unusable. Refresh the one focus request
            // against the newly discovered live window before failing closed.
            if (allowE2EWindowRefresh) {
                val refreshed = GameUtil.findGameHWND()
                if (refreshed != null &&
                    Pointer.nativeValue(refreshed.pointer) != Pointer.nativeValue(hwnd.pointer) &&
                    User32.INSTANCE.IsWindow(refreshed)
                ) {
                    ScriptStatus.gameHWND = refreshed
                    logRoutineE2eInput {
                        "E2E_INPUT_WINDOW_REFRESH old=$hwnd refreshed=$refreshed " +
                            "reason=invalid-window-before-input"
                    }
                    return@runCatching focusE2EWindow(
                        refreshed,
                        allowE2EWindowRefresh = false,
                        recovery = recovery,
                    )
                }
            }
            log.warn { "E2E_INPUT_ROBOT_FOREGROUND_UNAVAILABLE hwnd=$hwnd reason=invalid-window" }
            return@runCatching false
        }

        User32.INSTANCE.ShowWindow(hwnd, SW_RESTORE)

        // Windows can reject SetForegroundWindow when the caller and the
        // current foreground window belong to different input queues. The
        // normal path keeps the old short confirmation window. Recovery gets
        // a bounded, focus-first retry sequence because a missed recovery
        // click leaves the state machine stuck and was previously converted
        // into a permanent STOP_UNTIL_STATE_CHANGE state.
        val maxAttempts = if (recovery) 8 else E2EInputRecoveryPolicy.MAX_FOREGROUND_ATTEMPTS
        var focused = false
        var lastActual: HWND? = null
        var lastRequested = false
        var lastForegroundThread = 0
        var lastAttached = false
        for (attempt in 0 until maxAttempts) {
            // Do this before every recovery attempt, not only after a failed
            // attempt. A visible always-on-top overlay can otherwise remain
            // above Hearthstone even while GetForegroundWindow reports the
            // correct process.
            if (recovery) forceForegroundZOrder(hwnd)
            val foreground = User32.INSTANCE.GetForegroundWindow()
            val currentThread = Kernel32.INSTANCE.GetCurrentThreadId()
            val foregroundThread = foreground?.let { User32.INSTANCE.GetWindowThreadProcessId(it, null) } ?: 0
            val targetThread = User32.INSTANCE.GetWindowThreadProcessId(hwnd, null)
            val attachedForeground = foregroundThread != 0 &&
                foregroundThread != currentThread &&
                User32.INSTANCE.AttachThreadInput(
                    WinDef.DWORD(currentThread.toLong()),
                    WinDef.DWORD(foregroundThread.toLong()),
                    true,
                )
            val attachedTarget = targetThread != 0 &&
                targetThread != currentThread &&
                targetThread != foregroundThread &&
                User32.INSTANCE.AttachThreadInput(
                    WinDef.DWORD(currentThread.toLong()),
                    WinDef.DWORD(targetThread.toLong()),
                    true,
                )
            try {
                User32.INSTANCE.BringWindowToTop(hwnd)
                User32.INSTANCE.SetFocus(hwnd)
                lastRequested = User32.INSTANCE.SetForegroundWindow(hwnd)
                SystemUtil.delay(if (recovery) 100 else 35)
                lastActual = User32.INSTANCE.GetForegroundWindow()
                focused = isVisibleForegroundOfTarget(hwnd, lastActual)
                lastForegroundThread = foregroundThread
                lastAttached = attachedForeground || attachedTarget
                if (focused) break
            } finally {
                if (attachedTarget) {
                    User32.INSTANCE.AttachThreadInput(
                        WinDef.DWORD(currentThread.toLong()),
                        WinDef.DWORD(targetThread.toLong()),
                        false,
                    )
                }
                if (attachedForeground) {
                    User32.INSTANCE.AttachThreadInput(
                        WinDef.DWORD(currentThread.toLong()),
                        WinDef.DWORD(foregroundThread.toLong()),
                        false,
                    )
                }
            }
            if (!focused && attempt + 1 < maxAttempts) {
                log.warn {
                    "E2E_INPUT_FOREGROUND_RETRY hwnd=$hwnd " +
                        "attempt=${attempt + 1}/$maxAttempts reason=foreground-mismatch"
                }
                forceForegroundZOrder(hwnd)
                SystemUtil.delay(if (recovery) 150 else E2EInputRecoveryPolicy.RETRY_DELAY_MS)
            }
        }
        val actual = lastActual
        val exact = actual != null &&
            Pointer.nativeValue(actual.pointer) == Pointer.nativeValue(hwnd.pointer)
        val targetPid = windowProcessId(hwnd)
        val foregroundPid = actual?.let(::windowProcessId) ?: 0
        logRoutineE2eInput {
            "E2E_INPUT_ROBOT_FOREGROUND_RESULT hwnd=$hwnd requested=$lastRequested " +
                "focused=$focused actual=$actual exact=$exact " +
                "targetVisible=${User32.INSTANCE.IsWindowVisible(hwnd)} " +
                "foregroundVisible=${actual?.let(User32.INSTANCE::IsWindowVisible) ?: false} " +
                "targetPid=$targetPid foregroundPid=$foregroundPid " +
                "foregroundThread=$lastForegroundThread attached=$lastAttached " +
                "recovery=$recovery attempts=$maxAttempts"
        }
        focused
    }.getOrElse { error ->
        if (error is InterruptedException) {
            // A phase transition can cancel the focus delay while the click
            // target is already stale. Preserve cancellation without adding
            // an exception stack trace to an otherwise healthy E2E run.
            Thread.currentThread().interrupt()
            log.info { "E2E_INPUT_ROBOT_FOREGROUND_INTERRUPTED hwnd=$hwnd" }
        } else {
            log.warn(error) { "E2E_INPUT_ROBOT_FOREGROUND_FAILED hwnd=$hwnd" }
        }
        false
    }

    /**
     * Hold Hearthstone above every other top-level window while a recovery
     * screenshot is taken. The previous implementation confirmed focus and
     * immediately released z-order, which allowed Kodi/Codex/another
     * always-on-top window to become the pixels seen by Robot.
     */
    internal fun <T> withRecoveryForeground(
        hwnd: HWND?,
        captureLockWaitMillis: Long = 0L,
        block: () -> T?,
    ): RecoveryForegroundResult<T> {
        val requestedTarget = hwnd ?: return RecoveryForegroundResult(false, null)
        val processId = GameUtil.findGameProcessIdForDiagnostics()?.toInt()
            ?: return RecoveryForegroundResult(false, null)
        var lockWaitStarted = ResultCapturePhaseTrace.start()
        val coordinated = try {
            StartupModeEntryDispatchPolicy.withRecoveryCapture(
                processId,
                requestedTarget.toString(),
                waitMillis = captureLockWaitMillis,
            ) {
                ResultCapturePhaseTrace.finish(ResultCapturePhaseTrace.Phase.LOCK_WAIT, lockWaitStarted)
                lockWaitStarted = 0L
                withRecoveryForegroundUnlocked(requestedTarget, block)
            }
        } finally {
            ResultCapturePhaseTrace.finish(ResultCapturePhaseTrace.Phase.LOCK_WAIT, lockWaitStarted)
        }
        if (coordinated == null) {
            log.info {
                "E2E_RECOVERY_FOREGROUND_SKIPPED reason=focus-transaction-busy " +
                    "pid=$processId hwnd=$requestedTarget"
            }
            return RecoveryForegroundResult(false, null)
        }
        return coordinated
    }

    private fun <T> withRecoveryForegroundUnlocked(
        requestedTarget: HWND,
        block: () -> T?,
    ): RecoveryForegroundResult<T> {
        if (!forceFocusWindowForRecovery(requestedTarget)) {
            log.warn { "E2E_RECOVERY_FOREGROUND_HOLD_SKIPPED hwnd=$requestedTarget reason=focus-unconfirmed" }
            return RecoveryForegroundResult(false, null)
        }

        // forceFocusWindowForRecovery may replace a startup coordinate
        // sentinel (const@0x1) after the real Hearthstone window appears.
        // Use the refreshed handle for z-order, readiness, and capture; using
        // the original argument here was the reason the logs could report a
        // successful focus while the capture layer still targeted the stale
        // fallback window.
        val target = ScriptStatus.gameHWND
            ?.takeIf { User32.INSTANCE.IsWindow(it) }
            ?: requestedTarget
        if (target != requestedTarget) {
            log.info {
                "E2E_RECOVERY_FOREGROUND_TARGET_REFRESH old=$requestedTarget " +
                    "new=$target reason=focus-refresh"
            }
        }

        val wasTopmost = (User32.INSTANCE.GetWindowLong(target, GWL_EXSTYLE) and WS_EX_TOPMOST) != 0
        val flags = SWP_NOMOVE or SWP_NOSIZE or SWP_SHOWWINDOW
        val heldTopmost = setTopmostAndVerify(target, flags)
        val heldStyleTopmost = isTopmost(target)
        User32.INSTANCE.BringWindowToTop(target)
        // ForegroundWindow/foreground PID can become correct before DWM has
        // composed the new z-order. Robot captures pixels, not window
        // metadata, so re-activate and give the compositor a settling window
        // before allowing capture.
        User32ExDll.INSTANCE.SetActiveWindow(target)
        User32.INSTANCE.SetForegroundWindow(target)
        val confirmed = ResultCapturePhaseTrace.measure(ResultCapturePhaseTrace.Phase.FOREGROUND_SETTLE) {
            val visible = awaitVisibleForeground(target, "capture-hold")
            if (visible) {
                SystemUtil.delay(400)
                User32.INSTANCE.BringWindowToTop(target)
                User32ExDll.INSTANCE.SetActiveWindow(target)
                User32.INSTANCE.SetForegroundWindow(target)
                SystemUtil.delay(150)
            }
            visible
        }
        log.info {
            "E2E_RECOVERY_FOREGROUND_HOLD hwnd=$target heldTopmost=$heldTopmost " +
                "styleTopmost=$heldStyleTopmost " +
                "confirmed=$confirmed settled=${confirmed} wasTopmost=$wasTopmost " +
                "targetPid=${windowProcessId(target)} settleMs=550"
        }
        if (!confirmed) {
            ResultCapturePhaseTrace.measure(ResultCapturePhaseTrace.Phase.FOREGROUND_RELEASE) {
                if (!wasTopmost) setWindowPosRaw(target, HWND_NOTOPMOST, flags)
            }
            return RecoveryForegroundResult(false, null)
        }

        return try {
            RecoveryForegroundResult(true, block())
        } finally {
            ResultCapturePhaseTrace.measure(ResultCapturePhaseTrace.Phase.FOREGROUND_RELEASE) {
                if (!wasTopmost) {
                    setWindowPosRaw(target, HWND_NOTOPMOST, flags)
                }
            }
            log.info { "E2E_RECOVERY_FOREGROUND_RELEASE hwnd=$target restoredTopmost=${wasTopmost}" }
        }
    }

    private fun awaitVisibleForeground(hwnd: HWND, reason: String): Boolean {
        repeat(12) { attempt ->
            val foreground = User32.INSTANCE.GetForegroundWindow()
            if (isVisibleForegroundOfTarget(hwnd, foreground)) return true
            if (attempt < 11) SystemUtil.delay(50)
        }
        val actual = User32.INSTANCE.GetForegroundWindow()
        log.warn {
            "E2E_RECOVERY_FOREGROUND_UNCONFIRMED hwnd=$hwnd reason=$reason actual=$actual " +
                "targetPid=${windowProcessId(hwnd)} foregroundPid=${actual?.let(::windowProcessId) ?: 0}"
        }
        return false
    }

    private fun forceForegroundZOrder(hwnd: HWND) {
        runCatching {
            val flags = SWP_NOMOVE or SWP_NOSIZE or SWP_SHOWWINDOW
            val raised = setTopmostAndVerify(hwnd, flags)
            val restored = setWindowPosRaw(hwnd, HWND_NOTOPMOST, flags)
            User32.INSTANCE.BringWindowToTop(hwnd)
            logRoutineE2eInput {
                "E2E_INPUT_FOREGROUND_FORCE hwnd=$hwnd raised=$raised " +
                    "styleTopmost=${isTopmost(hwnd)} restored=$restored"
            }
        }.onFailure { error ->
            log.warn(error) {
                "E2E_INPUT_FOREGROUND_FORCE_FAILED hwnd=$hwnd error=${error.javaClass.simpleName}"
            }
        }
    }

    private fun setWindowPosRaw(hwnd: HWND, insertAfter: Pointer, flags: Int): Boolean =
        User32RawDll.INSTANCE.SetWindowPos(hwnd.pointer, insertAfter, 0, 0, 0, 0, flags)

    private fun isTopmost(hwnd: HWND): Boolean =
        (User32.INSTANCE.GetWindowLong(hwnd, GWL_EXSTYLE) and WS_EX_TOPMOST) != 0

    private fun setTopmostAndVerify(hwnd: HWND, flags: Int): Boolean {
        var returned = false
        repeat(3) { attempt ->
            returned = setWindowPosRaw(hwnd, HWND_TOPMOST, flags)
            val observed = isTopmost(hwnd)
            if (observed) return true
            // Break a stale z-order relationship before retrying the sentinel
            // operation. This is harmless for a non-topmost game window and
            // makes the recovery path deterministic when another overlay owns
            // the z-order slot.
            if (attempt < 2) {
                setWindowPosRaw(hwnd, HWND_BOTTOM, flags)
                SystemUtil.delay(40)
            }
        }
        return returned && isTopmost(hwnd)
    }

    /**
     * Focus the game before a keyboard fallback. Keyboard events are sent to
     * the real foreground window, so calling Robot.keyPress without this
     * check can silently deliver Return to the script UI or another app.
     */
    internal fun focusWindowForInput(hwnd: HWND?): Boolean =
        hwnd?.let(::focusE2EWindow) ?: false

    /**
     * Recovery must own the foreground before it captures or sends a click.
     * This is intentionally separate from the normal short input gate so a
     * transient foreground-lock failure cannot disable recovery permanently.
     */
    internal fun forceFocusWindowForRecovery(hwnd: HWND?): Boolean =
        hwnd?.let { focusE2EWindow(it, recovery = true) } ?: false

    /**
     * Send Enter through the same real desktop input path as recovery clicks.
     * AWT Robot can report a successful key event while a full-screen Unity
     * client does not consume it; keep the fallback target explicit and
     * observable for stale result pages.
     */
    internal fun pressEnterForRecovery(
        terminalCleanupCapability: MandatoryRankSurrenderGuard.TerminalCleanupCapability? = null,
    ): Boolean {
        val dispatchAction = if (terminalCleanupCapability == null) "recovery.enter" else "terminal-result.dismiss"
        if (!ActionDispatchGate.allow(dispatchAction, terminalCleanupCapability = terminalCleanupCapability)) return false
        if (!e2eInputEnabled()) {
            SystemUtil.sendKey(java.awt.event.KeyEvent.VK_ENTER)
            return true
        }
        val hwnd = ScriptStatus.gameHWND ?: run {
            log.warn { "E2E_RECOVERY_KEY_SKIPPED key=ENTER reason=game-window-missing" }
            return false
        }
        if (!hwndIsValid(hwnd) || !WorkTimeListener.working || PauseStatus.isPause) {
            log.warn {
                "E2E_RECOVERY_KEY_SKIPPED key=ENTER hwnd=$hwnd " +
                    "valid=${hwndIsValid(hwnd)} working=${WorkTimeListener.working} paused=${PauseStatus.isPause}"
            }
            return false
        }
        val lockAcquired = try {
            DRIVER_LOCK.tryLock(3000, TimeUnit.MILLISECONDS)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!lockAcquired) {
            log.warn { "E2E_RECOVERY_KEY_SKIPPED key=ENTER reason=input-lock-timeout" }
            return false
        }
        try {
            synchronized(e2eRobotLock) {
                if (!ActionDispatchGate.allow(dispatchAction, terminalCleanupCapability = terminalCleanupCapability)) return false
                if (!focusE2EWindow(hwnd, recovery = true)) {
                    log.warn { "E2E_RECOVERY_KEY_SKIPPED key=ENTER hwnd=$hwnd reason=foreground-unconfirmed" }
                    return false
                }
                @Suppress("UNCHECKED_CAST")
                val inputs = WinUser.INPUT().toArray(2) as Array<WinUser.INPUT>
                inputs.forEachIndexed { index, input ->
                    input.type = WinDef.DWORD(WinUser.INPUT.INPUT_KEYBOARD.toLong())
                    input.input.setType(WinUser.KEYBDINPUT::class.java)
                    input.input.ki = WinUser.KEYBDINPUT().apply {
                        wVk = WinDef.WORD(0x0D)
                        wScan = WinDef.WORD(0)
                        dwFlags = WinDef.DWORD(if (index == 0) 0L else 0x0002L)
                        time = WinDef.DWORD(0)
                        dwExtraInfo = com.sun.jna.platform.win32.BaseTSD.ULONG_PTR(0)
                    }
                    input.input.write()
                    input.write()
                }
                val sent = User32.INSTANCE.SendInput(
                    WinDef.DWORD(inputs.size.toLong()),
                    inputs,
                    inputs[0].size(),
                ).toInt()
                val accepted = sent == inputs.size
                log.info { "E2E_RECOVERY_KEY_SENT key=ENTER hwnd=$hwnd accepted=$accepted input=SendInput" }
                return accepted
            }
        } catch (error: Throwable) {
            log.warn(error) { "E2E_RECOVERY_KEY_FAILED key=ENTER hwnd=$hwnd" }
            return false
        } finally {
            DRIVER_LOCK.unlock()
        }
    }

    /**
     * Click a recovery control with a real desktop input event.  Recovery is
     * used when the client has already drifted away from the event-driven
     * state machine, so the normal injected/message path is not a reliable
     * proof that Hearthstone consumed the click.  Keep this method bounded
     * and require the game to be the verified foreground window first.
     */
    internal fun leftButtonClickForRecovery(
        pos: Point,
        terminalCleanupCapability: MandatoryRankSurrenderGuard.TerminalCleanupCapability? = null,
        preSessionReconnect: Boolean = false,
        preSessionStartupNotice: Boolean = false,
        preSessionBetaResultConfirmation: Boolean = false,
        preSessionSeasonRankAwardContinue: Boolean = false,
        preSessionSeasonRankAwardChestOpen: Boolean = false,
        preSessionSeasonRankAwardRewardsContinue: Boolean = false,
    ): Boolean {
        val dispatchAction = when {
            terminalCleanupCapability != null -> "terminal-result.dismiss"
            preSessionSeasonRankAwardRewardsContinue -> SeasonRankAwardRecoveryPolicy.REWARDS_CONTINUE_ACTION
            preSessionSeasonRankAwardChestOpen -> SeasonRankAwardRecoveryPolicy.OPEN_CHEST_ACTION
            preSessionSeasonRankAwardContinue -> SeasonRankAwardRecoveryPolicy.DISPATCH_ACTION
            preSessionBetaResultConfirmation -> BetaStartupResultConfirmationPolicy.DISPATCH_ACTION
            preSessionStartupNotice -> StartupNoticeRecoveryPolicy.DISPATCH_ACTION
            preSessionReconnect -> "recovery.reconnect"
            else -> "recovery.left"
        }
        if (!ActionDispatchGate.allow(dispatchAction, terminalCleanupCapability = terminalCleanupCapability)) {
            if (preSessionStartupNotice) {
                log.warn {
                    "STARTUP_NOTICE_DISMISS_BLOCKED stage=dispatch-gate reason=authorization-denied " +
                        "currentSessionReady=${ScreenStateRecovery.isCurrentGameSessionReadyForStart()} " +
                        "working=${WorkTimeListener.working} paused=${PauseStatus.isPause} " +
                        "activeGame=${WarEx.inWar} mode=${Mode.currMode?.name} input=not-sent"
                }
            }
            return false
        }

        if (preSessionSeasonRankAwardContinue || preSessionSeasonRankAwardChestOpen ||
            preSessionSeasonRankAwardRewardsContinue
        ) {
            val hwnd = ScriptStatus.gameHWND ?: return false
            val pid = GameUtil.findGameProcessIdForDiagnostics()?.toInt() ?: return false
            fun blockReason(): String? {
                val context = SeasonRankAwardRecoveryPolicy.ContinueDispatchContext(
                    action = dispatchAction,
                    scopedToExactAwardContinue = when {
                        preSessionSeasonRankAwardRewardsContinue ->
                            ActionDispatchGate.isSeasonRankAwardRewardsContinueDispatchScoped()
                        preSessionSeasonRankAwardChestOpen ->
                            ActionDispatchGate.isSeasonRankAwardChestOpenDispatchScoped()
                        else -> ActionDispatchGate.isSeasonRankAwardContinueDispatchScoped()
                    },
                    expectedProcessId = pid,
                    currentProcessId = GameUtil.findGameProcessIdForDiagnostics()?.toInt(),
                    windowVerified = GameUtil.isVerifiedCurrentGameWindow(hwnd, pid.toLong()),
                    mode = ActionDispatchGate.seasonRankAwardDispatchMode() ?: Mode.currMode?.name,
                    currentGameSessionReady = ScreenStateRecovery.isCurrentGameSessionReadyForStart(),
                    activeGame = WarEx.inWar,
                    currentModeGameplay = Mode.currMode == ModeEnum.GAMEPLAY,
                    nextModeGameplay = Mode.nextMode == ModeEnum.GAMEPLAY,
                    terminalOrResult = GameUtil.isTerminalGameState(),
                    activeQueueScreen = LifecycleTrace.hasRecentActiveMatchmakingScreen(),
                    activeQueueEntryGuard = LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard(),
                    rankSurrenderPending = MandatoryRankSurrenderGuard.isPending(),
                    terminalCleanupPending = MandatoryRankSurrenderGuard.isTerminalCleanupPending(),
                    working = WorkTimeListener.working,
                    paused = PauseStatus.isPause,
                    windowValid = hwndIsValid(hwnd),
                )
                return when {
                    preSessionSeasonRankAwardRewardsContinue ->
                        SeasonRankAwardRecoveryPolicy.rewardsContinueDispatchBlockReason(context)
                    preSessionSeasonRankAwardChestOpen ->
                        SeasonRankAwardRecoveryPolicy.chestOpenDispatchBlockReason(context)
                    else -> SeasonRankAwardRecoveryPolicy.continueDispatchBlockReason(context)
                }
            }
            val actionLog = when {
                preSessionSeasonRankAwardRewardsContinue -> "SEASON_RANK_AWARD_REWARDS_CONTINUE"
                preSessionSeasonRankAwardChestOpen -> "SEASON_RANK_AWARD_CHEST_OPEN"
                else -> "SEASON_RANK_AWARD_CONTINUE"
            }
            fun logBlocked(stage: String, reason: String) {
                log.warn {
                    "${actionLog}_BLOCKED " +
                        "reason=$reason stage=$stage " +
                        "pid=$pid hwnd=$hwnd currentSessionReady=${ScreenStateRecovery.isCurrentGameSessionReadyForStart()} " +
                        "mode=${Mode.currMode?.name} nextMode=${Mode.nextMode?.name} inWar=${WarEx.inWar} " +
                        "terminal=${GameUtil.isTerminalGameState()} " +
                        "queueScreen=${LifecycleTrace.hasRecentActiveMatchmakingScreen()} " +
                        "queueEntryGuard=${LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard()} " +
                        "rankSurrenderPending=${MandatoryRankSurrenderGuard.isPending()} " +
                        "terminalCleanupPending=${MandatoryRankSurrenderGuard.isTerminalCleanupPending()} " +
                        "working=${WorkTimeListener.working} paused=${PauseStatus.isPause} input=not-sent"
                }
            }
            val initialBlockReason = blockReason()
            if (initialBlockReason != null) {
                logBlocked("pre-lock", initialBlockReason)
                return false
            }
            val lockAcquired = try { DRIVER_LOCK.tryLock(3000, TimeUnit.MILLISECONDS) }
            catch (error: InterruptedException) { Thread.currentThread().interrupt(); false }
            if (!lockAcquired) {
                    log.warn {
                        "${actionLog}_BLOCKED " +
                            "reason=input-lock-timeout pid=$pid hwnd=$hwnd input=not-sent"
                    }
                return false
            }
            try {
                synchronized(e2eRobotLock) {
                    if (!ActionDispatchGate.allow(dispatchAction)) {
                        logBlocked("input-lock-gate", "dispatch-gate-denied")
                        return false
                    }
                    val lockedBlockReason = blockReason()
                    if (lockedBlockReason != null) {
                        logBlocked("input-lock-recheck", lockedBlockReason)
                        return false
                    }
                    if (!forceFocusWindowForRecovery(hwnd)) {
                        logBlocked("foreground-recheck", "foreground-focus-failed")
                        return false
                    }
                    val foregroundBlockReason = blockReason()
                    if (foregroundBlockReason != null) {
                        logBlocked("post-focus-recheck", foregroundBlockReason)
                        return false
                    }
                    val accepted = sendE2eWindowsClick(pos)
                    log.warn {
                        "${actionLog}_CLICK_SENT pid=$pid hwnd=$hwnd pos=$pos " +
                            "accepted=$accepted input=SendInput scope=one-use"
                    }
                    return accepted
                }
            } finally {
                DRIVER_LOCK.unlock()
            }
        }

        if (preSessionStartupNotice) {
            val hwnd = ScriptStatus.gameHWND ?: return false
            val pid = GameUtil.findGameProcessIdForDiagnostics()?.toInt() ?: return false
            fun permitStillMatches(): Boolean =
                StartupInputReadiness.hasNoticeDismissPermit(pid, hwnd.toString(), pos, System.currentTimeMillis()) &&
                    GameUtil.findGameProcessIdForDiagnostics() == pid.toLong() &&
                    GameUtil.isVerifiedCurrentGameWindow(hwnd) &&
                    !WarEx.inWar && Mode.currMode !== ModeEnum.GAMEPLAY &&
                    !LifecycleTrace.hasRecentActiveMatchmakingScreen() &&
                    !LifecycleTrace.hasRecentMatchmakingInputIntent()
            if (!permitStillMatches() || !hwndIsValid(hwnd) || !WorkTimeListener.working || PauseStatus.isPause) {
                log.warn {
                    "STARTUP_NOTICE_DISMISS_BLOCKED reason=stale-or-unsafe-permit pid=$pid hwnd=$hwnd " +
                        "working=${WorkTimeListener.working} paused=${PauseStatus.isPause} input=not-sent"
                }
                return false
            }
            val lockAcquired = try {
                DRIVER_LOCK.tryLock(3000, TimeUnit.MILLISECONDS)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (!lockAcquired) {
                log.warn { "STARTUP_NOTICE_DISMISS_BLOCKED reason=input-lock-timeout pid=$pid hwnd=$hwnd input=not-sent" }
                return false
            }
            try {
                synchronized(e2eRobotLock) {
                    if (!ActionDispatchGate.allow(dispatchAction) || !permitStillMatches() ||
                        !WorkTimeListener.working || PauseStatus.isPause ||
                        !forceFocusWindowForRecovery(hwnd) || !permitStillMatches()
                    ) {
                        log.warn {
                            "STARTUP_NOTICE_DISMISS_BLOCKED reason=dispatch-recheck-failed " +
                                "pid=$pid hwnd=$hwnd input=not-sent"
                        }
                        return false
                    }
                    val accepted = sendE2eWindowsClick(pos)
                    if (accepted) {
                        StartupInputReadiness.consumeNoticeDismissPermit(
                            pid,
                            hwnd.toString(),
                            pos,
                            System.currentTimeMillis(),
                        )
                    }
                    log.warn {
                        "STARTUP_NOTICE_DISMISS_CLICK_SENT pid=$pid hwnd=$hwnd pos=$pos " +
                            "accepted=$accepted input=SendInput"
                    }
                    return accepted
                }
            } finally {
                DRIVER_LOCK.unlock()
            }
        }
        if (preSessionBetaResultConfirmation) {
            val hwnd = ScriptStatus.gameHWND ?: return false
            val pid = GameUtil.findGameProcessIdForDiagnostics()?.toInt() ?: return false
            fun permitStillMatches(): Boolean =
                StartupInputReadiness.hasBetaResultConfirmationPermit(
                    pid, hwnd.toString(), pos, System.currentTimeMillis(),
                ) && GameUtil.findGameProcessIdForDiagnostics() == pid.toLong() &&
                    GameUtil.isVerifiedCurrentGameWindow(hwnd) && !WarEx.inWar &&
                    BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta" &&
                    !ScreenStateRecovery.isCurrentGameSessionReadyForStart() &&
                    !GameUtil.isTerminalGameState() &&
                    Mode.currMode === ModeEnum.LOGIN &&
                    !LifecycleTrace.hasRecentActiveMatchmakingScreen() &&
                    !LifecycleTrace.hasRecentMatchmakingInputIntent()
            if (!permitStillMatches() || !hwndIsValid(hwnd) || !WorkTimeListener.working || PauseStatus.isPause) {
                log.warn { "BETA_STARTUP_RESULT_CONFIRMATION_BLOCKED reason=stale-or-unsafe-permit pid=$pid hwnd=$hwnd input=not-sent" }
                return false
            }
            val lockAcquired = try { DRIVER_LOCK.tryLock(3000, TimeUnit.MILLISECONDS) }
            catch (error: InterruptedException) { Thread.currentThread().interrupt(); false }
            if (!lockAcquired) return false
            try {
                synchronized(e2eRobotLock) {
                    if (!ActionDispatchGate.allow(dispatchAction) || !permitStillMatches() ||
                        !WorkTimeListener.working || PauseStatus.isPause ||
                        !forceFocusWindowForRecovery(hwnd) || !permitStillMatches()
                    ) {
                        log.warn { "BETA_STARTUP_RESULT_CONFIRMATION_BLOCKED reason=dispatch-recheck-failed pid=$pid hwnd=$hwnd input=not-sent" }
                        return false
                    }
                    val accepted = sendE2eWindowsClick(pos)
                    if (accepted) StartupInputReadiness.consumeBetaResultConfirmationPermit(
                        pid, hwnd.toString(), pos, System.currentTimeMillis(),
                    )
                    log.warn { "BETA_STARTUP_RESULT_CONFIRMATION_CLICK_SENT pid=$pid hwnd=$hwnd pos=$pos accepted=$accepted input=SendInput" }
                    return accepted
                }
            } finally { DRIVER_LOCK.unlock() }
        }
        val hwnd = ScriptStatus.gameHWND
        if (preSessionReconnect) {
            val pid = GameUtil.findGameProcessIdForDiagnostics()?.toInt()
            if (hwnd == null || pid == null || !isBoundPreSessionReconnect(pid, hwnd, pos)) {
                log.warn { "E2E_PRESESSION_RECONNECT_BLOCKED reason=permit-target-mismatch hwnd=$hwnd pos=$pos" }
                return false
            }
            val lockAcquired = try {
                DRIVER_LOCK.tryLock(3000, TimeUnit.MILLISECONDS)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (!lockAcquired) return false
            try {
                synchronized(e2eRobotLock) {
                    if (!ActionDispatchGate.allow("recovery.reconnect") ||
                        !isBoundPreSessionReconnect(pid, hwnd, pos) ||
                        !forceFocusWindowForRecovery(hwnd) ||
                        GameUtil.findGameProcessIdForDiagnostics() != pid.toLong() ||
                        !GameUtil.isVerifiedCurrentGameWindow(hwnd) ||
                        !isBoundPreSessionReconnect(pid, hwnd, pos)
                    ) {
                        log.warn {
                            "E2E_PRESESSION_RECONNECT_BLOCKED reason=window-or-permit-changed " +
                                "pid=$pid hwnd=$hwnd pos=$pos input=not-sent"
                        }
                        return false
                    }
                    val accepted = sendE2eWindowsClick(pos)
                    log.warn {
                        "E2E_PRESESSION_RECONNECT_CLICK_SENT pid=$pid hwnd=$hwnd pos=$pos " +
                            "accepted=$accepted input=SendInput"
                    }
                    return accepted
                }
            } finally {
                DRIVER_LOCK.unlock()
            }
        }
        if (!e2eInputEnabled() || hwnd == null) {
            leftButtonClick(pos, hwnd, terminalCleanupCapability = terminalCleanupCapability)
            return true
        }
        if (!hwndIsValid(hwnd) ||
            (!WorkTimeListener.working && !PauseStatus.isAutomaticPause) ||
            !PauseStatus.canRunAutomaticRecovery()
        ) {
            log.warn {
                "E2E_RECOVERY_CLICK_SKIPPED pos=(${pos.x},${pos.y}) hwnd=$hwnd " +
                    "valid=${hwndIsValid(hwnd)} working=${WorkTimeListener.working} " +
                    "paused=${PauseStatus.isPause} automaticPause=${PauseStatus.isAutomaticPause}"
            }
            return false
        }
        val lockAcquired = try {
            DRIVER_LOCK.tryLock(3000, TimeUnit.MILLISECONDS)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!lockAcquired) {
            log.warn { "E2E_RECOVERY_CLICK_SKIPPED pos=(${pos.x},${pos.y}) reason=input-lock-timeout" }
            return false
        }
        try {
            synchronized(e2eRobotLock) {
                if (!ActionDispatchGate.allow(dispatchAction, terminalCleanupCapability = terminalCleanupCapability)) return false
                val focused = forceFocusWindowForRecovery(hwnd)
                if (!focused) {
                    log.warn {
                        "E2E_RECOVERY_CLICK_SKIPPED pos=(${pos.x},${pos.y}) hwnd=$hwnd " +
                            "reason=foreground-unconfirmed"
                    }
                    return false
                }
                // In safe-native mode the client is deliberately borderless
                // and fills the desktop.  GameRect coordinates are therefore
                // already screen coordinates, matching the existing Robot
                // conversion used by this runtime.
                val accepted = sendE2eWindowsClick(Point(pos.x, pos.y))
                log.info {
                    "E2E_RECOVERY_CLICK_SENT pos=(${pos.x},${pos.y}) hwnd=$hwnd " +
                        "accepted=$accepted input=SendInput"
                }
                return accepted
            }
        } catch (error: Throwable) {
            log.warn(error) { "E2E_RECOVERY_CLICK_FAILED pos=(${pos.x},${pos.y}) hwnd=$hwnd" }
            return false
        } finally {
            DRIVER_LOCK.unlock()
        }
    }

    /** Exact client-origin click for the generic idle stuck-screen ladder. */
    internal fun leftButtonClickForIdleStuckRecovery(
        pos: Point,
        expectedPid: Long,
        expectedWindow: HWND,
    ): Boolean {
        fun safe(): Boolean = WorkTimeListener.working && !PauseStatus.isPause && !WarEx.inWar &&
            Mode.currMode != ModeEnum.GAMEPLAY && Mode.nextMode != ModeEnum.GAMEPLAY &&
            !ScreenStateRecovery.isCurrentGameSessionReadyForStart() &&
            !GameUtil.isTerminalGameState() && !LifecycleTrace.hasRecentActiveMatchmakingScreen() &&
            !LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard() &&
            GameUtil.findGameProcessIdForDiagnostics() == expectedPid &&
            ScriptStatus.gameHWND?.toString() == expectedWindow.toString() &&
            GameUtil.isVerifiedCurrentGameWindow(expectedWindow, expectedPid)
        if (pos.x < 0 || pos.y < 0 || !safe() || !ActionDispatchGate.allow("startup.stuck-screen-unblock")) return false
        if (!hwndIsValid(expectedWindow)) return false
        val lockAcquired = try { DRIVER_LOCK.tryLock(3, TimeUnit.SECONDS) }
        catch (error: InterruptedException) { Thread.currentThread().interrupt(); false }
        if (!lockAcquired) return false
        return try {
            synchronized(e2eRobotLock) {
                if (!safe() || !forceFocusWindowForRecovery(expectedWindow) || !safe()) return false
                val accepted = sendE2eWindowsClick(pos)
                log.warn {
                    "STUCK_SCREEN_UNBLOCK_INPUT pid=$expectedPid hwnd=$expectedWindow pos=$pos " +
                        "accepted=$accepted action=startup.stuck-screen-unblock"
                }
                accepted
            }
        } finally { DRIVER_LOCK.unlock() }
    }

    /** Dispatch only the one fresh, permit-bound startup quest-overlay tap. */
    internal fun dispatchStartupQuestOverlayRecoveryClick(
        permit: StartupQuestOverlayDismissPermitStore.Permit?,
        pid: Long?,
        window: String?,
        point: Point,
        nowMs: Long,
        action: String = StartupQuestOverlayDismissPolicy.DISPATCH_ACTION,
        dispatch: () -> Boolean,
    ): Boolean {
        val accepted = ActionDispatchGate.dispatchStartupQuestOverlayDismiss(
            permit = permit,
            pid = pid,
            window = window,
            point = point,
            nowMs = nowMs,
            action = action,
            dispatch = dispatch,
        )
        if (!accepted) {
            log.warn {
                "EVENT_QUEST_RECOVERY_CLICK_BLOCKED stage=mouse-consumer " +
                    "reason=permit-or-action-gate-rejected action=$action " +
                    "pid=${pid ?: "none"} window=${window ?: "none"} point=(${point.x},${point.y}) input=not-sent"
            }
        }
        return accepted
    }

    internal fun leftButtonClickForStartupQuestOverlayRecovery(
        pos: Point,
        clientBounds: java.awt.Rectangle,
        expectedPid: Long,
        expectedHwnd: HWND,
        captureCapturedAtNanos: Long,
        freshCaptureTrusted: Boolean,
        freshEmptySessionLoginProof: Boolean = false,
        matchmakingSearchVisual: Boolean = false,
        reconnectDialogVisual: Boolean = false,
        dispatchAction: String = StartupQuestOverlayDismissPolicy.DISPATCH_ACTION,
    ): Boolean {
        val action = dispatchAction
        fun contextStillMatches(): Boolean =
            StartupQuestOverlayRecoveryFence.isActive() &&
                ScriptStatus.gameHWND?.toString() == expectedHwnd.toString() &&
                GameUtil.findGameProcessIdForDiagnostics() == expectedPid &&
                GameUtil.isVerifiedCurrentGameWindow(expectedHwnd, expectedPid) &&
                clientBounds.contains(pos) &&
                EventQuestOverlayRecoveryContextPolicy.allowsDismiss(
                    mode = Mode.currMode?.name,
                    phase = WarEx.war.currentPhase?.name,
                    currentSessionReady = ScreenStateRecovery.isCurrentGameSessionReadyForStart(),
                    nextModeGameplay = Mode.nextMode === ModeEnum.GAMEPLAY,
                    activeGame = WarEx.inWar || Mode.currMode === ModeEnum.GAMEPLAY,
                    activeQueueScreen = LifecycleTrace.hasRecentActiveMatchmakingScreen(),
                    recentInputIntent = LifecycleTrace.hasRecentMatchmakingInputIntent(),
                    shortRaceWindow = LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard(),
                    matchmakingSearchVisual = matchmakingSearchVisual,
                    freshEmptySessionLoginProof = freshEmptySessionLoginProof &&
                        ScreenStateRecovery.hasVerifiedEmptyCurrentSessionPowerLog() &&
                        !ScreenStateRecovery.isCurrentGameSessionReadyForStart() &&
                        !LifecycleTrace.hasRecentActiveMatchmakingScreen() &&
                        !LifecycleTrace.hasRecentMatchmakingInputIntent() &&
                        !LifecycleTrace.hasActiveMatchmakingEntryRecoveryGuard() &&
                        !WarEx.inWar && Mode.currMode !== ModeEnum.GAMEPLAY && Mode.nextMode !== ModeEnum.GAMEPLAY &&
                        !MandatoryRankSurrenderGuard.isPending() && !MandatoryRankSurrenderGuard.isTerminalCleanupPending(),
                    reconnectDialogVisual = reconnectDialogVisual,
                    terminalOrResult = GameUtil.isTerminalGameState() ||
                        club.xiaojiawei.hsscript.status.surrender.MandatoryRankSurrenderGuard.isPending() ||
                        club.xiaojiawei.hsscript.status.surrender.MandatoryRankSurrenderGuard.isTerminalCleanupPending(),
                    working = WorkTimeListener.working,
                    paused = PauseStatus.isPause,
                    postGameTerminalProof = BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL) == "beta" &&
                        PowerLogListener.hasVerifiedCurrentGameTerminalOutcome() &&
                        !club.xiaojiawei.hsscript.status.surrender.MandatoryRankSurrenderGuard.isPending() &&
                        !club.xiaojiawei.hsscript.status.surrender.MandatoryRankSurrenderGuard.isTerminalCleanupPending(),
                )

        if (!contextStillMatches() || !hwndIsValid(expectedHwnd)) {
            log.warn {
                "SCREEN_RECOVERY_HOME_TASK_OVERLAY_CLICK_BLOCKED reason=context-mismatch " +
                    "pid=$expectedPid hwnd=$expectedHwnd point=$pos pause=${PauseStatus.isPause} " +
                    "working=${WorkTimeListener.working} input=not-sent"
            }
            return false
        }
        val lockAcquired = try {
            DRIVER_LOCK.tryLock(3_000L, TimeUnit.MILLISECONDS)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!lockAcquired) {
            log.warn { "SCREEN_RECOVERY_HOME_TASK_OVERLAY_CLICK_BLOCKED reason=input-lock-timeout input=not-sent" }
            return false
        }
        try {
            synchronized(e2eRobotLock) {
                if (!contextStillMatches() || !forceFocusWindowForRecovery(expectedHwnd) ||
                    !contextStillMatches() || !hwndIsValid(expectedHwnd)
                ) {
                    log.warn {
                        "SCREEN_RECOVERY_HOME_TASK_OVERLAY_CLICK_BLOCKED reason=foreground-or-context-changed " +
                            "pid=$expectedPid hwnd=$expectedHwnd input=not-sent"
                    }
                    return false
                }
                val captureAgeMs = ((System.nanoTime() - captureCapturedAtNanos) / 1_000_000L)
                    .coerceAtLeast(0L)
                val permit = StartupQuestOverlayDismissAuthorization.permits.issueForFreshCapture(
                    expectedPid.toLong(),
                    expectedHwnd.toString(),
                    pos,
                    System.currentTimeMillis(),
                    captureAgeMs,
                    freshCaptureTrusted,
                )
                if (permit == null) {
                    log.warn {
                        "SCREEN_RECOVERY_HOME_TASK_OVERLAY_CLICK_BLOCKED reason=capture-stale-or-untrusted " +
                            "captureAgeMs=$captureAgeMs input=not-sent"
                    }
                    return false
                }
                return dispatchStartupQuestOverlayRecoveryClick(
                    permit,
                    expectedPid,
                    expectedHwnd.toString(),
                    pos,
                    System.currentTimeMillis(),
                    action = action,
                ) {
                    if (!ActionDispatchGate.allow(action) || !contextStillMatches()) {
                        log.warn {
                            "SCREEN_RECOVERY_HOME_TASK_OVERLAY_CLICK_BLOCKED reason=dispatch-gate-recheck " +
                                "pid=$expectedPid hwnd=$expectedHwnd input=not-sent"
                        }
                        false
                    } else {
                        val accepted = sendE2eWindowsClick(pos)
                        log.warn {
                            "SCREEN_RECOVERY_HOME_TASK_OVERLAY_CLICK_SENT pid=$expectedPid hwnd=$expectedHwnd " +
                                "pos=$pos accepted=$accepted input=SendInput"
                        }
                        accepted
                    }
                }
            }
        } finally {
            DRIVER_LOCK.unlock()
        }
    }

    private fun isBoundPreSessionReconnect(pid: Int, hwnd: HWND, pos: Point): Boolean =
        StartupInputReadiness.reconnectPermitMatches(
            pid = pid,
            hwnd = hwnd.toString(),
            point = pos,
            now = System.currentTimeMillis(),
        )

    /**
     * The native EVENT path is useful for the normal injected runtime, but it
     * can report success without delivering input when the E2E run deliberately
     * skips injection. Use Java's real Windows input path for that harness and
     * log the client-to-screen conversion so a failed click is diagnosable.
     */
    private fun clickWithE2ERobot(
        pos: Point,
        hwnd: HWND,
        buttonMask: Int = InputEvent.BUTTON1_DOWN_MASK,
        recoveryCapability: MandatoryRankSurrenderGuard.RecoveryCapability? = null,
        dispatchActionOverride: String? = null,
    ): Boolean {
        val dispatchAction = dispatchActionOverride ?:
            if (recoveryCapability != null) "rank-surrender.mouse.robot" else "mouse.robot"
        val task: Future<Boolean> = e2eRobotExecutor.submit<Boolean> {
            synchronized(e2eRobotLock) {
                if (!ActionDispatchGate.allow(dispatchAction, recoveryCapability)) return@submit false
                logRoutineE2eInput { "E2E_INPUT_ROBOT_BEGIN client=(${pos.x},${pos.y}) hwnd=$hwnd" }
                val foregroundFocused = focusE2EWindow(hwnd)
                if (Thread.currentThread().isInterrupted) {
                    log.info { "E2E_INPUT_ROBOT_CANCELLED_AFTER_FOCUS client=(${pos.x},${pos.y}) hwnd=$hwnd" }
                    return@submit false
                }
                if (!shouldDispatchE2ERobotInput(foregroundFocused, Thread.currentThread().isInterrupted)) {
                    // Robot delivers to the actual foreground window.  If
                    // activation was rejected, continuing here can send the
                    // click to the script UI, Start menu, or another app.
                    // Fail closed and let the caller retry after the next
                    // state/focus observation.
                    log.warn {
                        "E2E_INPUT_ROBOT_FOREGROUND_UNCONFIRMED hwnd=$hwnd " +
                            "input=not-sent actual=${User32.INSTANCE.GetForegroundWindow()}"
                    }
                    return@submit false
                }
                // The E2E game is deliberately kept borderless/full-screen.
                // Keep the coordinate conversion screen-relative after the
                // foreground request; Hearthstone owns the full client area.
                val windowRect = WinDef.RECT().apply {
                    left = 0
                    top = 0
                    right = java.awt.Toolkit.getDefaultToolkit().screenSize.width
                    bottom = java.awt.Toolkit.getDefaultToolkit().screenSize.height
                }
                val screenPoint = WinDef.POINT().apply {
                    x = windowRect.left + pos.x
                    y = windowRect.top + pos.y
                }
                logRoutineE2eInput {
                    "E2E_INPUT_ROBOT_RECT client=(${pos.x},${pos.y}) screen=(${screenPoint.x},${screenPoint.y}) " +
                        "window=(${windowRect.left},${windowRect.top})-(${windowRect.right},${windowRect.bottom})"
                }
                logRoutineE2eInput { "E2E_INPUT_ROBOT_FOREGROUND_REQUESTED hwnd=$hwnd confirmed=$foregroundFocused" }
                if (Thread.currentThread().isInterrupted) {
                    log.info { "E2E_INPUT_ROBOT_CANCELLED_BEFORE_MOVE client=(${pos.x},${pos.y}) hwnd=$hwnd" }
                    return@submit false
                }
                val movementStartedAt = System.nanoTime()
                val sampleCount = moveRobotAlongCurve(e2eRobot, Point(screenPoint.x, screenPoint.y))
                val movementMs = (System.nanoTime() - movementStartedAt) / 1_000_000L
                logRoutineE2eInput {
                    "E2E_INPUT_ROBOT_MOVED screen=(${screenPoint.x},${screenPoint.y}) " +
                        "samples=$sampleCount durationMs=$movementMs"
                }
                if (Thread.currentThread().isInterrupted) {
                    log.info { "E2E_INPUT_ROBOT_CANCELLED_BEFORE_PRESS client=(${pos.x},${pos.y}) hwnd=$hwnd" }
                    return@submit false
                }
                val beforePressAction = if (dispatchActionOverride != null) {
                    dispatchAction
                } else {
                    "$dispatchAction.before-press"
                }
                val sent = RobotInputDispatchBoundary.dispatchIfAuthorized(
                    action = beforePressAction,
                    authorize = { action -> ActionDispatchGate.allow(action, recoveryCapability) },
                ) {
                    e2eRobot.apply {
                        mousePress(buttonMask)
                        logRoutineE2eInput { "E2E_INPUT_ROBOT_PRESSED" }
                        delay(RandomUtil.getInteractionDelay(35))
                        mouseRelease(buttonMask)
                    }
                }
                if (!sent) return@submit false
                val foregroundAfterInput = User32.INSTANCE.GetForegroundWindow()
                val focusAfterInput = foregroundAfterInput != null &&
                    Pointer.nativeValue(foregroundAfterInput.pointer) == Pointer.nativeValue(hwnd.pointer)
                log.info {
                    "E2E_INPUT_ROBOT_SENT client=(${pos.x},${pos.y}) screen=(${screenPoint.x},${screenPoint.y}) " +
                        "hwnd=$hwnd foregroundAfter=$foregroundAfterInput focusedAfter=$focusAfterInput"
                }
                true
            }
        }

        return try {
            // SetForegroundWindow may take several seconds while Battle.net or
            // a Hearthstone transition owns the foreground lock.  A short
            // timeout permanently disabled the Robot after one transient stall.
            task.get(10000, TimeUnit.MILLISECONDS)
        } catch (error: TimeoutException) {
            task.cancel(true)
            log.error {
                "E2E_INPUT_ROBOT_TIMEOUT client=(${pos.x},${pos.y}) hwnd=$hwnd; " +
                    "cancelled stale click; next click will retry"
            }
            false
        } catch (error: InterruptedException) {
            // A normal Hearthstone phase transition can interrupt the caller
            // while it is waiting for a click whose target is now stale.  Do
            // not poison the process-wide Robot for the next turn: the input
            // worker remains healthy and future clicks must be allowed to use
            // it again.
            Thread.currentThread().interrupt()
            task.cancel(true)
            log.info {
                "E2E_INPUT_ROBOT_INTERRUPTED client=(${pos.x},${pos.y}) hwnd=$hwnd; " +
                    "preserving Robot for the next phase"
            }
            false
        } catch (error: CancellationException) {
            // The caller may cancel a stale click during a phase transition.
            // Cancellation is not evidence that Robot itself failed.
            log.info {
                "E2E_INPUT_ROBOT_CANCELLED client=(${pos.x},${pos.y}) hwnd=$hwnd; " +
                    "preserving Robot for the next phase"
            }
            false
        } catch (error: ExecutionException) {
            task.cancel(true)
            log.error(error) { "E2E_INPUT_ROBOT_FAILED client=(${pos.x},${pos.y}) hwnd=$hwnd; next click will retry" }
            false
        }
    }

    /**
     * Mulligan cards are selected by a hit-tested overlay. A long curved
     * pointer path is useful for gameplay, but it adds an unnecessary race
     * here: the overlay can repaint while the pointer is travelling and the
     * game can ignore the eventual AWT event. Use a short, exact final move
     * for this phase and record the OS-reported pointer position.
     */
    private fun clickMulliganWithE2ERobot(
        pos: Point,
        hwnd: HWND,
    ): Boolean {
        val task: Future<Boolean> = e2eRobotExecutor.submit<Boolean> {
            synchronized(e2eRobotLock) {
                if (!ActionDispatchGate.allow("mulligan.robot")) return@submit false
                log.info { "MULLIGAN_ROBOT_BEGIN target=(${pos.x},${pos.y}) hwnd=$hwnd" }
                val focused = focusE2EWindow(hwnd)
                if (!focused) log.warn { "MULLIGAN_ROBOT_FOREGROUND_UNCONFIRMED hwnd=$hwnd" }
                if (Thread.currentThread().isInterrupted) return@submit false
                if (!ActionDispatchGate.allow("mulligan.robot.before-send")) return@submit false

                e2eRobot.mouseMove(pos.x, pos.y)
                e2eRobot.waitForIdle()
                e2eRobot.delay(120)
                val actual = MouseInfo.getPointerInfo()?.location
                log.info {
                    "MULLIGAN_ROBOT_POINTER target=(${pos.x},${pos.y}) actual=$actual focused=$focused"
                }
                if (Thread.currentThread().isInterrupted) return@submit false

                // Use the same explicit absolute SendInput sequence as the
                // normal E2E click path.  The mulligan overlay is a separate
                // full-screen hit-test layer; the legacy mouse_event helper
                // can move the cursor successfully while dropping the
                // button transition before Unity sees it.
                val sent = sendE2eWindowsClick(Point(pos.x, pos.y))
                val after = MouseInfo.getPointerInfo()?.location
                log.info {
                    "MULLIGAN_SENDINPUT_CLICK_SENT target=(${pos.x},${pos.y}) " +
                        "before=$actual after=$after accepted=$sent"
                }
                sent
            }
        }
        return try {
            task.get(5000, TimeUnit.MILLISECONDS)
        } catch (error: TimeoutException) {
            task.cancel(true)
            log.error(error) { "MULLIGAN_ROBOT_TIMEOUT target=(${pos.x},${pos.y}) hwnd=$hwnd" }
            false
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            task.cancel(true)
            log.warn(error) { "MULLIGAN_ROBOT_INTERRUPTED target=(${pos.x},${pos.y}) hwnd=$hwnd" }
            false
        } catch (error: ExecutionException) {
            log.error(error.cause ?: error) {
                "MULLIGAN_ROBOT_FAILED target=(${pos.x},${pos.y}) hwnd=$hwnd"
            }
            false
        } catch (error: CancellationException) {
            log.warn(error) { "MULLIGAN_ROBOT_CANCELLED target=(${pos.x},${pos.y}) hwnd=$hwnd" }
            false
        }
    }

    /**
     * The mulligan overlay can acknowledge SendInput without consuming it.
     * Use the supervised desktop Robot path for that layer when the E2E
     * harness requests it, so the selection can be verified visually.
     */
    fun leftButtonClickMulligan(pos: Point, hwnd: HWND?): Boolean {
        if (!ActionDispatchGate.allow("mulligan.left")) return false
        if (!e2eInputEnabled() || hwnd == null ||
            System.getProperty("hs.script.e2e.mulligan-robot") != "true"
        ) {
            leftButtonClick(pos, hwnd)
            return true
        }
        val sent = clickMulliganWithE2ERobot(pos, hwnd)
        log.info {
            "MULLIGAN_INPUT_ROBOT_RESULT pos=(${pos.x},${pos.y}) hwnd=$hwnd accepted=$sent"
        }
        if (sent) savePos(pos)
        return sent
    }

    /**
     * The E2E harness deliberately skips DLL injection. In that mode MESSAGE
     * clicks are accepted by the helper but are not consumed by the current
     * Hearthstone UI, so use the real EVENT input path for the harness only.
     */
    private fun effectiveMouseMode(): Int =
        if (e2eNativeClickEnabled()) {
            // Native verification must use the configured helper mode.  The
            // E2E Robot path needs EVENT, but forcing EVENT on the native
            // helper makes MESSAGE-mode clicks no-ops in the Hearthstone hub.
            ConfigExUtil.getMouseControlMode().code
        } else if (System.getProperty("hs.script.e2e.real-input") == "true") {
            MouseControlModeEnum.EVENT.code
        } else {
            ConfigExUtil.getMouseControlMode().code
        }

    var mouseMovePauseStep: Int = ConfigUtil.getInt(ConfigEnum.PAUSE_STEP)

    private val prevPoint = Point(0, 0)

    private fun validatePoint(point: Point?): Boolean =
        point?.let {
            it.x != -1 && it.y != -1
        } == true

    private fun savePos(pos: Point) {
        prevPoint.x = pos.x
        prevPoint.y = pos.y
    }

    /**
     * Build a smooth, non-linear cursor path.  The two control points create
     * the broad curve and the low-frequency lateral term adds subtle jitter
     * without producing sharp, robotic corners.  Every random choice comes
     * from the shared per-run stream.
     */
    private fun buildSmoothMousePath(start: Point, end: Point): List<Point> {
        if (start == end) return listOf(Point(start.x, start.y))

        val dx = (end.x - start.x).toDouble()
        val dy = (end.y - start.y).toDouble()
        val distance = hypot(dx, dy)
        val normalX = -dy / distance
        val normalY = dx / distance
        val sampleSpacing = RandomUtil.getRandom(8, 14)
        val sampleCount = (distance / sampleSpacing).roundToInt().coerceIn(8, 42)
        val maxJitter = max(3, min(24, (distance * 0.12).roundToInt()))
        val control1Offset = RandomUtil.getRandom(-maxJitter, maxJitter)
        val control2Offset = RandomUtil.getRandom(-maxJitter, maxJitter)
        val control1T = RandomUtil.getRandom(28, 42) / 100.0
        val control2T = RandomUtil.getRandom(58, 76) / 100.0
        val phase1 = RandomUtil.getRandom(0.0, 2.0 * PI)
        val phase2 = RandomUtil.getRandom(0.0, 2.0 * PI)
        val localJitter = maxJitter * 0.35

        val control1 = Point(
            (start.x + dx * control1T + normalX * control1Offset).roundToInt(),
            (start.y + dy * control1T + normalY * control1Offset).roundToInt(),
        )
        val control2 = Point(
            (start.x + dx * control2T + normalX * control2Offset).roundToInt(),
            (start.y + dy * control2T + normalY * control2Offset).roundToInt(),
        )

        val path = ArrayList<Point>(sampleCount + 1)
        for (index in 0..sampleCount) {
            if (index == 0) {
                path.add(Point(start.x, start.y))
                continue
            }
            if (index == sampleCount) {
                path.add(Point(end.x, end.y))
                continue
            }

            val rawT = index.toDouble() / sampleCount
            val t = rawT * rawT * (3.0 - 2.0 * rawT)
            val oneMinusT = 1.0 - t
            val bezierX = oneMinusT * oneMinusT * oneMinusT * start.x +
                3.0 * oneMinusT * oneMinusT * t * control1.x +
                3.0 * oneMinusT * t * t * control2.x +
                t * t * t * end.x
            val bezierY = oneMinusT * oneMinusT * oneMinusT * start.y +
                3.0 * oneMinusT * oneMinusT * t * control1.y +
                3.0 * oneMinusT * t * t * control2.y +
                t * t * t * end.y
            val smoothJitter = sin(PI * rawT) * (
                0.55 * sin(2.0 * PI * rawT + phase1) +
                    0.45 * sin(3.0 * PI * rawT + phase2)
                ) * localJitter
            val point = Point(
                (bezierX + normalX * smoothJitter).roundToInt(),
                (bezierY + normalY * smoothJitter).roundToInt(),
            )
            if (path.last() != point) path.add(point)
        }
        return path
    }

    private fun moveNativeAlongCurve(
        start: Point,
        end: Point,
        hwnd: HWND?,
        mouseMode: Int,
    ) {
        val path = buildSmoothMousePath(start, end)
        var previous = path.first()
        path.drop(1).forEach { point ->
            if (previous == point) return@forEach
            if (e2eNativeClickEnabled()) {
                // The E2E runner intentionally uses the standard Win32 input
                // API instead of the project's optional injected DLL.  The
                // latter is disabled in safe-native mode, so its movement
                // routine is a no-op and cannot provide a real cursor path.
                User32.INSTANCE.SetCursorPos(point.x.toLong(), point.y.toLong())
            } else {
                CSystemDll.INSTANCE.simulateHumanMoveMouse(
                    previous.x,
                    previous.y,
                    point.x,
                    point.y,
                    hwnd,
                    mouseMovePauseStep,
                    mouseMode,
                )
            }
            SystemUtil.delay(GameplayMouseMovementTiming.scaleStepDelayMs(RandomUtil.getMouseStepDelay()))
            previous = point
        }
    }

    /**
     * Send a real Win32 mouse click through SendInput.  Unlike WM_* messages,
     * SendInput is consumed by full-screen Unity clients such as Hearthstone.
     *
     * The previous implementation used SetCursorPos followed immediately by
     * left-down/left-up.  That is enough for the normal board, but the
     * full-screen mulligan overlay can ignore the click because it never sees
     * a mouse-move event over the card.  Emit an explicit absolute move event,
     * let the target process observe that hover, and only then send the button
     * pair.  This mirrors the event sequence produced by a real pointer move
     * and makes the selection visible (red X) before confirmation.
     */
    private fun sendE2eWindowsClick(screenPoint: Point): Boolean {
        fun configureMouseInput(inputValue: WinUser.INPUT, flags: Int) {
            inputValue.apply {
                type = WinDef.DWORD(WinUser.INPUT.INPUT_MOUSE.toLong())
                input.setType(WinUser.MOUSEINPUT::class.java)
                input.mi = WinUser.MOUSEINPUT().apply {
                    dx = WinDef.LONG(0)
                    dy = WinDef.LONG(0)
                    mouseData = WinDef.DWORD(0)
                    dwFlags = WinDef.DWORD(flags.toLong())
                    time = WinDef.DWORD(0)
                }
                input.write()
                write()
            }
        }

        fun sendOne(input: WinUser.INPUT): Boolean =
            User32.INSTANCE.SendInput(
                WinDef.DWORD(1),
                arrayOf(input),
                input.size(),
            ).toInt() == 1

        val screen = java.awt.Toolkit.getDefaultToolkit().screenSize
        val normalizedX = (screenPoint.x.coerceIn(0, screen.width - 1) * 65535.0 /
            max(1, screen.width - 1)).roundToInt()
        val normalizedY = (screenPoint.y.coerceIn(0, screen.height - 1) * 65535.0 /
            max(1, screen.height - 1)).roundToInt()

        val move = WinUser.INPUT()
        configureMouseInput(move, 0x0001 or 0x8000) // MOUSEEVENTF_MOVE | ABSOLUTE
        move.input.mi.dx = WinDef.LONG(normalizedX.toLong())
        move.input.mi.dy = WinDef.LONG(normalizedY.toLong())
        move.input.write()
        move.write()
        if (!sendOne(move)) return false

        // Give the full-screen overlay one frame to process the hover before
        // the button events arrive.  An interrupted worker must not leave a
        // half-click in flight.
        try {
            Thread.sleep(45)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }

        @Suppress("UNCHECKED_CAST")
        val buttons = WinUser.INPUT().toArray(2) as Array<WinUser.INPUT>
        configureMouseInput(buttons[0], 0x0002) // MOUSEEVENTF_LEFTDOWN
        configureMouseInput(buttons[1], 0x0004) // MOUSEEVENTF_LEFTUP
        val sent = User32.INSTANCE.SendInput(
            WinDef.DWORD(buttons.size.toLong()),
            buttons,
            buttons[0].size(),
        ).toInt()
        return sent == buttons.size
    }

    private fun moveRobotAlongCurve(robot: Robot, target: Point): Int {
        val current = MouseInfo.getPointerInfo()?.location ?: Point(target.x, target.y)
        val path = buildSmoothMousePath(current, target)
        path.drop(1).forEach { point ->
            robot.mouseMove(point.x, point.y)
            SystemUtil.delay(GameplayMouseMovementTiming.scaleStepDelayMs(RandomUtil.getMouseStepDelay()))
        }
        return path.size
    }

    /**
     * 计算斜率
     * @return double 斜率
     */
    private fun calcK(
        startX: Int,
        startY: Int,
        endX: Int,
        endY: Int,
    ): Double = (startY - endY).toDouble() / (startX - endX)

    fun leftButtonClick(hwnd: HWND?) {
        leftButtonClick(prevPoint, hwnd)
    }

    fun leftButtonClick(
        pos: Point,
        hwnd: HWND?,
        mouseMode: Int = effectiveMouseMode(),
        recoveryCapability: MandatoryRankSurrenderGuard.RecoveryCapability? = null,
        terminalCleanupCapability: MandatoryRankSurrenderGuard.TerminalCleanupCapability? = null,
        dispatchActionOverride: String? = null,
    ): Boolean {
        val dispatchAction = dispatchActionOverride ?: when {
            terminalCleanupCapability != null -> "terminal-result.dismiss"
            recoveryCapability != null -> "rank-surrender.mouse.left"
            else -> "mouse.left"
        }
        if (!ActionDispatchGate.allow(
                dispatchAction,
                recoveryCapability,
                terminalCleanupCapability,
            )
        ) return false
        val environmentValid = validateEnv(hwnd)
        if (e2eInputEnabled()) {
                logRoutineE2eInput {
                    "E2E_INPUT_CLICK_ATTEMPT pos=(${pos.x},${pos.y}) hwnd=$hwnd hwndValid=${hwndIsValid(hwnd)} " +
                    "foreground=robot-requested mode=$mouseMode working=${WorkTimeListener.working} " +
                    "mouseEnabled=${ConfigUtil.getBoolean(ConfigEnum.ENABLE_MOUSE)} envValid=$environmentValid"
                }
        }
        if (!environmentValid) {
            if (e2eInputEnabled()) log.warn { "E2E_INPUT_CLICK_SKIPPED envValid=false pos=$pos hwnd=$hwnd" }
            return false
        }
        if (validatePoint(pos)) {
            val lockWaitStartedAt = if (e2eInputEnabled()) System.nanoTime() else 0L
            val lockAcquired = if (e2eInputEnabled()) {
                logRoutineE2eInput { "E2E_INPUT_LOCK_WAIT pos=(${pos.x},${pos.y})" }
                try {
                    DRIVER_LOCK.tryLock(3000, TimeUnit.MILLISECONDS)
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    // A phase transition cancels queued E2E clicks so a new
                    // mode can own the driver.  The interruption is an
                    // expected cancellation, not an input failure.
                    log.info { "E2E_INPUT_LOCK_CANCELLED_PHASE_CHANGE pos=(${pos.x},${pos.y})" }
                    false
                }
            } else {
                DRIVER_LOCK.lock()
                true
            }
            if (e2eInputEnabled() && lockAcquired) {
                logRoutineE2eInput {
                    "E2E_INPUT_LOCK_ACQUIRED pos=(${pos.x},${pos.y}) waitMs=" +
                        "${((System.nanoTime() - lockWaitStartedAt) / 1_000_000L).coerceAtLeast(0L)}"
                }
            }
            if (!lockAcquired) {
                if (e2eInputEnabled()) {
                    if (!WorkTimeListener.working ||
                        Mode.currMode !== ModeEnum.GAMEPLAY ||
                        !WarEx.war.isMyTurn
                    ) {
                        log.info {
                            "E2E_INPUT_LOCK_SKIPPED_PHASE_CHANGED pos=(${pos.x},${pos.y})"
                        }
                    } else {
                        log.warn { "E2E_INPUT_LOCK_TIMEOUT pos=(${pos.x},${pos.y})" }
                    }
                }
                return false
            }
            try {
                if (!ActionDispatchGate.allow(
                        dispatchAction,
                        recoveryCapability,
                        terminalCleanupCapability,
                    )
                ) return false
                if (!WorkTimeListener.working && !ScriptStatus.testMode) return false

                if (e2eNativeClickEnabled() && hwnd != null) {
                    try {
                        if (!ActionDispatchGate.allow(
                                dispatchAction,
                                recoveryCapability,
                                terminalCleanupCapability,
                            )
                        ) return false
                        val foregroundFocused = focusE2EWindow(hwnd)
                        logRoutineE2eInput {
                            "E2E_INPUT_SENDINPUT_FOREGROUND hwnd=$hwnd confirmed=$foregroundFocused"
                        }
                        if (E2EInputRecoveryPolicy.decide(
                                attempt = E2EInputRecoveryPolicy.MAX_FOREGROUND_ATTEMPTS - 1,
                                windowValid = hwndIsValid(hwnd),
                                foregroundMatches = foregroundFocused,
                        ) == E2EInputRecoveryPolicy.Decision.BLOCK
                        ) {
                            LifecycleTrace.recordForegroundFailure(target = hwnd.toString())
                            log.warn {
                                "E2E_INPUT_SENDINPUT_BLOCKED hwnd=$hwnd " +
                                    "reason=foreground-unconfirmed input=not-sent"
                            }
                            return false
                        }
                        if (prevPoint != pos) {
                            moveNativeAlongCurve(prevPoint, pos, hwnd, mouseMode)
                        }
                        if (!ActionDispatchGate.allow(
                                dispatchAction,
                                recoveryCapability,
                                terminalCleanupCapability,
                            )
                        ) return false
                        val sent = sendE2eWindowsClick(pos)
                        log.info {
                            "E2E_INPUT_SENDINPUT_SENT pos=(${pos.x},${pos.y}) hwnd=$hwnd " +
                                "mode=$mouseMode accepted=$sent"
                        }
                        savePos(pos)
                        return sent
                    } catch (error: Throwable) {
                        log.error(error) {
                            "E2E_INPUT_NATIVE_FAILED pos=(${pos.x},${pos.y}) hwnd=$hwnd"
                        }
                        return false
                    }
                }

                if (e2eInputEnabled() && hwnd != null &&
                    clickWithE2ERobot(
                        pos,
                        hwnd,
                        recoveryCapability = recoveryCapability,
                        dispatchActionOverride = dispatchActionOverride,
                    )
                ) {
                    savePos(pos)
                    return true
                }

                if (e2eInputEnabled()) {
                    // Never call CSystemDll from the E2E harness.  A failure
                    // in that native path can disappear the whole JVM with no
                    // Java exception, which was the signature under test.
                    if (Thread.currentThread().isInterrupted ||
                        Mode.currMode !== ModeEnum.GAMEPLAY ||
                        !WarEx.war.isMyTurn
                    ) {
                        log.info {
                            "E2E_INPUT_SKIPPED_PHASE_CHANGED pos=(${pos.x},${pos.y}) hwnd=$hwnd"
                        }
                    } else {
                        LifecycleTrace.recordForegroundFailure(target = hwnd?.toString() ?: "none")
                        log.error {
                            "E2E_INPUT_FAILED_NO_NATIVE_FALLBACK pos=(${pos.x},${pos.y}) hwnd=$hwnd"
                        }
                    }
                    return false
                }

                if (prevPoint != pos) {
                    moveNativeAlongCurve(prevPoint, pos, hwnd, mouseMode)
                }
                if (!ActionDispatchGate.allow("$dispatchAction.before-native", recoveryCapability)) return false
                CSystemDll.INSTANCE.leftClick(pos.x.toLong(), pos.y.toLong(), hwnd, mouseMode)
                if (e2eInputEnabled()) {
                    log.info { "E2E_INPUT_NATIVE_SENT pos=(${pos.x},${pos.y}) hwnd=$hwnd mode=$mouseMode" }
                }
                savePos(pos)
                return true
            } finally {
                DRIVER_LOCK.unlock()
            }
        }
        return false
    }

    /**
     * Use the configured MESSAGE semantics for the Battle.net startup button
     * when safe-native/E2E would otherwise route the generic click through
     * foreground Robot input. A successful PostMessage only means Windows
     * queued the message; GameStarter separately confirms actual game launch.
     */
    internal fun postStartupWindowMessageClick(pos: Point, hwnd: HWND?): Boolean {
        if (!ActionDispatchGate.allow("startup.platform.message")) return false
        if (!ScriptStatus.testMode &&
            (!WorkTimeListener.working || !ConfigUtil.getBoolean(ConfigEnum.ENABLE_MOUSE))
        ) {
            log.warn { "PLATFORM_MESSAGE_STARTUP_BLOCKED reason=work-or-mouse-disabled" }
            return false
        }
        if (hwnd == null || !User32.INSTANCE.IsWindow(hwnd) || !User32.INSTANCE.IsWindowVisible(hwnd)) {
            log.warn { "PLATFORM_MESSAGE_STARTUP_BLOCKED reason=launcher-window-not-visible hwnd=$hwnd" }
            return false
        }

        val ownerPid = IntByReference()
        User32.INSTANCE.GetWindowThreadProcessId(hwnd, ownerPid)
        val ownerImagePath = Win32ProcessImagePath.query(ownerPid.value)
        val ownerImage = WindowMessageClickPolicy.executableName(ownerImagePath)
        val configuredPlatformPath = ConfigUtil.getString(ConfigEnum.PLATFORM_PATH)
        val signatureEvidence = ownerImagePath?.let(WindowsAuthenticodeEvidenceProvider::inspect)
        val ownerDecision = BattleNetOwnerIdentityPolicy.evaluate(
            configuredPlatformPath,
            ownerImagePath,
            signatureEvidence,
        )
        if (!ownerDecision.allowed) {
            log.warn {
                "PLATFORM_MESSAGE_STARTUP_BLOCKED reason=launcher-window-owner-unverified " +
                    "detail=${ownerDecision.reason} hwnd=$hwnd ownerPid=${ownerPid.value} " +
                    "ownerExecutable=${ownerImage ?: "unknown"} signatureStatus=${signatureEvidence?.status ?: "unknown"}"
            }
            return false
        }
        log.info {
            "PLATFORM_MESSAGE_OWNER_VERIFIED hwnd=$hwnd ownerPid=${ownerPid.value} " +
                "ownerExecutable=${ownerImage ?: "unknown"} signer=${signatureEvidence?.signerSimpleName} " +
                "identity=${ownerDecision.reason}"
        }

        val clientRect = WinDef.RECT()
        if (!User32.INSTANCE.GetClientRect(hwnd, clientRect)) {
            log.warn { "PLATFORM_MESSAGE_STARTUP_BLOCKED reason=client-rect-unavailable hwnd=$hwnd" }
            return false
        }
        val width = clientRect.right - clientRect.left
        val height = clientRect.bottom - clientRect.top
        if (!WindowMessageClickPolicy.isInsideClient(pos.x, pos.y, width, height)) {
            log.warn {
                "PLATFORM_MESSAGE_STARTUP_BLOCKED reason=point-outside-client " +
                    "point=(${pos.x},${pos.y}) client=${width}x$height hwnd=$hwnd"
            }
            return false
        }
        val packed = WindowMessageClickPolicy.packClientPoint(pos.x, pos.y) ?: return false
        val lParam = WinDef.LPARAM(packed)
        val dispatch = StartupWindowMessageDispatch.click(hwnd, lParam) { target, message, wParam, point ->
            User32PostMessageDll.INSTANCE.PostMessageW(target, message, wParam, point)
        }
        log.info {
            "PLATFORM_MESSAGE_STARTUP_INPUT point=(${pos.x},${pos.y}) hwnd=$hwnd " +
                "messagesQueued=${dispatch.allMessagesPosted} " +
                "move=${dispatch.mouseMovePosted} down=${dispatch.mouseDownPosted} up=${dispatch.mouseUpPosted} " +
                "nativeBindingFailure=${dispatch.nativeBindingFailure} acceptance=not-confirmed"
        }
        return dispatch.allMessagesPosted
    }

    fun rightButtonClick(hwnd: HWND?) {
        rightButtonClick(prevPoint, hwnd)
    }

    fun rightButtonClick(
        pos: Point,
        hwnd: HWND?,
        mouseMode: Int = effectiveMouseMode(),
    ) {
        if (!ActionDispatchGate.allow("mouse.right")) return
        if (!validateEnv(hwnd) || Mode.currMode !== ModeEnum.GAMEPLAY) return

        if (validatePoint(pos)) {
            DRIVER_LOCK.lock()
            try {
                if (!ActionDispatchGate.allow("mouse.right.locked")) return
                if ((!WorkTimeListener.working || Mode.currMode !== ModeEnum.GAMEPLAY) && !ScriptStatus.testMode) return

                if (e2eInputEnabled() && hwnd != null && clickWithE2ERobot(pos, hwnd, InputEvent.BUTTON3_DOWN_MASK)) {
                    savePos(pos)
                    return
                }
                if (e2eInputEnabled()) return

                if (prevPoint != pos) {
                    moveNativeAlongCurve(prevPoint, pos, hwnd, mouseMode)
                }
                if (!ActionDispatchGate.allow("mouse.right.before-native")) return
                CSystemDll.INSTANCE.rightClick(pos.x.toLong(), pos.y.toLong(), hwnd, mouseMode)
                savePos(pos)
            } finally {
                DRIVER_LOCK.unlock()
            }
        }
    }

    fun moveMouseByHuman(
        endPos: Point,
        hwnd: HWND?,
    ) {
        moveMouseByHuman(null, endPos, hwnd)
    }

    private fun validateEnv(hwnd: HWND?): Boolean {
        if (ScriptStatus.testMode) return true
//        选择卡牌时间只让特定线程执行
        if (WarEx.war.isChooseCardTime && !Thread.currentThread().isDiscoverCardThread()) return false
        hwnd ?: return false
        return ConfigUtil.getBoolean(ConfigEnum.ENABLE_MOUSE) && WorkTimeListener.working
    }

    internal fun shouldDispatchE2ERobotInput(
        foregroundConfirmed: Boolean,
        workerInterrupted: Boolean,
    ): Boolean = foregroundConfirmed && !workerInterrupted

    private fun isVisibleForegroundOfTarget(target: HWND, foreground: HWND?): Boolean {
        if (foreground == null || !User32.INSTANCE.IsWindow(target) || !User32.INSTANCE.IsWindow(foreground)) {
            return false
        }
        if (!User32.INSTANCE.IsWindowVisible(target) || !User32.INSTANCE.IsWindowVisible(foreground)) {
            return false
        }
        val targetPid = windowProcessId(target)
        val foregroundPid = windowProcessId(foreground)
        return GameWindowReadiness.sameVisibleGameProcess(
            targetVisible = true,
            foregroundVisible = true,
            targetPid = targetPid,
            foregroundPid = foregroundPid,
        )
    }

    private fun windowProcessId(hwnd: HWND): Int {
        val pid = IntByReference()
        User32.INSTANCE.GetWindowThreadProcessId(hwnd, pid)
        return pid.value
    }

    /**
     * 鼠标移动
     */
    fun moveMouseByHuman(
        startPos: Point?,
        endPos: Point,
        hwnd: HWND?,
        mouseMode: Int = effectiveMouseMode(),
    ) {
        if (!ActionDispatchGate.allow("mouse.move")) return
        if (!validateEnv(hwnd)) return

        DRIVER_LOCK.lock()
        try {
            if (!ActionDispatchGate.allow("mouse.move.locked")) return
            if (!WorkTimeListener.working && !ScriptStatus.testMode) return

            if (validatePoint(startPos)) {
                val requestedStart = startPos!!
                if (prevPoint != requestedStart) {
                    moveNativeAlongCurve(prevPoint, requestedStart, hwnd, mouseMode)
                }
                if (validatePoint(endPos) && requestedStart != endPos) {
                    SystemUtil.delayShort()
                    moveNativeAlongCurve(requestedStart, endPos, hwnd, mouseMode)
                    savePos(endPos)
                }
            } else if (validatePoint(prevPoint) && prevPoint != endPos) {
                moveNativeAlongCurve(prevPoint, endPos, hwnd, mouseMode)
                savePos(endPos)
            }
        } finally {
            DRIVER_LOCK.unlock()
        }
    }
}
