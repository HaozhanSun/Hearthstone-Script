package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscript.utils.GameUtil
import club.xiaojiawei.hsscript.consts.GAME_WAR_LOG_NAME
import club.xiaojiawei.hsscript.bean.single.WarEx
import club.xiaojiawei.hsscript.listener.log.PowerLogListener
import club.xiaojiawei.hsscriptbase.config.log
import club.xiaojiawei.hsscriptbase.enums.ModeEnum
import club.xiaojiawei.hsscriptbase.enums.WarPhaseEnum
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.Robot
import java.io.File

internal data class AuthorizedGameWindowFrame(
    val image: java.awt.image.BufferedImage,
    val bounds: Rectangle,
    val evidence: ScreenRecoveryCaptureEvidence,
)

/**
 * Capture-authorization dedupe: owner/process-name resolution repeats the
 * same key many times per probe (63 grid points, every top-level window).
 * Resolve each distinct key once, including null results; order and null
 * keys are preserved so authorization evidence is byte-identical.
 */
internal object CaptureAuthorizationDedupe {
    fun <K, V> resolveAll(keys: List<K?>, resolve: (K) -> V?): List<V?> {
        val cache = HashMap<K, V?>()
        return keys.map { key ->
            when {
                key == null -> null
                cache.containsKey(key) -> cache[key]
                else -> resolve(key).also { cache[key] = it }
            }
        }
    }
}

/** Captures only the current game's client rectangle and rejects foreign pixels/occlusion. */
internal object ScreenRecoveryWindowCapture {
    private const val GA_ROOT = WinUser.GA_ROOT

    private interface CaptureUser32 : StdCallLibrary {
        fun ClientToScreen(hwnd: WinDef.HWND?, point: WinDef.POINT): Boolean
        fun WindowFromPoint(point: WinDef.POINT.ByValue): WinDef.HWND?

        companion object {
            val INSTANCE: CaptureUser32 by lazy {
                Native.load("user32", CaptureUser32::class.java)
            }
        }
    }

