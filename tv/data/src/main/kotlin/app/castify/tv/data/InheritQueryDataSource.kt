package app.castify.tv.data

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import app.castify.domain.inspection.PlaylistQuery

/**
 * Some servers list sub-playlists without the access token that is on the stream's address,
 * and refuse them (401/403) without it. When a request on the stream's server is refused,
 * it is sent again with the stream address's query ([PlaylistQuery]); from then on every
 * such request of this stream carries it directly. Streams that work are untouched.
 */
@OptIn(UnstableApi::class)
class InheritQueryDataSource(
    private val upstream: DataSource,
    private val streamUrl: String,
    private val state: State,
) : DataSource {

    /** Shared by the requests of one stream. */
    class State { @Volatile var inherit = false }

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        val url = dataSpec.uri.toString()
        val inherited = PlaylistQuery.inherit(streamUrl, url)
        if (inherited == url) return upstream.open(dataSpec)
        val withQuery = dataSpec.withUri(Uri.parse(inherited))
        if (state.inherit) return upstream.open(withQuery)
        return try {
            upstream.open(dataSpec)
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            if (e.responseCode != 401 && e.responseCode != 403) throw e
            upstream.close()
            upstream.open(withQuery).also { state.inherit = true }
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = upstream.read(buffer, offset, length)
    override fun getUri(): Uri? = upstream.uri
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders
    override fun close() = upstream.close()

    class Factory(private val upstream: DataSource.Factory, private val streamUrl: String) : DataSource.Factory {
        private val state = State()
        override fun createDataSource(): DataSource = InheritQueryDataSource(upstream.createDataSource(), streamUrl, state)
    }
}
