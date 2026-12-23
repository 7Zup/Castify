package app.castify.domain

import app.castify.domain.detection.VideoCatalog
import app.castify.domain.inspection.DisguisedSegment
import app.castify.domain.inspection.InspectStream
import app.castify.domain.model.ObservedRequest
import app.castify.domain.port.ManifestFetcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A playlist whose server answers a picture instead of the video is hidden (user rule, 12/23/2026). */
class UnavailableVideoTest {

    private class FakeFetcher(
        private val pages: Map<String, String>,
        private val files: Map<String, ByteArray>,
    ) : ManifestFetcher {
        val ranges = mutableListOf<String>()
        override suspend fun fetch(url: String, headers: Map<String, String>) =
            pages[url]?.let { Result.success(ManifestFetcher.Fetched(url, it)) }
                ?: Result.failure(IllegalStateException("404"))

        override suspend fun fetchRange(url: String, headers: Map<String, String>, start: Long, endInclusive: Long): Result<ByteArray> {
            ranges += url
            val file = files[url] ?: return Result.failure(IllegalStateException("404"))
            return Result.success(file.copyOfRange(start.toInt(), minOf(file.size, endInclusive.toInt() + 1)))
        }
    }

    private val master = "https://cdn.example/v/master.m3u8"
    private val media = "https://cdn.example/v/1080.m3u8"
    private val segment = "https://cdn.example/v/seg-1.ts"
    private val pages = mapOf(
        master to "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080\n1080.m3u8\n",
        media to "#EXTM3U\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:5.0,\nseg-1.ts\n#EXTINF:3595.0,\nseg-2.ts\n#EXT-X-ENDLIST",
    )

    /** The 72-byte WebP a dead server sent for every segment. */
    private val decoy = ByteArray(72).also { "RIFF".toByteArray().copyInto(it); "WEBPVP8X".toByteArray().copyInto(it, 8) }
    private val video = ByteArray(40 * 188) { if (it % 188 == 0) 0x47 else 0x10 }
    private val bigPicture = ByteArray(200_000).also { it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte(); it[2] = 0xFF.toByte() }

    private fun req(url: String) = ObservedRequest(url, "https://site.example/watch")

    private fun kotlinx.coroutines.test.TestScope.catalogWith(segmentBytes: ByteArray?): Pair<VideoCatalog, FakeFetcher> {
        val fetcher = FakeFetcher(pages, segmentBytes?.let { mapOf(segment to it) }.orEmpty())
        return VideoCatalog(InspectStream(fetcher), this) to fetcher
    }

    @Test
    fun `a stream whose segments are decoy pictures is hidden`() = runTest {
        val (catalog, fetcher) = catalogWith(decoy)
        catalog.onRequest(req(master))
        assertNull("checking: shown as …", catalog.videos.value.single().details)
        advanceUntilIdle()
        assertTrue(catalog.videos.value.isEmpty())
        assertEquals(listOf(segment), fetcher.ranges)
    }

    @Test
    fun `a media playlist with decoy segments is hidden too`() = runTest {
        val (catalog, _) = catalogWith(decoy)
        catalog.onRequest(req(media))
        advanceUntilIdle()
        assertTrue(catalog.videos.value.isEmpty())
    }

    @Test
    fun `real video and video glued after a picture stay listed`() = runTest {
        for (bytes in listOf(video, bigPicture + video)) {
            val (catalog, _) = catalogWith(bytes)
            catalog.onRequest(req(master))
            advanceUntilIdle()
            assertEquals(3_600_000L, catalog.videos.value.single().details?.durationMs)
        }
    }

    @Test
    fun `a segment that can't be read never hides the video`() = runTest {
        val (catalog, _) = catalogWith(null)
        catalog.onRequest(req(master))
        advanceUntilIdle()
        assertEquals(3_600_000L, catalog.videos.value.single().details?.durationMs)
    }

    @Test
    fun `decoy rule`() {
        assertTrue(DisguisedSegment.isDecoy(decoy, complete = true))
        assertFalse("more data may follow", DisguisedSegment.isDecoy(decoy, complete = false))
        assertFalse(DisguisedSegment.isDecoy(video, complete = true))
        assertFalse(DisguisedSegment.isDecoy("Forbidden".toByteArray(), complete = true))
    }
}