    fun capture(
        hwnd: WinDef.HWND?,
        purpose: ScreenRecoveryCapturePurpose = ScreenRecoveryCapturePurpose.SCREEN_STATE_RECOVERY,
        staleForMs: Long = 0L,
    ): AuthorizedGameWindowFrame? {
        if (GraphicsEnvironment.isHeadless()) return reject("headless-environment", hwnd)
        if (hwnd == null || !User32.INSTANCE.IsWindow(hwnd) || !User32.INSTANCE.IsWindowVisible(hwnd)) {
            return reject("game-window-missing-or-hidden", hwnd)
        }
        val authorizationStarted = ResultCapturePhaseTrace.start()
        val targetWindowVisibleBefore = User32.INSTANCE.IsWindowVisible(hwnd)
        // One verified-window result feeds both the gate below and the
        // session-readiness check; it was previously resolved twice.
        val gameWindowVerified = GameUtil.isAliveOfGame() && GameUtil.isVerifiedCurrentGameWindow(hwnd)
        if (!gameWindowVerified) {
            return reject("current-game-window-unverified", hwnd)
        }

        val target = identity(hwnd) ?: return reject("target-identity-unavailable", hwnd)
        val currentPidBefore = GameUtil.findGameProcessIdForDiagnostics()
        if (currentPidBefore != target.processId.toLong()) {
            return reject("target-pid-not-current-game", hwnd, "targetPid=${target.processId} currentPid=$currentPidBefore")
        }
        val attachedPowerLog = PowerLogListener.logFile
        val currentPowerLog = GameUtil.getLatestLogDir()?.resolve(GAME_WAR_LOG_NAME)
        val currentPowerLogReady = CurrentGameScreenReadinessPolicy.isReady(
            gameWindowVerified = gameWindowVerified,
            attachedPowerLogPath = attachedPowerLog?.path(),
            currentSessionPowerLogPath = currentPowerLog?.absolutePath,
            powerLogLength = attachedPowerLog?.length() ?: 0L,
        )
        val preSessionQueueModalBefore = preSessionQueueModalContext(purpose)
        val preSessionMatchmakingBefore = preSessionMatchmakingContext(purpose)
        val preSessionStaleProbeBefore = preSessionStaleProbeContext(purpose, staleForMs, currentPowerLogReady)
        val preSessionIdleProbeBefore = ScreenRecoveryCapturePurposePolicy
            .allowsPreSessionIdleClientProbe(purpose, currentPowerLogReady, staleForMs)
        val preSessionStartupProbeBefore = ScreenRecoveryCapturePurposePolicy
            .allowsPreSessionStartupClientProbe(purpose, currentPowerLogReady)
        val noActiveQueueEvidenceBefore = !LifecycleTrace.hasRecentActiveMatchmakingScreen() &&
            !LifecycleTrace.hasRecentMatchmakingInputIntent()
        val preSessionYoggProbeBefore = ScreenRecoveryCapturePurposePolicy.allowsPreSessionYoggProbe(
            purpose, currentPowerLogReady, WarEx.inWar, noActiveQueueEvidenceBefore,
        )
        if (!currentPowerLogReady && !preSessionQueueModalBefore && !preSessionMatchmakingBefore &&
            !preSessionStaleProbeBefore && !preSessionIdleProbeBefore && !preSessionStartupProbeBefore &&
            !preSessionYoggProbeBefore
        ) {
            return reject(
                "current-game-session-not-ready",
                hwnd,
                "powerLog=${attachedPowerLog?.path() ?: "none"} " +
                    "currentPowerLog=${currentPowerLog?.absolutePath ?: "none"} " +
                    "powerLogLength=${attachedPowerLog?.length() ?: 0L}",
            )
        }
        if (!currentPowerLogReady) {
            log.info {
                "SCREEN_RECOVERY_CAPTURE_PRESESSION purpose=${purpose.name} " +
                    "matchmakingIntent=$preSessionMatchmakingBefore " +
                    "staleClientProbe=$preSessionStaleProbeBefore " +
                    "idleClientProbe=$preSessionIdleProbeBefore " +
                    "startupClientProbe=$preSessionStartupProbeBefore " +
                    "startupYoggProbe=$preSessionYoggProbeBefore " +
                    "authority=current-pid-window-foreground-pixel-ownership " +
                    "powerLog=${attachedPowerLog?.path() ?: "none"} " +
                    "currentPowerLog=${currentPowerLog?.absolutePath ?: "none"} " +
                    "powerLogLength=${attachedPowerLog?.length() ?: 0L}"
            }
        }
        val clientBounds = clientBoundsOnScreen(hwnd)
            ?: return reject("native-client-bounds-unavailable", hwnd)
        val deviceBounds = GraphicsEnvironment.getLocalGraphicsEnvironment()
            .screenDevices.map { it.defaultConfiguration.bounds }
        if (deviceBounds.none { it.contains(clientBounds) }) {
            return reject("client-bounds-not-contained-by-one-display", hwnd, "clientBounds=$clientBounds")
        }
        val foreignSurfaceReason = detectForeignFullscreenSurface(
            target = target,
            clientBounds = clientBounds,
            displays = deviceBounds,
        )

        val foregroundBefore = identity(User32.INSTANCE.GetForegroundWindow())
        val ownersBefore = sampleVisibleOwners(clientBounds)
        ResultCapturePhaseTrace.finish(ResultCapturePhaseTrace.Phase.AUTHORIZATION, authorizationStarted)
        val image = runCatching {
            runCaptureIfForeignSurfaceClear(hwnd, foreignSurfaceReason) {
                ResultCapturePhaseTrace.measure(ResultCapturePhaseTrace.Phase.SCREEN_CAPTURE) {
                    Robot().createScreenCapture(clientBounds)
                }
            }
        }.getOrElse { error ->
            log.warn(error) {
                "SCREEN_RECOVERY_CAPTURE_REJECTED reason=robot-capture-failed hwnd=$hwnd " +
                    "clientBounds=$clientBounds"
            }
            return null
        } ?: return null
        val authorizationAfterStarted = ResultCapturePhaseTrace.start()
        val ownersAfter = sampleVisibleOwners(clientBounds)
        val foregroundAfter = identity(User32.INSTANCE.GetForegroundWindow())
        val currentPidAfter = GameUtil.findGameProcessIdForDiagnostics()
        val processStillAlive = GameUtil.isAliveOfGame() && currentPidAfter == target.processId.toLong()
        val targetWindowVisibleAfter = User32.INSTANCE.IsWindowVisible(hwnd)
        val preSessionQueueModalAfter = preSessionQueueModalContext(purpose)
        val preSessionMatchmakingAfter = preSessionMatchmakingContext(purpose)
        val preSessionStaleProbeAfter = preSessionStaleProbeContext(purpose, staleForMs, currentPowerLogReady)
        val preSessionIdleProbeAfter = ScreenRecoveryCapturePurposePolicy
            .allowsPreSessionIdleClientProbe(purpose, currentPowerLogReady, staleForMs)
        val preSessionStartupProbeAfter = ScreenRecoveryCapturePurposePolicy
            .allowsPreSessionStartupClientProbe(purpose, currentPowerLogReady)
        val noActiveQueueEvidenceAfter = !LifecycleTrace.hasRecentActiveMatchmakingScreen() &&
            !LifecycleTrace.hasRecentMatchmakingInputIntent()
        val preSessionYoggProbeAfter = ScreenRecoveryCapturePurposePolicy.allowsPreSessionYoggProbe(
            purpose, currentPowerLogReady, WarEx.inWar, noActiveQueueEvidenceAfter,
        )
        val evidence = ScreenRecoveryCaptureEvidence(
            processAlive = processStillAlive,
            currentSessionReady = currentPowerLogReady,
            target = target,
            foregroundBefore = foregroundBefore,
            foregroundAfter = foregroundAfter,
            clientBounds = clientBounds,
            captureBounds = clientBounds,
            imageWidth = image.width,
            imageHeight = image.height,
            visibleOwnersBefore = ownersBefore,
            visibleOwnersAfter = ownersAfter,
            purpose = purpose,
            preSessionQueueModalAuthorized = preSessionQueueModalBefore && preSessionQueueModalAfter,
            preSessionMatchmakingAuthorized = preSessionMatchmakingBefore && preSessionMatchmakingAfter,
            preSessionStaleClientProbeAuthorized = preSessionStaleProbeBefore && preSessionStaleProbeAfter,
            preSessionIdleClientProbeAuthorized = preSessionIdleProbeBefore && preSessionIdleProbeAfter,
            preSessionStartupClientProbeAuthorized = preSessionStartupProbeBefore && preSessionStartupProbeAfter,
            preSessionYoggProbeAuthorized = preSessionYoggProbeBefore && preSessionYoggProbeAfter,
            currentGameProcessId = currentPidAfter,
            targetWindowVisibleBefore = targetWindowVisibleBefore,
            targetWindowVisibleAfter = targetWindowVisibleAfter,
        )
        val reason = ScreenRecoveryCaptureAuthority.failureReason(evidence)
        ResultCapturePhaseTrace.finish(ResultCapturePhaseTrace.Phase.AUTHORIZATION, authorizationAfterStarted)
        log.info {
            "GAME_WINDOW_PIXEL_AUTHORITY hwnd=$hwnd targetPid=${target.processId} " +
                "clientBounds=$clientBounds source=robot-client-window image=${image.width}x${image.height} " +
                "foregroundBefore=${foregroundBefore?.rootWindow ?: "none"} " +
                "foregroundAfter=${foregroundAfter?.rootWindow ?: "none"} " +
                "targetCoverageBefore=${coverage(ownersBefore, target)} " +
                "targetCoverageAfter=${coverage(ownersAfter, target)} " +
                "purpose=${purpose.name} accepted=${reason == null} " +
                "reason=${reason ?: "exact-client-visible"}"
        }
        if (reason != null) {
            log.warn {
                "SCREEN_RECOVERY_CAPTURE_REJECTED hwnd=$hwnd reason=$reason " +
                    "targetPid=${target.processId} clientBounds=$clientBounds"
            }
            return null
        }
        return AuthorizedGameWindowFrame(image, clientBounds, evidence)
    }

