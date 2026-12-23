package app.castify.domain

import app.castify.domain.detection.PlaylistSniffer
import app.castify.domain.detection.StreamClassifier
import app.castify.domain.detection.VideoCatalog
import app.castify.domain.inspection.DisguisedSegment
import app.castify.domain.inspection.InspectStream
import app.castify.domain.inspection.PlaylistQuery
import app.castify.domain.model.ObservedRequest
import app.castify.domain.model.StreamType
import app.castify.domain.port.ManifestFetcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** HLS playlists behind addresses without extension, and segments disguised as pictures. */
class DisguisedStreamTest {

    private class FakeFetcher(private val pages: Map<String, String>) : ManifestFetcher {
        val fetched = mutableListOf<String>()
        override suspend fun fetch(url: String, headers: Map<String, String>): Result<ManifestFetcher.Fetched> {
            fetched += url
            return pages[url]?.let { Result.success(ManifestFetcher.Fetched(url, it)) }
                ?: Result.failure(IllegalStateException("404"))
        }

        override suspend fun fetchRange(url: String, headers: Map<String, String>, start: Long, endInclusive: Long) =
            Result.failure<ByteArray>(IllegalStateException("404"))
    }

    private val page = "https://site.example/movie/42"
    private val master = "https://cdn.example/plp/AbCdEfGhIjKlMnOpQrStUvWxYz0123456789abcd?token=t1"
    private val variant = "https://cdn.example/plp/AbCdEfGhIjKlMnOpQrStUvWxYz0123456789abcd/0123456789abcdef0123456789abcdef"
    private val pages = mapOf(
        master to "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080\n$variant\n",
        "$variant?token=t1" to "#EXTM3U\n#EXTINF:5400,\nhttps://cdn.example/staticp/a/b/c-1f.jpg\n#EXT-X-ENDLIST",
        variant to "#EXTM3U\n#EXTINF:5400,\nhttps://cdn.example/staticp/a/b/c-1f.jpg\n#EXT-X-ENDLIST",
        "https://api.example/3/movie/671" to """{"id":671,"title":"A movie"}""",
    )

    private fun req(url: String, method: String = "GET") = ObservedRequest(url, page, method = method)

    private fun TestScope.catalog(fetcher: ManifestFetcher) =
        VideoCatalog(InspectStream(fetcher), this, sniffer = PlaylistSniffer(fetcher))

    @Test
    fun `candidates are GET requests without extension, never the page or an ad`() {
        val classifier = StreamClassifier()
        assertTrue(classifier.isPlaylistCandidate(req(master)))
        assertTrue(classifier.isPlaylistCandidate(req("https://api.example/3/movie/671?lang=en")))
        assertFalse(classifier.isPlaylistCandidate(req("https://cdn.example/app.js")))
        assertFalse(classifier.isPlaylistCandidate(req("https://cdn.example/api.php?stream_urls")))
        assertFalse(classifier.isPlaylistCandidate(req(master, method = "POST")))
        assertFalse(classifier.isPlaylistCandidate(req(page)))
        assertFalse(classifier.isPlaylistCandidate(req("https://ad.doubleclick.net/collect")))
        assertFalse(classifier.isPlaylistCandidate(req("https://cdn.example/")))
    }

    @Test
    fun `a playlist without extension is found by its content and listed with its duration`() = runTest {
        val fetcher = FakeFetcher(pages)
        val catalog = catalog(fetcher)
        catalog.onRequest(req(master))
        catalog.onRequest(req("https://api.example/3/movie/671"))
        assertTrue("nothing before the content was read", catalog.videos.value.isEmpty())

        advanceUntilIdle()
        catalog.onRequest(req("$variant?token=t1")) // the page player loads the variant, token added

        val video = catalog.videos.value.single()
        assertEquals(master, video.stream.url)
        assertEquals(StreamType.HLS, video.stream.type)
        assertEquals(5_400_000L, video.details?.durationMs)
    }

    @Test
    fun `a variant refused without the master's token is read with it`() = runTest {
        val fetcher = FakeFetcher(pages - variant) // the server answers 401 without the token
        val catalog = catalog(fetcher)
        catalog.onRequest(req(master))
        advanceUntilIdle()
        assertEquals(5_400_000L, catalog.videos.value.single().details?.durationMs)
        assertEquals(listOf(master, master, variant, "$variant?token=t1"), fetcher.fetched)
    }

    @Test
    fun `the token goes only to addresses of the same server without a query`() {
        val parent = "https://cdn.example/plp/abc?token=t1"
        assertEquals("https://cdn.example/plp/abc/q1?token=t1", PlaylistQuery.inherit(parent, "https://cdn.example/plp/abc/q1"))
        assertEquals("https://cdn.example/a.jpg?token=t1#x", PlaylistQuery.inherit(parent, "https://cdn.example/a.jpg#x"))
        assertEquals("https://cdn.example/q?sig=2", PlaylistQuery.inherit(parent, "https://cdn.example/q?sig=2"))
        assertEquals("https://other.example/q1", PlaylistQuery.inherit(parent, "https://other.example/q1"))
        assertEquals("https://cdn.example/q1", PlaylistQuery.inherit("https://cdn.example/master", "https://cdn.example/q1"))
    }

