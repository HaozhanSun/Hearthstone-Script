package club.xiaojiawei.hsscriptbase.util

import club.xiaojiawei.hsscriptbase.const.BuildChannel

/**
 * Diagnostic noise reduction is channel-parity behavior: Stable, Beta, and
 * Release Candidate all suppress routine diagnostic floods (SurrenderPolicy,
 * E2E, MCTS detail) to DEBUG/rate-limited summaries so the operator pane
 * keeps the same concise reasoning feed on every channel. Unknown channels
 * fail closed to the legacy verbose behavior. The historical
 * `betaNoiseReductionEnabled` name is retained for call-site compatibility.
 */
object DiagnosticLogChannelPolicy {
    fun betaNoiseReductionEnabled(channel: String?): Boolean =
        BuildChannel.identityToken(channel) in setOf("stable", "beta", "release-candidate")
}