    private fun preSessionQueueModalContext(purpose: ScreenRecoveryCapturePurpose): Boolean =
        ScreenRecoveryCapturePurposePolicy.allowsPreSessionQueueModal(
            purpose = purpose,
            tournamentMode = Mode.currMode === ModeEnum.TOURNAMENT,
            activeGame = WarEx.inWar,
            mulligan = WarEx.war.currentPhase == WarPhaseEnum.REPLACE_CARD,
            terminal = GameUtil.isTerminalGameState(),
        )

    private fun preSessionMatchmakingContext(purpose: ScreenRecoveryCapturePurpose): Boolean =
        ScreenRecoveryCapturePurposePolicy.allowsPreSessionMatchmaking(
            purpose = purpose,
            tournamentMode = Mode.currMode === ModeEnum.TOURNAMENT,
            activeGame = WarEx.inWar,
            mulligan = WarEx.war.currentPhase == WarPhaseEnum.REPLACE_CARD,
            terminal = GameUtil.isTerminalGameState(),
            recentInputIntent = LifecycleTrace.hasRecentMatchmakingInputIntent(),
        )

    private fun preSessionStaleProbeContext(
        purpose: ScreenRecoveryCapturePurpose,
        staleForMs: Long,
        warModelAuthoritative: Boolean,
    ): Boolean =
        ScreenRecoveryCapturePurposePolicy.allowsPreSessionStaleClientProbe(
            purpose = purpose,
            // A stale in-memory WAR model is not authoritative when the
            // attached log is absent, empty, or belongs to another session.
            nonGameplayScreen = true,
            activeGame = warModelAuthoritative && WarEx.inWar,
            mulligan = warModelAuthoritative && WarEx.war.currentPhase == WarPhaseEnum.REPLACE_CARD,
            terminal = warModelAuthoritative && GameUtil.isTerminalGameState(),
            stuckForMs = staleForMs,
            warModelAuthoritative = warModelAuthoritative,
        )

