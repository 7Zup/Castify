package app.castify.domain.detection

import app.castify.domain.port.ManifestFetcher

/**
 * Tells whether an address without a known extension serves an HLS playlist, by reading
 * its first bytes: every HLS playlist starts with `#EXTM3U`.
 */
class PlaylistSniffer(private val fetcher: ManifestFetcher) {

    suspend fun isHls(url: String, headers: Map<String, String>): Boolean =
        fetcher.fetchStart(url, headers, PEEK_BYTES).getOrNull()?.let(::looksLikeHls) ?: false

    companion object {
        private const val PEEK_BYTES = 1024

        fun looksLikeHls(text: String): Boolean =
            text.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("#EXTM3U")
    }
}
