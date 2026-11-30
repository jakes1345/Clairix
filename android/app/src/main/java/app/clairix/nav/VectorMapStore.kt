package app.clairix.nav

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** A state's offline vector map on the phone. */
data class InstalledVectorMap(val slug: String, val file: File, val sizeBytes: Long, val header: PmtilesHeader) {
    val name: String get() = GraphStore.US_STATES.firstOrNull { it.slug == slug }?.name ?: slug
}

/** What a published vector map weighs, read from its first bytes without downloading it. */
data class PublishedVectorMap(val slug: String, val bytes: Long, val header: PmtilesHeader?)

/**
 * The offline vector maps, one optional download per state beside its road graph: the
 * map-<slug>.pmtiles the Maps workflow publishes on the region's `maps-<slug>` release,
 * held to its signed checksum and to the header checks of [PmtilesHeader] before it is
 * installed. MapLibre reads the file in place (pmtiles://file://), so the whole map draws
 * with no connection and no tile server learns where the owner looks.
 *
 * They live in the app's private no-backup directory (noBackupFilesDir/maps), like the
 * tile cache: which states' maps a phone holds says where its owner lives and goes. Each
 * file is named after the checksum it was installed with, so an update is a new file and
 * MapLibre, which keeps an open map's directories in memory by its address, never reads
 * the new file through the old one's.
 */
class VectorMapStore(context: Context) {

