package club.xiaojiawei.hsscriptbase.const

import java.util.Locale

/**
 * Release-channel values are injected into build.info by the release script.
 * Keep channel labels, process identity, and user-facing window identity in
 * one place so isolated runtimes cannot accidentally drift in the UI.
 */
object BuildChannel {

    fun label(raw: String?): String = when (raw?.trim()?.lowercase(Locale.ROOT)) {
        "stable" -> "Stable"
        "beta" -> "Beta"
        "release-candidate" -> "Release Candidate"
        else -> "Unknown"
    }

    fun identityToken(raw: String?): String = when (raw?.trim()?.lowercase(Locale.ROOT)) {
        "stable" -> "stable"
        "beta" -> "beta"
        "release-candidate" -> "release-candidate"
        else -> "unknown"
    }

    fun isBetaDerived(raw: String?): Boolean =
        identityToken(raw) in setOf("beta", "release-candidate")

    /** Channels with an authenticated local control/selector/UI bridge. */
    val bridgeChannels: Set<String> = setOf("stable", "beta", "release-candidate")

    fun isBridgeChannel(raw: String?): Boolean = identityToken(raw) in bridgeChannels

    /** Runtime root leaf per channel; bridges assert it against the manifest. */
    fun runtimeDirectoryName(raw: String?): String = when (identityToken(raw)) {
        "stable" -> "Hearthstone Script"
        "beta" -> "Hearthstone Script Beta"
        "release-candidate" -> "Hearthstone Script Release Candidate"
        else -> ""
    }

    /** Keep Stable's identity, while naming each non-stable app instance distinctly. */
    fun mainWindowTitle(programName: String, rawChannel: String?): String =
        when (identityToken(rawChannel)) {
            "beta" -> "$programName-beta"
            "release-candidate" -> "HS Script Release Candidate"
            else -> programName
        }
}
