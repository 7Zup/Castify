package app.castify.domain.detection

import app.castify.domain.inspection.InspectStream
import app.castify.domain.inspection.QualityLabel
import app.castify.domain.model.DetectedVideo
import app.castify.domain.model.MediaStream
import app.castify.domain.model.ObservedRequest
import app.castify.domain.model.StreamDetails
import app.castify.domain.model.StreamType
import app.castify.domain.model.VideoElement
import app.castify.domain.subtitles.SubtitleClassifier
import app.castify.domain.subtitles.SubtitleSource
import kotlinx.coroutines.CoroutineScope
import app.castify.domain.series.EpisodeAddress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The videos detected on the current page, as listed to the user.
 *
 * Rules:
 * - likely ads are hidden;
 * - a master playlist and its sub-playlists are one video (sub-playlists are hidden);
 * - each new stream is inspected once (HLS/DASH manifest, MP4 header);
 * - progressive files take duration and size from their `<video>` element, else from the
 *   file header (players inside cross-origin frames expose no `<video>` to Castify);
 * - a video with no known duration that is not live is hidden (user rule);
 * - subtitle files of the page (requests and `<track>` elements) are attached to every video;
 * - thumbnail: poster of the matching `<video>`; HLS/DASH only may fall back to a streaming
 *   player's poster, then the page image. A progressive file never borrows another image.
 *
 * Thread-safe: the browser reports from background threads.
 */
