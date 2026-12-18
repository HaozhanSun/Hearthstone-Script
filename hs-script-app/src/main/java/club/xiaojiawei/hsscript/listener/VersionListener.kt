package club.xiaojiawei.hsscript.listener

import club.xiaojiawei.hsscript.bean.DownloaderParam
import club.xiaojiawei.hsscript.bean.Release
import club.xiaojiawei.hsscript.bean.ResumeDownloader
import club.xiaojiawei.hsscript.bean.single.repository.GiteeRepository
import club.xiaojiawei.hsscript.consts.*
import club.xiaojiawei.hsscript.enums.ConfigEnum
import club.xiaojiawei.hsscript.enums.VersionTypeEnum
import club.xiaojiawei.hsscript.status.PauseStatus
import club.xiaojiawei.hsscript.status.ScriptStatus
import club.xiaojiawei.hsscript.utils.ConfigExUtil
import club.xiaojiawei.hsscript.utils.ConfigUtil
import club.xiaojiawei.hsscript.utils.SystemUtil
import club.xiaojiawei.hsscriptbase.bean.LRunnable
import club.xiaojiawei.hsscriptbase.config.EXTRA_THREAD_POOL
import club.xiaojiawei.hsscriptbase.config.log
import club.xiaojiawei.hsscriptbase.const.BuildInfo
import club.xiaojiawei.hsscriptbase.const.SoftRunMode
import javafx.beans.property.ReadOnlyBooleanProperty
import javafx.beans.property.ReadOnlyBooleanWrapper
import java.io.File
import java.nio.file.Path
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit


/**
 * 脚本版本监听器，定时查看是否需要更新
 * @author 肖嘉威
 * @date 2023/9/17 21:49
 */
object VersionListener {

    const val VERSION_FILE_FLAG_NAME = "downloaded.flag"

    private var checkVersionTask: ScheduledFuture<*>? = null

    val currentRelease: Release = Release()

    var latestRelease: Release? = null

    /**
     * 能否升级
     */
    private val canUpdateProperty: ReadOnlyBooleanWrapper = ReadOnlyBooleanWrapper(false)

    val canUpdate: Boolean
        get() = canUpdateProperty.get()

    fun canUpdateReadOnlyProperty(): ReadOnlyBooleanProperty = canUpdateProperty.readOnlyProperty

    private val checkingProperty: ReadOnlyBooleanWrapper = ReadOnlyBooleanWrapper(false)

    val checking: Boolean
        get() = checkingProperty.get()

    fun checkingReadOnlyProperty(): ReadOnlyBooleanProperty = checkingProperty.readOnlyProperty

    /** Last completed check outcome, surfaced read-only through GetState. */
    @Volatile
    var lastCheckResult: String = "never-checked"
        private set

    @Volatile
    var lastCheckedAtEpochMs: Long = 0L
        private set

    /**
     * Dispatch a version check on the background pool and return at once.
     * This path only checks: it never downloads a release and never
     * executes an update. A check already in flight is idempotent.
     */
    fun checkVersionAsync(): Boolean {
        synchronized(checkingProperty) {
            if (checkingProperty.get()) return true
            checkingProperty.set(true)
        }
        lastCheckResult = "checking"
        EXTRA_THREAD_POOL.submit {
            try {
                checkVersion()
            } catch (e: Exception) {
                lastCheckResult = "check-failed"
                log.error(e) { "VERSION_CHECK_ASYNC_FAILED" }
            } finally {
                synchronized(checkingProperty) { checkingProperty.set(false) }
            }
        }
        return true
    }

    /**
     * 正在升级中
     */
    private val updatingProperty: ReadOnlyBooleanWrapper = ReadOnlyBooleanWrapper(false)

    val updating: Boolean
        get() = updatingProperty.get()

    fun updatingReadOnlyProperty(): ReadOnlyBooleanProperty = updatingProperty.readOnlyProperty

