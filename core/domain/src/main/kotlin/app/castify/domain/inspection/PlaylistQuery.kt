package app.castify.domain.inspection

/**
 * Access tokens carried by a playlist's address. Some servers put the token only on the
 * main playlist's address (`/plp/<code>?token=…`) and list its sub-playlists without it;
 * their own player adds it to every request, and without it the server answers 401.
 *
 * Rule: an address on the same server (scheme, host, port) with no query of its own takes
 * the main playlist's query. An address with its own query is left alone. Callers use it
 * only after the plain address was refused, so streams that work are untouched.
 */
object PlaylistQuery {

    fun inherit(parentUrl: String, url: String): String {
        val query = parentUrl.substringBefore('#').substringAfter('?', "")
        if (query.isEmpty() || '?' in url) return url
        if (originOf(parentUrl) != originOf(url)) return url
        val fragment = url.substringAfter('#', "")
        val base = url.substringBefore('#')
        return "$base?$query" + if (fragment.isEmpty()) "" else "#$fragment"
    }

    private fun originOf(url: String): String? {
        val scheme = url.substringBefore("://", "").lowercase().takeIf { it.isNotEmpty() } ?: return null
        val authority = url.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
            .substringAfter('@').lowercase()
        return "$scheme://$authority"
    }
}
