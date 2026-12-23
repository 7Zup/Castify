package app.castify.tv.data

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import app.castify.domain.inspection.DisguisedSegment
import java.util.concurrent.ConcurrentHashMap

/**
 * Hands the player plain video when a segment is disguised as a picture
 * ([DisguisedSegment]): the picture before the MPEG-TS data is dropped. Anything else
 * (playlists, normal segments, files) passes through untouched.
 *
 * [skips] remembers how many bytes were dropped per address, so a load the player resumes
 * mid-segment (after a network error) asks the server for the right bytes.
 */
@OptIn(UnstableApi::class)
class UndisguiseDataSource(
    private val upstream: DataSource,
    private val skips: MutableMap<String, Long>,
) : DataSource {

    private var pending: ByteArray = EMPTY
    private var pendingPos = 0

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        pending = EMPTY
        pendingPos = 0
        val key = dataSpec.uri.toString()
        if (dataSpec.position > 0) {
            val skip = skips[key] ?: return upstream.open(dataSpec)
            return upstream.open(dataSpec.buildUpon().setPosition(dataSpec.position + skip).build())
        }
        val length = upstream.open(dataSpec)
        val head = readUpTo(DisguisedSegment.HEAD_BYTES)
        if (!DisguisedSegment.startsWithImage(head)) {
            pending = head
            return length
        }
        val data = readUntilTs(head)
        val start = DisguisedSegment.tsStart(data) ?: run {
            pending = data // no video found: the player reports the error as before
            return length
        }
        skips[key] = start.toLong()
        pending = data.copyOfRange(start, data.size)
        return if (length == C.LENGTH_UNSET.toLong()) length else length - start
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (pendingPos < pending.size) {
            val n = minOf(length, pending.size - pendingPos)
            System.arraycopy(pending, pendingPos, buffer, offset, n)
            pendingPos += n
            return n
        }
        return upstream.read(buffer, offset, length)
    }

    override fun getUri(): Uri? = upstream.uri
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        pending = EMPTY
        pendingPos = 0
        upstream.close()
    }

    /** Up to [max] bytes from the start (fewer at the end of the data). */
    private fun readUpTo(max: Int): ByteArray {
        val out = ByteArray(max)
        var size = 0
        while (size < max) {
            val n = upstream.read(out, size, max - size)
            if (n == C.RESULT_END_OF_INPUT) break
            size += n
        }
        return out.copyOf(size)
    }

    /** Reads on until the video start shows up, the data ends, or [MAX_PICTURE_BYTES]. */
    private fun readUntilTs(head: ByteArray): ByteArray {
        var data = head.copyOf(maxOf(head.size, CHUNK))
        var size = head.size
        while (size < MAX_PICTURE_BYTES) {
            if (size == data.size) data = data.copyOf(minOf(data.size * 2, MAX_PICTURE_BYTES + DisguisedSegment.SCAN_OVERLAP))
            val n = upstream.read(data, size, data.size - size)
            if (n == C.RESULT_END_OF_INPUT) break
            val from = size - DisguisedSegment.SCAN_OVERLAP
            size += n
            if (DisguisedSegment.tsStart(data, size, from) != null) break
        }
        return data.copyOf(size)
    }

    class Factory(private val upstream: DataSource.Factory) : DataSource.Factory {
        private val skips: MutableMap<String, Long> = ConcurrentHashMap()
        override fun createDataSource(): DataSource = UndisguiseDataSource(upstream.createDataSource(), skips)
    }

    private companion object {
        val EMPTY = ByteArray(0)
        const val CHUNK = 64 * 1024
        /** Pictures seen are tens of KB; past this the segment is left alone. */
        const val MAX_PICTURE_BYTES = 8 * 1024 * 1024
    }
}