    private fun clientBoundsOnScreen(hwnd: WinDef.HWND): Rectangle? = runCatching {
        val client = WinDef.RECT()
        if (!User32.INSTANCE.GetClientRect(hwnd, client)) return null
        val topLeft = WinDef.POINT().apply { x = client.left; y = client.top }
        val bottomRight = WinDef.POINT().apply { x = client.right; y = client.bottom }
        if (!CaptureUser32.INSTANCE.ClientToScreen(hwnd, topLeft) ||
            !CaptureUser32.INSTANCE.ClientToScreen(hwnd, bottomRight)
        ) return null
        val width = bottomRight.x - topLeft.x
        val height = bottomRight.y - topLeft.y
        if (width <= 0 || height <= 0) return null
        Rectangle(topLeft.x, topLeft.y, width, height)
    }.getOrNull()

    private fun sampleVisibleOwners(bounds: Rectangle): List<CapturedWindowIdentity?> {
        val hits = ScreenRecoveryCaptureAuthority.samplePoints(bounds).map { point ->
            runCatching {
                CaptureUser32.INSTANCE.WindowFromPoint(WinDef.POINT.ByValue(point.x, point.y))
            }.getOrNull()
        }
        // Most grid points hit the same window; resolve its root/PID once.
        val hitByKey = hits.filterNotNull().associateBy { Pointer.nativeValue(it.pointer) }
        return CaptureAuthorizationDedupe.resolveAll(
            hits.map { hit -> hit?.let { Pointer.nativeValue(it.pointer) } },
        ) { key -> identity(hitByKey[key]) }
    }

