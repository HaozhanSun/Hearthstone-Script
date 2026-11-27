package club.xiaojiawei.hsscript.config

import club.xiaojiawei.hsscript.builder.buildStarter
import club.xiaojiawei.hsscript.starter.AbstractStarter
import club.xiaojiawei.hsscript.starter.GameStarter

/**
 * Starter的责任链配置
 * @author 肖嘉威
 * @date 2023/7/5 14:48
 */
object StarterConfig {

    val starter: AbstractStarter = buildStarter {
        registerTask()
        clear()
        prepare()
        platform()
        loginPlatform()
        game()
        injectGame()
        injectedAfter()
        logListener()
        exceptionListen()
    }

    /**
     * Invalidate delayed GameStarter retries before a Beta serialized restart.
     * The chain is intentionally traversed from the configured root so the
     * recovery service does not retain a second starter instance or bypass the
     * normal chain ownership.
     */
    internal fun invalidatePendingGameStartupForRecovery() {
        var current: AbstractStarter? = starter
        while (current != null) {
            if (current is GameStarter) {
                current.invalidatePendingStartupGeneration()
                return
            }
            current = current.getNextStarter()
        }
    }
}