class VideoCatalog(
    private val inspect: InspectStream,
    private val scope: CoroutineScope,
    private val classifier: StreamClassifier = StreamClassifier(),
    /** Reads addresses without extension to find hidden HLS playlists; null = off. */
    private val sniffer: PlaylistSniffer? = null,
) {
    private data class Page(
        val generation: Int = 0,
        /** Addresses already read by the [sniffer] on this page. */
        val sniffed: Set<String> = emptySet(),
        val streams: List<MediaStream> = emptyList(),
        val details: Map<String, StreamDetails> = emptyMap(),
        val elements: Map<String, VideoElement> = emptyMap(),
        val posters: List<String> = emptyList(),
        /** Size (width to height) of the latest streaming player (`blob:` / MSE `<video>`). */
        val playerSize: Pair<Int?, Int>? = null,
        val pageImage: String? = null,
        val subtitles: List<SubtitleSource> = emptyList(),
        /** Cleaned page title ([PageTitle]), shown on the TV. */
        val title: String? = null,
    )

    private val lock = Any()
    private var page = Page()
    private val _videos = MutableStateFlow<List<DetectedVideo>>(emptyList())
    val videos: StateFlow<List<DetectedVideo>> = _videos.asStateFlow()

    private val _episodeAddress = MutableStateFlow<EpisodeAddress?>(null)
    /**
     * The episode this page plays ([EpisodeAddress]): the page's own address, else the first
     * embedded player address seen (players in frames). Null = not a series episode.
     */
    val episodeAddress: StateFlow<EpisodeAddress?> = _episodeAddress.asStateFlow()

    /** The page's address (call right after [reset]). */
    fun onPageAddress(url: String) { _episodeAddress.value = EpisodeAddress.parse(url) }

    fun onRequest(request: ObservedRequest) {
        if (_episodeAddress.value == null) EpisodeAddress.parse(request.url)?.let { _episodeAddress.compareAndSet(null, it) }
        SubtitleClassifier.classify(request.url, request.mimeType)?.let { onSubtitle(it, fromTrackElement = false); return }
        val stream = classifier.classify(request)
        if (stream == null) {
            if (sniffer != null && classifier.isPlaylistCandidate(request)) sniff(request, sniffer)
            return
        }
        if (stream.likelyAd) return
        add(stream, generation = null)
    }

    /**
     * Reads the start of [request] (once per address, at most [MAX_SNIFFS] per page), after a
     * short delay so the page's own request goes first; adds it if it is an HLS playlist.
     */
    private fun sniff(request: ObservedRequest, sniffer: PlaylistSniffer) {
        val generation = synchronized(lock) {
            if (request.url in page.sniffed || page.sniffed.size >= MAX_SNIFFS) return
            page = page.copy(sniffed = page.sniffed + request.url)
            page.generation
        }
        scope.launch {
            delay(SNIFF_DELAY_MS)
            if (sniffer.isHls(request.url, request.headers)) add(classifier.asHls(request), generation)
        }
    }

    /** [generation] = the page the stream was found on (null = the current one). */
    private fun add(stream: MediaStream, generation: Int?) {
        val (added, pageGeneration) = synchronized(lock) {
            val isNew = (generation == null || generation == page.generation) &&
                page.streams.none { it.url == stream.url }
            if (isNew) publish(page.copy(streams = page.streams + stream))
            isNew to page.generation
        }
        if (added) {
            scope.launch {
                val details = inspect(stream)
                mutate { current ->
                    if (current.generation != pageGeneration) current
                    else current.copy(details = current.details + (stream.url to details))
                }
            }
        }
    }

    fun onVideoElement(element: VideoElement) {
        mutate { current ->
            if (element.src != null) {
                current.copy(elements = current.elements + (element.src to element))
            } else {
                // No http source = a streaming player (MSE, blob:): its poster belongs to an
                // HLS/DASH stream, never to a progressive file.
                val poster = element.posterUrl?.takeIf { it !in current.posters }
                val withPoster = if (poster == null) current else current.copy(posters = current.posters + poster)
                val size = element.height?.let { element.width to it }
                if (size == null) withPoster else withPoster.copy(playerSize = size)
            }
        }
    }

    fun onPageImage(url: String) = mutate { it.copy(pageImage = url) }

    fun onPageTitle(raw: String) = mutate { it.copy(title = PageTitle.clean(raw)) }

    /**
     * A subtitle file of the page. A `<track>` element (language + label set by the site)
     * overrides what was guessed from the address; a guess never overrides a `<track>`.
     */
    fun onSubtitle(source: SubtitleSource, fromTrackElement: Boolean) = mutate { current ->
        val existing = current.subtitles.firstOrNull { it.url == source.url }
        val merged = when {
            existing == null -> current.subtitles + source
            fromTrackElement -> current.subtitles.map {
                if (it.url == source.url) source.copy(language = source.language ?: it.language) else it
            }
            else -> current.subtitles
        }
        current.copy(subtitles = merged)
    }

    /** Called when the user navigates to a new page. */
    fun reset() {
        _episodeAddress.value = null
        mutate { Page(generation = it.generation + 1) }
    }

    private fun mutate(change: (Page) -> Page) = synchronized(lock) { publish(change(page)) }

    /** Must hold [lock]. */
    private fun publish(updated: Page) {
        page = updated
        _videos.value = render(updated)
    }

    private fun render(p: Page): List<DetectedVideo> {
        val children = p.details.values.flatMap { it.childUrls }.toSet()
        // Some players add a token to every request: a variant then differs from the master's
        // line only by its query, and is still the same video.
        val childPaths = children.map { it.substringBefore('?') }.toSet()
        val streams = p.streams.filter { it.url !in children && it.url.substringBefore('?') !in childPaths }
        return rank(streams).mapNotNull { stream ->
            val element = p.elements[stream.url]
            val inspected = p.details[stream.url]
            val details = when {
                stream.type != StreamType.PROGRESSIVE -> inspected
                // File: the <video> element wins, the file header (MP4) fills the gaps.
                element?.durationMs != null || inspected != null -> StreamDetails(
                    durationMs = element?.durationMs ?: inspected?.durationMs,
                    qualities = element?.height?.let { QualityLabel.qualities(listOf(element.width to it)) }
                        ?: inspected?.qualities.orEmpty(),
                )
                else -> null // header still being read
            }
            // Listed only once checked (user rule, 12/23/2026: no badge flicker while
            // addresses come and go). Not a watchable video: no duration and not live
            // (decoy files, dead links, tiny UI clips).
            if (details == null) return@mapNotNull null
            if (details.durationMs == null && !details.isLive) return@mapNotNull null

            val thumbnail = when (stream.type) {
                StreamType.PROGRESSIVE -> element?.posterUrl
                else -> element?.posterUrl ?: p.posters.firstOrNull() ?: p.pageImage
            }
            DetectedVideo(
                stream = stream.copy(title = stream.title ?: p.title),
                thumbnailUrl = thumbnail,
                details = details,
                subtitles = latestPerLanguage(p.subtitles),
            )
        }.withPlayerQuality(p.playerSize)
    }

    /**
     * A manifest that names no quality (single HLS media playlist) takes the size of the
     * page's streaming player, which is what the page plays: only when exactly one listed
     * manifest lacks a quality, so the size can't belong to another video.
     */
    private fun List<DetectedVideo>.withPlayerQuality(size: Pair<Int?, Int>?): List<DetectedVideo> {
        if (size == null) return this
        val unnamed = filter { it.stream.type != StreamType.PROGRESSIVE && it.details?.qualities.isNullOrEmpty() }
        val target = unnamed.singleOrNull() ?: return this
        val qualities = QualityLabel.qualities(listOf(size))
        return map { if (it === target) it.copy(details = it.details?.copy(qualities = qualities)) else it }
    }

    companion object {
        /** Addresses without extension read per page, at most (a page makes many API calls). */
        const val MAX_SNIFFS = 40
        /** Wait before reading one: the page's own request goes first (single-use tokens). */
        const val SNIFF_DELAY_MS = 1_000L

        /**
         * When a page switches movies in place, files of the old and new movie coexist: for a
         * known language (+ label), only the most recently detected file is kept. Files of
         * unknown language are all kept (they may be different languages).
         */
        fun latestPerLanguage(subtitles: List<SubtitleSource>): List<SubtitleSource> {
            val known = subtitles.filter { it.language != null }
                .groupBy { it.language!!.lowercase().substringBefore('-') to it.label?.lowercase() }
                .map { (_, files) -> files.last() }
                .toSet()
            return subtitles.filter { it.language == null || it in known }
        }

        /** Manifests before files, then detection order. */
        fun rank(streams: List<MediaStream>): List<MediaStream> =
            streams.withIndex().sortedWith(
                compareBy<IndexedValue<MediaStream>> { if (it.value.type == StreamType.PROGRESSIVE) 1 else 0 }
                    .thenBy { it.index },
            ).map { it.value }
    }
}
