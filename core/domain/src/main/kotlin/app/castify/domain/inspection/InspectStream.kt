package app.castify.domain.inspection

import app.castify.domain.model.MediaStream
import app.castify.domain.model.StreamDetails
import app.castify.domain.model.StreamType
import app.castify.domain.port.ManifestFetcher

/**
 * Reads a stream's manifest to learn its duration, live flag and qualities.
 * Progressive MP4/MOV files: duration and size read from the file header ([Mp4Probe]).
 * HLS on demand: the start of the first segment is read too; a decoy picture instead of
 * video ([DisguisedSegment.isDecoy]) gives no duration, so the video is hidden.
 * Never throws: an unreadable manifest/file gives empty details.
 */
class InspectStream(private val fetcher: ManifestFetcher) {

    private val mp4 = Mp4Probe(fetcher)

    suspend operator fun invoke(stream: MediaStream): StreamDetails = when (stream.type) {
        StreamType.HLS -> inspectHls(stream)
        StreamType.DASH -> inspectDash(stream)
        StreamType.PROGRESSIVE -> inspectFile(stream)
    }

    /** MP4/MOV only: their header gives duration and size. Other files (WebM…) → empty. */
    private suspend fun inspectFile(stream: MediaStream): StreamDetails {
        val path = stream.url.substringBefore('?').lowercase()
        if (MP4_EXTENSIONS.none { path.endsWith(it) }) return StreamDetails()
        val info = mp4.probe(stream.url, stream.headers) ?: return StreamDetails()
        return StreamDetails(
            durationMs = info.durationMs,
            qualities = info.height?.let { QualityLabel.qualities(listOf(info.width to it)) }.orEmpty(),
        )
    }

    private suspend fun inspectHls(stream: MediaStream): StreamDetails {
        val page = fetcher.fetch(stream.url, stream.headers).getOrNull() ?: return StreamDetails()
        return when (val playlist = HlsPlaylistParser.parse(page.body, page.finalUrl)) {
            null -> StreamDetails()
            is HlsPlaylistParser.Media -> playlist.toDetails(stream)
            is HlsPlaylistParser.Master -> {
                // Duration lives in the media playlists: read the first variant.
                val media = playlist.variants.firstOrNull()?.let { variant ->
                    fetchWithToken(stream, variant.url) { url -> fetcher.fetch(url, stream.headers) }
                        ?.let { HlsPlaylistParser.parse(it.body, it.finalUrl) as? HlsPlaylistParser.Media }
                }
                val available = media == null || isAvailable(stream, media)
                StreamDetails(
                    durationMs = media?.takeUnless { it.isLive || !available }?.durationMs,
                    isLive = media?.isLive ?: false,
                    qualities = QualityLabel.qualities(
                        playlist.variants.mapNotNull { v -> v.height?.let { v.width to it } },
                    ),
                    childUrls = playlist.childUrls,
                )
            }
        }
    }

    /**
     * False only when the first segment is known to be a decoy. Unreadable (error, server
     * ignoring ranges) = available: a video is never hidden on a doubt.
     */
    private suspend fun isAvailable(stream: MediaStream, media: HlsPlaylistParser.Media): Boolean {
        if (media.isLive) return true
        val segment = media.firstSegmentUrl ?: return true
        val head = fetchWithToken(stream, segment) { url ->
            fetcher.fetchRange(url, stream.headers, 0, SEGMENT_PEEK_BYTES - 1L)
        } ?: return true
        return !DisguisedSegment.isDecoy(head, complete = head.size < SEGMENT_PEEK_BYTES)
    }

    /** [url], else (refused) the same with the stream address's token ([PlaylistQuery]). */
    private suspend fun <T> fetchWithToken(stream: MediaStream, url: String, get: suspend (String) -> Result<T>): T? =
        get(url).getOrNull()
            ?: PlaylistQuery.inherit(stream.url, url).takeIf { it != url }?.let { get(it).getOrNull() }

    private suspend fun inspectDash(stream: MediaStream): StreamDetails {
        val page = fetcher.fetch(stream.url, stream.headers).getOrNull() ?: return StreamDetails()
        val manifest = DashManifestParser.parse(page.body) ?: return StreamDetails()
        return StreamDetails(
            durationMs = manifest.durationMs,
            isLive = manifest.isLive,
            qualities = QualityLabel.qualities(manifest.sizes),
        )
    }

    private suspend fun HlsPlaylistParser.Media.toDetails(stream: MediaStream) = StreamDetails(
        durationMs = if (isLive || !isAvailable(stream, this)) null else durationMs,
        isLive = isLive,
    )

    private companion object {
        val MP4_EXTENSIONS = listOf(".mp4", ".m4v", ".mov")
        /** Enough to see a picture and the video glued after it; decoys are a few hundred bytes. */
        const val SEGMENT_PEEK_BYTES = 16 * 1024
    }
}
