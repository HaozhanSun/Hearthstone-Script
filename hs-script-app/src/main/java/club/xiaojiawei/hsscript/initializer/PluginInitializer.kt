package club.xiaojiawei.hsscript.initializer

import club.xiaojiawei.hsscriptbase.config.log
import club.xiaojiawei.hsscript.status.BetaUiCommandWatcher
import club.xiaojiawei.hsscript.status.BetaControlCommandWatcher
import club.xiaojiawei.hsscript.status.PluginManager.loadAllPlugins
import club.xiaojiawei.hsscript.status.BetaSelectorCommandWatcher
import club.xiaojiawei.hsscript.status.StrategyRefreshCommandWatcher

/**
 * 开启游戏日志输出
 * @author 肖嘉威
 * @date 2023/7/4 11:33
 */
class PluginInitializer : AbstractInitializer() {

    public override fun exec() {
        try {
            loadAllPlugins()
        } catch (e: Exception) {
            log.warn(e) { "插件加载失败" }
        } finally {
            StrategyRefreshCommandWatcher.start()
            BetaSelectorCommandWatcher.start()
            BetaControlCommandWatcher.start()
        }
        BetaUiCommandWatcher.start()
    }

}