    companion object {
        private const val PROGRESS_STEP_BYTES = 256 * 1024L

        /** The largest file GitHub serves as a release asset. */
        const val MAX_BYTES = 2L * 1024 * 1024 * 1024
        private const val SUFFIX = ".pmtiles"
        private const val NAME_HASH_CHARS = 12

        fun downloadUrl(slug: String): String = "${GraphStore.RELEASE_BASE}/maps-$slug/map-$slug.pmtiles"

        fun dir(context: Context): File = File(context.applicationContext.noBackupFilesDir, "maps")

        /** The slug a file in [dir] belongs to, or null when it is not an installed map ("<slug>.<hash>.pmtiles"). */
        internal fun slugOfFile(name: String): String? {
            if (!name.endsWith(SUFFIX)) return null
            val stem = name.removeSuffix(SUFFIX)
            val slug = stem.substringBeforeLast('.', "")
            val hash = stem.substringAfterLast('.', "")
            if (hash.length != NAME_HASH_CHARS || hash.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
            return slug.takeIf { GraphStore.SLUG_RE.matches(it) }
        }

        internal fun fileName(slug: String, sha256: String): String = "$slug.${sha256.lowercase().take(NAME_HASH_CHARS)}$SUFFIX"

        /**
         * The maps on the phone that open: one per state, the newest file when an update left
         * two. Reads each file's header. File I/O.
         */
        fun installed(context: Context): List<InstalledVectorMap> {
            val files = dir(context).listFiles { f -> f.isFile && slugOfFile(f.name) != null } ?: return emptyList()
            return files.sortedByDescending { it.lastModified() }
                .distinctBy { slugOfFile(it.name) }
                .mapNotNull { f -> readHeader(f)?.let { InstalledVectorMap(slugOfFile(f.name)!!, f, f.length(), it) } }
                .sortedBy { it.slug }
        }

        /** The header of [f] when it is a map the app draws; null when it is not, or cannot be read. */
        private fun readHeader(f: File): PmtilesHeader? = runCatching {
            val raw = ByteArray(PmtilesHeader.HEADER_BYTES)
            RandomAccessFile(f, "r").use { it.readFully(raw) }
            PmtilesHeader.parse(raw)
        }.getOrNull()?.takeIf { it.problems(f.length()).isEmpty() }
    }

    private val app = context.applicationContext
    private val dir = dir(app)
    private val assets = ReleaseAssets()

    private val _progress = MutableStateFlow<GraphDownload>(GraphDownload.Idle)
    val progress: StateFlow<GraphDownload> = _progress.asStateFlow()

    fun installed(): List<InstalledVectorMap> = installed(app)

    private fun checksumFile(slug: String): File = File(dir, "$slug$SUFFIX.sha256")

    /** The signed SHA-256 [slug]'s installed map was downloaded with; null when none is installed. */
    fun recordedChecksum(slug: String): String? {
        if (!GraphStore.SLUG_RE.matches(slug) || installed().none { it.slug == slug }) return null
        return runCatching { checksumFile(slug).readText(Charsets.US_ASCII).trim() }.getOrNull()
            ?.takeIf { ReleaseAssets.SHA256_RE.matches(it) }
    }

    /** The checksum published for [slug]'s vector map today, once its signature has checked. */
    suspend fun publishedChecksum(slug: String): String = withContext(Dispatchers.IO) {
        require(GraphStore.SLUG_RE.matches(slug)) { "Not a map region: $slug" }
        assets.signedChecksum(downloadUrl(slug) + ".sha256")
    }

    /** What [slug]'s published vector map weighs, from its first bytes: the response says the whole file's size. */
    suspend fun published(slug: String): PublishedVectorMap = withContext(Dispatchers.IO) {
        require(GraphStore.SLUG_RE.matches(slug)) { "Not a map region: $slug" }
        val (head, total) = assets.range(downloadUrl(slug), 0, PmtilesHeader.HEADER_BYTES - 1L)
        PublishedVectorMap(slug, total, runCatching { PmtilesHeader.parse(head) }.getOrNull())
    }

    /** Removes [slug]'s vector map and anything left of an unfinished download of it. */
    fun delete(slug: String): Boolean {
        if (!GraphStore.SLUG_RE.matches(slug)) return false
        File(dir, "$slug$SUFFIX.tmp").delete()
        checksumFile(slug).delete()
        val files = dir.listFiles { f -> slugOfFile(f.name) == slug }.orEmpty()
        val ok = files.all { !it.exists() || it.delete() }
        OfflineMaps.refresh(app)
        return ok
    }

    /**
     * Downloads and installs [slug]'s vector map, reporting through [progress]. Nothing is
     * installed unless the file's SHA-256 is the signed one and its header is one the map
     * reads; any failure leaves the map already installed, if there is one, as it was.
     */
    suspend fun download(slug: String): Result<File> = withContext(Dispatchers.IO) {
        if (!GraphStore.SLUG_RE.matches(slug)) return@withContext Result.failure(IllegalArgumentException("Not a map region: $slug"))
        dir.mkdirs()
        val tmp = File(dir, "$slug$SUFFIX.tmp")
        try {
            _progress.value = GraphDownload.Downloading(slug, 0, null)
            val expected = assets.signedChecksum(downloadUrl(slug) + ".sha256")
            val actual = fetch(downloadUrl(slug), tmp, slug)
            if (!actual.equals(expected, ignoreCase = true)) throw IOException("The offline map download failed its checksum")
            currentCoroutineContext().ensureActive()
            _progress.value = GraphDownload.Installing(slug)
            val header = readHeader(tmp) ?: throw IOException("The downloaded file is not an offline map this app can draw")
            if (header.problems(tmp.length()).isNotEmpty()) throw IOException("The downloaded offline map is damaged")
            val target = File(dir, fileName(slug, expected))
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            runCatching { checksumFile(slug).writeText(expected.lowercase(), Charsets.US_ASCII) }
            // The map it replaces: maps drawing from it keep their open file until they move to the new one.
            dir.listFiles { f -> slugOfFile(f.name) == slug && f.name != target.name }?.forEach { it.delete() }
            OfflineMaps.refresh(app)
            _progress.value = GraphDownload.Done(slug)
            Result.success(target)
        } catch (e: kotlinx.coroutines.CancellationException) {
            tmp.delete()
            _progress.value = GraphDownload.Idle
            throw e
        } catch (e: IOException) {
            failed(tmp, slug, e)
        } catch (e: IllegalArgumentException) {
            // A malformed address or redirect, from OkHttp.
            failed(tmp, slug, e)
        } catch (e: IllegalStateException) {
            failed(tmp, slug, e)
        }
    }

    private fun failed(tmp: File, slug: String, e: Exception): Result<File> {
        tmp.delete()
        _progress.value = GraphDownload.Failed(slug, e.message ?: e.javaClass.simpleName)
        return Result.failure(e)
    }

    /** Streams [url] into [out] and returns its SHA-256 in hex. */
    private suspend fun fetch(url: String, out: File, slug: String): String {
        val sha = MessageDigest.getInstance("SHA-256")
        assets.get(url).use { res ->
            if (!res.isSuccessful) {
                throw IOException(if (res.code == 404) "No offline map has been published for $slug yet" else "Offline map download failed: HTTP ${res.code}")
            }
            val body = res.body ?: throw IOException("Offline map download returned no data")
            val total = body.contentLength().takeIf { it > 0 }
            if (total != null && total > MAX_BYTES) throw IOException("The offline map download is too large")
            val received = body.byteStream().use { input -> out.outputStream().buffered().use { copy(input, it, sha, slug, total) } }
            if (total != null && received != total) throw IOException("Offline map download was cut short")
            _progress.value = GraphDownload.Downloading(slug, received, total)
        }
        return sha.digest().joinToString("") { "%02x".format(it) }
    }

    /** Copies [input] to [output] and into [sha], reporting progress; returns the bytes copied. */
    private suspend fun copy(input: InputStream, output: OutputStream, sha: MessageDigest, slug: String, total: Long?): Long {
        val ctx = currentCoroutineContext()
        val buf = ByteArray(64 * 1024)
        var received = 0L
        var reported = 0L
        while (true) {
            ctx.ensureActive()
            val n = input.read(buf)
            if (n < 0) return received
            received += n
            if (received > MAX_BYTES) throw IOException("The offline map download is too large")
            sha.update(buf, 0, n)
            output.write(buf, 0, n)
            if (received - reported >= PROGRESS_STEP_BYTES) {
                reported = received
                _progress.value = GraphDownload.Downloading(slug, received, total)
            }
        }
    }
}

/**
 * The offline vector maps on the phone, for every map in the app: the Map tab, a place's map
 * and the Drive tab all draw from these when there are any ([MapBackground.choose]).
 */
object OfflineMaps {
    private val _installed = MutableStateFlow<List<VectorMapFile>>(emptyList())
    val installed: StateFlow<List<VectorMapFile>> = _installed.asStateFlow()

    @Volatile private var loaded = false

    /** Reads the maps on the phone again (after a download or a deletion). File I/O. */
    fun refresh(context: Context) {
        val now = VectorMapStore.installed(context).map { VectorMapFile(it.slug, it.file.absolutePath) }
        loaded = true
        if (now != _installed.value) _installed.value = now
    }

    /** [refresh], once per process. File I/O. */
    fun load(context: Context) {
        if (!loaded) refresh(context)
    }
}