    /**
     * 正在下载中
     */
    private val downloadingProperty: ReadOnlyBooleanWrapper = ReadOnlyBooleanWrapper(false)

    val downloading: Boolean
        get() = downloadingProperty.get()

    fun downloadingReadOnlyProperty(): ReadOnlyBooleanProperty = downloadingProperty.readOnlyProperty

    private var updated = false

    init {
        currentRelease.tagName = BuildInfo.VERSION
        currentRelease.isPreRelease = VersionTypeEnum.getEnum(currentRelease).isPreview
        WorkTimeListener.addWorkStatusListener { _, _, newValue ->
            if (!newValue) {
                if (!updated && ConfigUtil.getBoolean(ConfigEnum.AUTO_UPDATE) && VersionListener.canUpdate) {
                    updated = true
                    asyncDownloadLatestRelease(false, DownloaderParam()) { path ->
                        path?.let {
                            execUpdate(path)
                        } ?: let {
                            updated = false
                        }
                    }
                }
            }
        }
    }

    private const val MIN_CHECK_VERSION_INTERVAL = 1000L * 60 * 60 // 毫秒

    val launch: Unit by lazy {
        if (checkVersionTask != null) return@lazy

        checkVersionTask = EXTRA_THREAD_POOL.scheduleWithFixedDelay(LRunnable {
            if (System.currentTimeMillis() - ConfigUtil.getLong(ConfigEnum.LAST_CHECK_VERSION_TIME) > MIN_CHECK_VERSION_INTERVAL &&
                (BuildInfo.SOFT_RUN_MODE != SoftRunMode.FILE || ScriptStatus.programArgs.contains(ARG_UPDATE))
            ) {
                checkVersion()
            }
        }, 1000 * 60 * 60, 1000 * 60 * 60 * 6, TimeUnit.MILLISECONDS)
        log.info { "版本更新检测已启动" }
    }

    /**
     * 下载最新版本
     */
    fun asyncDownloadLatestRelease(
        force: Boolean,
        downloaderParam: DownloaderParam,
        callback: ((filePath: String?) -> Unit)? = null
    ) {
        latestRelease?.let {
            asyncDownloadRelease(it, force, downloaderParam, callback)
        } ?: let {
            callback?.invoke(null)
        }
    }

    /**
     * 更新版本
     */
    @Suppress("DEPRECATION")
    fun execUpdate(versionFilePath: String) {
        if (updatingProperty.get()) return

        synchronized(updatingProperty) {
            log.info { "开始更新软件【${versionFilePath}】" }
            try {
                if (updatingProperty.get()) return
                updatingProperty.set(true)

                val updateProgramPath = SystemUtil.getExeFilePath(UPDATE_FILE)

                // 获取主程序路径
                val mainProgramFile = File(ROOT_PATH).listFiles()?.find {
                    it.name == "${PROGRAM_NAME}.exe" || it.name == "${PROGRAM_NAME}-native.exe"
                }

                // 构建参数（flag 参数必须在位置参数之前）
                val pidArg = "${ARG_PID}${ProcessHandle.current().pid()}"
                val pauseArg = ARG_PAUSE + PauseStatus.isPause
                val mainProgramArg = mainProgramFile?.let { "--main-program=\"${it.absolutePath}\"" } ?: ""

                // 正确的命令格式：update --flags... positionalArgs...
                val command =
                    "$updateProgramPath update $pidArg $pauseArg $mainProgramArg \"$versionFilePath\" \"$ROOT_PATH\""

                log.info { "执行更新命令: $command" }
                Runtime.getRuntime().exec(command)
            } catch (e: RuntimeException) {
                log.error(e) { "执行版本更新失败" }
            } finally {
                updatingProperty.set(false)
            }
        }
    }