    @Test
    fun `each address is read once`() = runTest {
        val fetcher = FakeFetcher(pages)
        val catalog = catalog(fetcher)
        repeat(3) { catalog.onRequest(req("https://api.example/3/movie/671")) }
        advanceUntilIdle()
        assertEquals(1, fetcher.fetched.count { it == "https://api.example/3/movie/671" })
        assertTrue(catalog.videos.value.isEmpty())
    }

    @Test
    fun `reads are capped per page and start again on a new page`() = runTest {
        val fetcher = FakeFetcher(pages)
        val catalog = catalog(fetcher)
        repeat(VideoCatalog.MAX_SNIFFS + 10) { catalog.onRequest(req("https://api.example/call/$it")) }
        advanceUntilIdle()
        assertEquals(VideoCatalog.MAX_SNIFFS, fetcher.fetched.size)

        catalog.reset()
        catalog.onRequest(req(master))
        advanceUntilIdle()
        assertEquals(master, catalog.videos.value.single().stream.url)
    }

    @Test
    fun `a playlist found after the user left the page is dropped`() = runTest {
        val catalog = catalog(FakeFetcher(pages))
        catalog.onRequest(req(master))
        catalog.reset()
        advanceUntilIdle()
        assertTrue(catalog.videos.value.isEmpty())
    }

    @Test
    fun `without a sniffer nothing is read`() = runTest {
        val fetcher = FakeFetcher(pages)
        val catalog = VideoCatalog(InspectStream(fetcher), this)
        catalog.onRequest(req(master))
        advanceUntilIdle()
        assertTrue(fetcher.fetched.isEmpty())
        assertTrue(catalog.videos.value.isEmpty())
    }

    @Test
    fun `playlist text is recognized`() {
        assertTrue(PlaylistSniffer.looksLikeHls("#EXTM3U\n#EXT-X-VERSION:3"))
        assertTrue(PlaylistSniffer.looksLikeHls("\uFEFF\r\n#EXTM3U"))
        assertFalse(PlaylistSniffer.looksLikeHls("""{"id":1}"""))
        assertFalse(PlaylistSniffer.looksLikeHls(""))
    }

    // ---- Segments disguised as pictures ----

    private fun ts(packets: Int) = ByteArray(packets * 188) { if (it % 188 == 0) 0x47 else 0x11 }

    private fun jpeg(size: Int) = ByteArray(size) { i ->
        when (i) { 0 -> 0xFF.toByte(); 1 -> 0xD8.toByte(); 2 -> 0xFF.toByte(); else -> 0x47 } // 0x47 noise inside
    }

    @Test
    fun `pictures are recognized, plain video is not`() {
        assertTrue(DisguisedSegment.startsWithImage(jpeg(100)))
        assertTrue(DisguisedSegment.startsWithImage(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)))
        assertTrue(DisguisedSegment.startsWithImage("RIFF\u0040\u0000\u0000\u0000WEBPVP8X".toByteArray(Charsets.ISO_8859_1)))
        assertTrue(DisguisedSegment.startsWithImage("GIF89a......".toByteArray()))
        assertFalse(DisguisedSegment.startsWithImage(ts(2)))
        assertFalse(DisguisedSegment.startsWithImage("#EXTM3U\n".toByteArray()))
        assertFalse(DisguisedSegment.startsWithImage(byteArrayOf(0xFF.toByte())))
    }

    @Test
    fun `the video starts after the picture`() {
        val picture = ByteArray(5_000) { i -> if (i < 3) byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())[i] else ((i * 31) % 251).toByte() }
        val segment = picture + ts(20)
        assertEquals(5_000, DisguisedSegment.tsStart(segment))
    }

    @Test
    fun `scattered sync bytes inside the picture are not taken for video`() {
        // 0x47 every 188 bytes, but only 3 in a row: not enough.
        val picture = jpeg(3).copyOf(2_000).also { p -> listOf(200, 388, 576).forEach { p[it] = 0x47 } }
        val segment = picture + ts(10)
        assertEquals(2_000, DisguisedSegment.tsStart(segment))
    }

    @Test
    fun `no video yet when the data stops inside the picture`() {
        assertNull(DisguisedSegment.tsStart(jpeg(3).copyOf(4_000)))
        val segment = jpeg(3).copyOf(1_000) + ts(10)
        assertNull("only 3 packets read so far", DisguisedSegment.tsStart(segment, length = 1_000 + 3 * 188))
        assertEquals(1_000, DisguisedSegment.tsStart(segment, length = segment.size, from = 1_000 - DisguisedSegment.SCAN_OVERLAP))
    }
}
