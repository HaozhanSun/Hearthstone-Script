package club.xiaojiawei.hsscript.status

import club.xiaojiawei.hsscript.consts.ROOT_PATH
import club.xiaojiawei.hsscript.controller.javafx.MainController
import club.xiaojiawei.hsscript.enums.WindowEnum
import club.xiaojiawei.hsscript.utils.WindowUtil
import club.xiaojiawei.hsscriptbase.config.log
import club.xiaojiawei.hsscriptbase.const.BuildChannel
import club.xiaojiawei.hsscriptbase.const.BuildInfo
import com.fasterxml.jackson.databind.ObjectMapper
import javafx.application.Platform
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipFile
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Channel-scoped (stable/beta/RC) local UI diagnostics command. It never sends input to Hearthstone. */
object BetaUiCommandWatcher {
    const val REQUEST_FILE_NAME = "beta-ui.request"
    const val RESPONSE_FILE_NAME = "beta-ui.response"
    private val started = AtomicBoolean(false)
    private val mapper = ObjectMapper()

    fun start() {
        if (!BuildChannel.isBridgeChannel(BuildInfo.RELEASE_CHANNEL) || !started.compareAndSet(false, true)) return
        Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "Beta UI Command Watcher").apply { isDaemon = true }
        }.scheduleWithFixedDelay(::poll, 250, 250, TimeUnit.MILLISECONDS)
        log.info { "BETA_UI_COMMAND_WATCHER_STARTED" }
    }

    internal fun requestPath(root: String = ROOT_PATH): Path = Path.of(root, REQUEST_FILE_NAME)
    internal fun responsePath(root: String = ROOT_PATH): Path = Path.of(root, RESPONSE_FILE_NAME)

    private fun poll() {
        val path = requestPath()
        if (!Files.isRegularFile(path)) return
        val content = runCatching {
            Files.readString(path, StandardCharsets.UTF_8).also { Files.deleteIfExists(path) }
        }.getOrElse { log.warn(it) { "BETA_UI_COMMAND_READ_FAILED" }; return }
        val request = runCatching { BetaUiCommandCodec.parse(content) }.getOrElse {
            write(BetaUiCommandResponse("invalid", false, it.message ?: "malformed-request", ProcessHandle.current().pid(), ""))
            return
        }
        val runtime = runtimeIdentity()
        val reject = if (runtime == null) "runtime-identity-unavailable" else BetaUiCommandPolicy.validate(
            request,
            ProcessHandle.current().pid(),
            runtime.deploymentId,
            System.currentTimeMillis(),
            BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL),
        )
        if (reject != null) {
            write(response(request.requestId, false, reject, runtime))
            return
        }
        Platform.runLater {
            val stage = WindowUtil.getStage(WindowEnum.MAIN)
            if (stage == null) {
                write(response(request.requestId, false, "beta-window-unavailable", runtime))
                return@runLater
            }
            stage.show()
            stage.isIconified = false
            stage.toFront()
            if (request.operation == BetaUiCommandPolicy.SHOW_LOG) {
                (WindowUtil.getController(WindowEnum.MAIN) as? MainController)?.showLogPanelFromCommand()
                    ?: run {
                        write(response(request.requestId, false, "log-panel-controller-unavailable", runtime))
                        return@runLater
                    }
            }
            val hwnd = WindowUtil.getHWND(stage)
            if (hwnd == 0L) {
                write(response(request.requestId, false, "beta-window-hwnd-unavailable", runtime))
            } else {
                write(response(request.requestId, true, "ok", runtime, hwnd, stage.title))
            }
        }
    }

    /** Current app JAR must be the exact manifest artifact and checksum. */
    private fun runtimeIdentity(): BetaUiRuntimeIdentity? = runCatching {
        val channel = BuildChannel.identityToken(BuildInfo.RELEASE_CHANNEL)
        if (!BuildChannel.isBridgeChannel(channel)) return null
        val root = Path.of(ROOT_PATH).toRealPath()
        require(root.fileName.toString() == BuildChannel.runtimeDirectoryName(channel)) { "channel-root-mismatch" }
        val manifestPath = root.resolve("deployment-manifest.json")
        val manifest = mapper.readTree(Files.readAllBytes(manifestPath))
        require(manifest.path("releaseChannel").asText() == channel) { "channel-manifest-mismatch" }
        require(manifest.path("runtimeDirectoryName").asText() == BuildChannel.runtimeDirectoryName(channel)) { "channel-manifest-root-mismatch" }
        require(manifest.path("buildTimestampPacific").asText() == BuildInfo.BUILD_TIMESTAMP_PACIFIC)
        val jar = root.resolve(manifest.path("appJar").asText()).toRealPath()
        require(jar.startsWith(root)) { "manifest-app-path-escapes-runtime" }
        val loadedJar = Path.of(BetaUiCommandWatcher::class.java.protectionDomain.codeSource.location.toURI()).toRealPath()
        require(jar == loadedJar) { "loaded-app-artifact-mismatch" }
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(jar).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        require(hash.equals(manifest.path("appJarSha256").asText(), ignoreCase = true)) { "manifest-app-hash-mismatch" }
        val embedded = Properties().also { properties ->
            ZipFile(jar.toFile()).use { zip ->
                val entry = requireNotNull(zip.getEntry("build.info")) { "embedded-build-info-missing" }
                zip.getInputStream(entry).use(properties::load)
            }
        }
        require(embedded.getProperty("version") == BuildInfo.VERSION)
        require(embedded.getProperty("artifactId") == BuildInfo.ARTIFACT_ID)
        require(embedded.getProperty("channel") == channel)
        require(embedded.getProperty("buildTimestampPacific") == BuildInfo.BUILD_TIMESTAMP_PACIFIC)
        val deploymentId = manifest.path("deploymentId").asText().takeIf(String::isNotBlank)
            ?: error("manifest-deployment-id-missing")
        BetaUiRuntimeIdentity(
            deploymentId = deploymentId,
            buildVersion = BuildInfo.VERSION,
            artifactId = BuildInfo.ARTIFACT_ID,
            buildTimestampPacific = BuildInfo.BUILD_TIMESTAMP_PACIFIC,
            appJarSha256 = hash,
        )
    }.getOrElse { log.warn(it) { "BETA_UI_COMMAND_IDENTITY_REJECTED reason=${it.message}" }; null }

    private fun response(
        requestId: String,
        accepted: Boolean,
        reason: String,
        identity: BetaUiRuntimeIdentity?,
        hwnd: Long? = null,
        title: String? = null,
    ) = BetaUiCommandResponse(
        requestId = requestId,
        accepted = accepted,
        reason = reason,
        processId = ProcessHandle.current().pid(),
        deploymentId = identity?.deploymentId.orEmpty(),
        hwnd = hwnd,
        windowTitle = title,
        buildVersion = identity?.buildVersion,
        artifactId = identity?.artifactId,
        buildTimestampPacific = identity?.buildTimestampPacific,
        appJarSha256 = identity?.appJarSha256,
    )

    private fun write(response: BetaUiCommandResponse) {
        val path = responsePath()
        val temp = path.resolveSibling(".${path.fileName}.${response.requestId}.tmp")
        runCatching {
            Files.writeString(temp, BetaUiCommandCodec.encode(response), StandardCharsets.UTF_8)
            Files.move(temp, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        }.onFailure { Files.deleteIfExists(temp); log.warn(it) { "BETA_UI_COMMAND_RESPONSE_FAILED" } }
    }
}
