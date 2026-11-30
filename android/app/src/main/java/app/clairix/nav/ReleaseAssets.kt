package app.clairix.nav

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * How the map downloads ([GraphStore], [VectorMapStore]) read the files of a region's
 * `maps-<slug>` release: whole, in part, or as a checksum held to its signature by the
 * Clairix asset signing key. Release assets redirect to GitHub's object storage; an https to
 * http redirect is never followed.
 */
internal class ReleaseAssets {

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(false)
        .build()

    /** [url], or bytes [range] ("bytes=0-126") of it. The caller closes the response. */
    suspend fun get(url: String, range: String? = null): Response {
        val request = Request.Builder().url(url).header("Accept", "application/octet-stream")
        if (range != null) request.header("Range", range)
        val call = http.newCall(request.build())
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { cont.resumeWithException(e) }
                // A response that arrives after cancellation must still be closed, or its connection leaks.
                override fun onResponse(call: Call, response: Response) { cont.resume(response) { response.close() } }
            })
        }
    }

    /** Bytes [from]..[to] of [url], and the whole file's size. */
    suspend fun range(url: String, from: Long, to: Long): Pair<ByteArray, Long> {
        get(url, range = "bytes=$from-$to").use { res ->
            if (res.code == 404) throw IOException("No map has been published for this region yet")
            // 200 would be the whole map: refused here, and the response closed unread.
            if (res.code != 206) throw IOException("The map's size could not be read: HTTP ${res.code}")
            val total = MapDownloads.totalFromContentRange(res.header("Content-Range"))
                ?: throw IOException("The map's size could not be read")
            val body = res.body ?: throw IOException("The map's size could not be read")
            val want = to - from + 1
            val source = body.source()
            source.request(want)
            return source.buffer.readByteArray(minOf(want, source.buffer.size)) to total
        }
    }

    /**
     * The checksum published at [url], once its signature ([url].sig) by the Clairix asset
     * signing key has checked: the checksum file's exact bytes are what was signed, and the
     * download is then held to it. A file without a signature, or with one by another key,
     * is never installed.
     */
    suspend fun signedChecksum(url: String): String {
        val checksum = small(url, "The map checksum")
        val signature = small("$url.sig", "The map signature")
        if (!AssetSignature.verify(checksum, String(signature, Charsets.US_ASCII))) {
            throw IOException("The published map is not signed by the Clairix release key")
        }
        val hex = String(checksum, Charsets.UTF_8).trim().substringBefore(' ')
        if (!SHA256_RE.matches(hex)) throw IOException("The published map checksum is malformed")
        return hex
    }

    /** A small published file (a checksum, a signature), whole, or an error naming [what]. */
    private suspend fun small(url: String, what: String): ByteArray {
        get(url).use { res ->
            if (res.code == 404) throw IOException("$what has not been published for this region yet")
            if (!res.isSuccessful) throw IOException("$what download failed: HTTP ${res.code}")
            val body = res.body ?: throw IOException("$what download returned no data")
            val source = body.source()
            source.request(SMALL_FILE_MAX + 1)
            if (source.buffer.size > SMALL_FILE_MAX) throw IOException("$what is larger than it can be")
            return source.buffer.readByteArray()
        }
    }

    companion object {
        val SHA256_RE = Regex("^[0-9a-fA-F]{64}$")

        /** A checksum or signature file is a line; anything bigger is not one. */
        private const val SMALL_FILE_MAX = 1024L
    }
}
