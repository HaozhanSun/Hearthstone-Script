package club.xiaojiawei.hsscriptbase.util

import club.xiaojiawei.hsscriptbase.const.BuildChannel

/** Noise reduction is intentionally Beta-only; RC and Stable retain their existing verbosity. */
object DiagnosticLogChannelPolicy {
    fun betaNoiseReductionEnabled(channel: String?): Boolean =
        BuildChannel.identityToken(channel) == "beta"
}