    /**
     * 下载指定版本
     */
    fun asyncDownloadRelease(
        release: Release,
        force: Boolean,
        downloaderParam: DownloaderParam,
        callback: ((filePath: String?) -> Unit)? = null
    ) {
        if (downloadingProperty.get()) return

        synchronized(downloadingProperty) {
            if (downloadingProperty.get()) return
            downloadingProperty.set(true)

            EXTRA_THREAD_POOL.submit {
                var filePath: String? = null
                try {
                    val versionFile: File = Path.of(ROOT_PATH, release.fileName()).toFile()
                    if (!force && versionFile.exists()) {
                        filePath = versionFile.absolutePath
                    } else {
                        val repositoryList = ConfigExUtil.getUpdateSourceList()
                        for (repository in repositoryList) {
                            filePath =
                                downloadRelease(release, repository.getReleaseDownloadURL(release), downloaderParam)
                            if (filePath == null) {
                                log.info { "更换下载源重新下载" }
                            } else {
                                break
                            }
                        }
                    }
                } finally {
                    downloadingProperty.set(false)
                    callback?.invoke(filePath)
                }
            }
        }

    }

    /**
     * 检查最新版本
     */
    fun checkVersion() {
        synchronized(checkingProperty) { checkingProperty.set(true) }
        try {
            checkVersionLocked()
        } finally {
            synchronized(checkingProperty) { checkingProperty.set(false) }
        }
    }

    private fun checkVersionLocked() {
        lastCheckedAtEpochMs = System.currentTimeMillis()
        ConfigUtil.putLong(ConfigEnum.LAST_CHECK_VERSION_TIME, lastCheckedAtEpochMs)
        synchronized(canUpdateProperty) {
            val updateDev = ConfigUtil.getBoolean(ConfigEnum.UPDATE_DEV)
            val repositoryList = ConfigExUtil.getUpdateSourceList()
            val updateSource = (if (repositoryList.isEmpty()) GiteeRepository else repositoryList.first())
            val repositoryStr = updateSource::class.java.simpleName.replace(
                "Repository",
                ""
            )
            log.info {
                "开始检查更新，更新源：${repositoryStr}, 更新开发版：$updateDev"
            }
            for (repository in repositoryList) {
                try {
                    latestRelease = repository.getLatestRelease(updateDev)
                } catch (e: Exception) {
                    latestRelease = null
                    log.error { "${repository.getDomain()}检查最新版异常, ${e.message}" }
                    continue
                }
                break
            }
            latestRelease?.let {
                if (currentRelease < it && VersionTypeEnum.getEnum(it) !== VersionTypeEnum.TEST) {
                    canUpdateProperty.set(true)
                    lastCheckResult = "update-available"
                    log.info { "有更新可用😊，当前版本：【${currentRelease.tagName}】, 最新版本：【${it.tagName}】" }
                    SystemUtil.notice(
                        String.format("更新日志：\n%s", it.body),
                        String.format("发现新版本：%s", it.tagName),
                        "查看详情",
                        repositoryList.first().getReleasePageURL(it)
                    )
                } else {
                    log.info { "已是最新，当前版本：【${currentRelease.tagName}】, 最新版本：【${it.tagName}】" }
                    canUpdateProperty.set(false)
                    lastCheckResult = "up-to-date"
                }
            } ?: {
                log.warn { "没有任何最新版本" }
                canUpdateProperty.set(false)
                lastCheckResult = "no-release"
            }
        }
    }

    private fun downloadRelease(release: Release, url: String, downloaderParam: DownloaderParam): String? {
        val fileName = release.fileName()
        val outPath = Path.of(ROOT_PATH, fileName)
        val downloader = ResumeDownloader(url, outPath.toString())
        try {
            val startContent = "开始下载<$fileName>"
            log.info { startContent }
            downloader.download(downloaderParam)
        } catch (e: Exception) {
            val errorContent = "<$fileName>下载失败"
            log.error(e) { "$errorContent,$url" }
            return null
        }
        val endContent = "<$fileName>下载完毕"
        log.info { endContent }
        return outPath.toString()
    }

}
