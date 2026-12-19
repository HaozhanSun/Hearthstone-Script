package club.xiaojiawei.hsscriptbase.util

import club.xiaojiawei.hsscriptbase.const.BuildChannel

/** Noise reduction follows the Beta-derived channels (Beta and RC); Stable retains its existing verbosity. */
object DiagnosticLogChannelPolicy {
    fun betaNoiseReductionEnabled(channel: String?): Boolean =
        BuildChannel.isBetaDerived(channel)
}