    private fun detectForeignFullscreenSurface(
        target: CapturedWindowIdentity,
        clientBounds: Rectangle,
        displays: List<Rectangle>,
    ): String? {
        val fillsDisplay = displays.any { display ->
            clientBounds.contains(display) &&
                clientBounds.width >= (display.width * 0.95).toInt() &&
                clientBounds.height >= (display.height * 0.95).toInt()
        }
        if (!fillsDisplay) return null

        data class RawSurface(
            val rootWindow: Long,
            val processId: Int,
            val bounds: Rectangle,
            val enumerationOrder: Int,
        )
        val rawSurfaces = mutableListOf<RawSurface>()
        var order = 0
        val enumerated = runCatching {
            User32.INSTANCE.EnumWindows(WinUser.WNDENUMPROC { candidate, _ ->
                val currentOrder = order++
                val root = User32.INSTANCE.GetAncestor(candidate, GA_ROOT) ?: candidate
                val candidateIdentity = identity(root) ?: return@WNDENUMPROC true
                val rect = WinDef.RECT()
                if (!User32.INSTANCE.IsWindowVisible(root) || !User32.INSTANCE.GetWindowRect(root, rect)) {
                    return@WNDENUMPROC true
                }
                rawSurfaces += RawSurface(
                    rootWindow = candidateIdentity.rootWindow,
                    processId = candidateIdentity.processId,
                    bounds = Rectangle(
                        rect.left,
                        rect.top,
                        rect.right - rect.left,
                        rect.bottom - rect.top,
                    ),
                    enumerationOrder = currentOrder,
                )
                true
            }, null)
        }.getOrDefault(false)
        // ProcessHandle command lookup is the expensive part and repeats per
        // window; resolve each distinct PID once.
        val processNames = CaptureAuthorizationDedupe.resolveAll(rawSurfaces.map { it.processId }) { pid ->
            runCatching {
                ProcessHandle.of(pid.toLong())
                    .filter { it.isAlive }
                    .flatMap { it.info().command() }
                    .map { File(it).name }
                    .orElse(null)
            }.getOrNull()
        }
        val surfaces = rawSurfaces.mapIndexed { index, raw ->
            VisibleWindowSurface(
                rootWindow = raw.rootWindow,
                processId = raw.processId,
                processName = processNames[index],
                visible = true,
                bounds = raw.bounds,
                enumerationOrder = raw.enumerationOrder,
            )
        }
        if (!enumerated) return "top-level-surface-enumeration-failed"
        return foreignFullscreenSurfaceReason(
            target = target,
            clientBounds = clientBounds,
            surfaces = surfaces,
        )
    }

    /** Shared production decision seam for deterministic capture-authority tests. */
    internal fun foreignFullscreenSurfaceReason(
        target: CapturedWindowIdentity,
        clientBounds: Rectangle,
        surfaces: List<VisibleWindowSurface>,
    ): String? {
        if (clientBounds.width < 400 || clientBounds.height < 300) return null
        return ScreenRecoveryCaptureAuthority.foreignFullscreenSurfaceReason(
            target = target,
            clientBounds = clientBounds,
            surfaces = surfaces,
        )
    }

    /**
     * Production capture must pass this gate before Robot can produce pixels.
     * Keeping the check around the capture lambda gives tests a deterministic
     * consumer boundary without opening a real game window.
     */
    internal fun <T> runCaptureIfForeignSurfaceClear(
        hwnd: WinDef.HWND?,
        foreignSurfaceReason: String?,
        capture: () -> T,
    ): T? {
        if (foreignSurfaceReason != null) {
            return reject("foreign-fullscreen-surface", hwnd, foreignSurfaceReason)
        }
        return capture()
    }

    private fun identity(hwnd: WinDef.HWND?): CapturedWindowIdentity? = runCatching {
        if (hwnd == null || !User32.INSTANCE.IsWindow(hwnd)) return null
        val root = User32.INSTANCE.GetAncestor(hwnd, GA_ROOT) ?: hwnd
        val pid = IntByReference()
        User32.INSTANCE.GetWindowThreadProcessId(root, pid)
        CapturedWindowIdentity(Pointer.nativeValue(root.pointer), pid.value)
    }.getOrNull()

    private fun coverage(owners: List<CapturedWindowIdentity?>, target: CapturedWindowIdentity): String =
        "%.2f".format(ScreenRecoveryCaptureAuthority.targetRatio(owners, target))

    private fun reject(reason: String, hwnd: WinDef.HWND?, detail: String = ""): Nothing? {
        log.warn {
            "SCREEN_RECOVERY_CAPTURE_REJECTED hwnd=${hwnd ?: "none"} reason=$reason " +
                detail.takeIf(String::isNotBlank).orEmpty()
        }
        return null
    }
}
