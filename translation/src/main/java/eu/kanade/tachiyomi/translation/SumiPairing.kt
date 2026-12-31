package eu.kanade.tachiyomi.translation

import java.net.URLDecoder

/** Setup guide for the Sumi server (the repo README section until the project site exists). */
const val SUMI_GUIDE_URL = "https://github.com/jeryjs/sumi_lightweight-manga-translation#phone-translation-tachiyomisy"

/**
 * A Sumi pairing code (PROTOCOL "Pairing"): `sumi://pair?v=1&url=<u>&url=<u2>&token=<t>`, values
 * percent-encoded, unknown parameters ignored. [urls] are in preference order; the client keeps the
 * first one that answers.
 */
class SumiPairing(val urls: List<String>, val token: String) {
    // the token stays out of logs
    override fun toString(): String = "SumiPairing(urls=$urls)"

    sealed interface Parsed {
        data class Ok(val pairing: SumiPairing) : Parsed

        /** A code from a newer server: the app needs an update. */
        data object NewerVersion : Parsed

        data object Invalid : Parsed
    }

    companion object {
        const val PREFIX = "sumi://pair?"
        const val VERSION = 1

        fun parse(text: String): Parsed {
            val trimmed = text.trim()
            if (!trimmed.startsWith(PREFIX)) return Parsed.Invalid
            var version: String? = null
            var token: String? = null
            val urls = mutableListOf<String>()
            for (kv in trimmed.removePrefix(PREFIX).split('&')) {
                if (kv.isEmpty()) continue
                val value = try {
                    URLDecoder.decode(kv.substringAfter('=', ""), "UTF-8")
                } catch (_: IllegalArgumentException) {
                    return Parsed.Invalid
                }
                when (kv.substringBefore('=')) {
                    "v" -> version = value
                    "url" -> if (value.startsWith("http://") || value.startsWith("https://")) urls += value
                    "token" -> token = value
                }
            }
            val v = version?.toIntOrNull() ?: return Parsed.Invalid
            if (v > VERSION) return Parsed.NewerVersion
            val t = token
            if (v < 1 || urls.isEmpty() || t.isNullOrEmpty()) return Parsed.Invalid
            return Parsed.Ok(SumiPairing(urls, t))
        }
    }
}
