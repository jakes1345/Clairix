package app.clairix.nav

import android.content.Context
import android.util.Log
import app.clairix.BuildConfig
import app.clairix.analysis.ScanPacing
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Cache
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.maplibre.android.MapLibre
import org.maplibre.android.module.http.HttpRequestUtil
import org.maplibre.android.offline.OfflineManager
import org.maplibre.android.storage.FileSource
import java.io.File

/**
 * Where the maps get their background, for the Map tab, a place's map and navigation alike.
 *
 * With a state's offline vector map installed ([VectorMapStore]) the maps draw from it and
 * ask no server for anything. Without one they draw raster tiles from [config]: the signed
 * tile setting from the `relays` release once one has been verified ([adopt], called by
 * [app.clairix.comms.RelayDirectory]), OpenStreetMap's own server until then.
 *
 * A tile cache is a record of where the owner has been: every area looked at, every route
 * driven, at street level, with when each tile was fetched. MapLibre would keep one of its
 * own in a database in the app's files; here it keeps none (its ambient cache is set to
 * nothing, and its database is moved to the private no-backup directory), and every request
 * it makes goes through one HTTP client that keeps tiles in the app's private no-backup
 * directory, capped in size, and pruned with the rest of the history ([prune], from
 * [app.clairix.security.HistoryRetention]). That client asks only [config]'s server, for
 * tiles only ([TileConfig.isTile]): whatever else a style or the library might ask for is
 * answered on the phone with an error and never sent. Every answer the server gives is
 * counted ([outage]), so a server that refuses or fails them all is named on the map
 * instead of leaving it blank.
 */
object MapTiles {

    private const val TAG = "MapTiles"

    /** The project's site and support address, published on clairix.app and in the terms. */
    private const val CONTACT_URL = "https://clairix.app"
    private const val CONTACT_EMAIL = "support@clairix.app"

    /**
     * What the tile server sees on every request: the app, its version and
     * how to reach the project, as the OpenStreetMap tile usage policy asks.
     */
    internal fun userAgent(version: String): String = "Clairix/$version (+$CONTACT_URL; $CONTACT_EMAIL)"

    private val _config = MutableStateFlow(TileConfig.DEFAULT)

    /** The server the maps draw from now, while no offline map is installed. */
    val config: StateFlow<TileConfig> = _config.asStateFlow()

    @Volatile private var heldLoaded = false

    private val health = TileHealth()
    private val healthLock = Any()
    private val _outage = MutableStateFlow<TileHealth.Outage?>(null)

    /** Non-null while the tile server refuses or fails every tile ([TileHealth]). */
    val outage: StateFlow<TileHealth.Outage?> = _outage.asStateFlow()

    /**
     * Tiles are kept a week past what the server allows, so a map left open
     * does not download its whole viewport again on every redraw; the server's
     * own headers stay the minimum, as the OSM tile usage policy asks.
     */
    const val EXTRA_LIFETIME_MS = 7L * 24 * 60 * 60 * 1000
    private const val CACHE_MAX_BYTES = 64L * 1024 * 1024

    /** What a request the maps' client never sends is answered with: not counted as the server's answer. */
    private const val REFUSED_STATUS = 404

    private var configured = false
    private var cache: Cache? = null
    private val cacheLock = Any()

    private fun base(context: Context) = File(context.applicationContext.noBackupFilesDir, "maptiles")

    private fun cacheDir(context: Context) = File(base(context), "http")

    /** The one tile cache of this process: the maps' client and [prune] share it. */
    private fun cache(context: Context): Cache = synchronized(cacheLock) {
        cache ?: Cache(cacheDir(context), CACHE_MAX_BYTES).also { cache = it }
    }

    /** Sets MapLibre up once per process. Main thread (called from composition). */
    fun configure(context: Context) {
        if (configured) return
        configured = true
        val app = context.applicationContext
        MapLibre.getInstance(app)
        HttpRequestUtil.setOkHttpClient(client(cache(app)))
        // MapLibre keeps no tiles of its own; its (then empty) database is kept out of backups too.
        OfflineManager.getInstance(app).setMaximumAmbientCacheSize(0, null)
        val db = File(app.noBackupFilesDir, "maplibre").apply { mkdirs() }
        FileSource.setResourcesCachePath(db.absolutePath, object : FileSource.ResourcesCachePathChangeCallback {
            override fun onSuccess(path: String) = Unit
            override fun onError(message: String) {
                Log.w(TAG, "MapLibre's database stays where it was: $message")
            }
        })
        // Where earlier versions kept tiles: osmdroid's cache, first in shared external
        // storage, then in the no-backup directory. Nothing reads them any more.
        runCatching { app.getExternalFilesDir(null)?.let { File(it, "osmdroid").deleteRecursively() } }
        runCatching { File(app.noBackupFilesDir, "osmdroid").deleteRecursively() }
        held(app)
    }

    /**
     * The client every MapLibre request goes through: [config]'s tiles only, with the
     * Clairix User-Agent, kept in the private cache for a week past what the server allows,
     * and every answer counted.
     */
    private fun client(cache: Cache): OkHttpClient = OkHttpClient.Builder()
        .cache(cache)
        .followSslRedirects(false)
        .addInterceptor(Interceptor { chain ->
            val request = chain.request()
            val config = _config.value
            if (!config.isTile(request.url.toString())) {
                // Never sent: a style or the library asking for something other than a tile.
                Log.w(TAG, "Not a tile of ${config.name}'s server; not requested")
                return@Interceptor refused(chain)
            }
            val response = chain.proceed(request.newBuilder().header("User-Agent", userAgent(BuildConfig.VERSION_NAME)).build())
            recordAnswer(response.code)
            response
        })
        .addNetworkInterceptor(Interceptor { chain ->
            val response = chain.proceed(chain.request())
            val control = response.cacheControl
            val lifetime = TileConfig.cacheLifetimeSec(control.maxAgeSeconds, control.noStore, response.isSuccessful, EXTRA_LIFETIME_MS / 1000)
            if (lifetime == null) {
                response
            } else {
                response.newBuilder().header("Cache-Control", "max-age=$lifetime").removeHeader("Pragma").removeHeader("Expires").build()
            }
        })
        .build()

    private fun refused(chain: Interceptor.Chain): Response = Response.Builder()
        .request(chain.request())
        .protocol(Protocol.HTTP_1_1)
        .code(REFUSED_STATUS)
        .message("Not requested")
        .body(ByteArray(0).toResponseBody(null))
        .build()

    private fun settingFile(context: Context) = File(File(context.applicationContext.filesDir, "relays"), "tiles.json")

    /**
     * The verified tile setting this phone holds, read from disk on first use
     * (it is written there only after its signature checked, by [adopt]);
     * null while it holds none and the maps use [TileConfig.DEFAULT].
     */
    fun held(context: Context): TileConfig? {
        if (!heldLoaded) {
            synchronized(this) {
                if (!heldLoaded) {
                    val stored = runCatching {
                        settingFile(context).takeIf { it.isFile && it.length() <= MAX_SETTING_BYTES }
                            ?.let { TileConfig.parse(it.readText(Charsets.UTF_8), System.currentTimeMillis() / 1000) }
                    }.onFailure { Log.w(TAG, "The stored tile setting is unreadable: ${it.message}") }.getOrNull()
                    if (stored != null && stored.issued > _config.value.issued) _config.value = stored
                    heldLoaded = true
                }
            }
        }
        return _config.value.takeIf { it.issued > 0 }
    }

    /**
     * Keeps a downloaded setting whose signature and issue date
     * [TileConfig.accept] has checked, and moves the maps to its server.
     */
    fun adopt(context: Context, raw: ByteArray, config: TileConfig) {
        val file = settingFile(context)
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(raw)
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
        synchronized(this) {
            heldLoaded = true
            if (config.issued > _config.value.issued) _config.value = config
        }
        synchronized(healthLock) {
            health.reset()
            _outage.value = null
        }
    }

    /** The HTTP status one tile request was answered with. Any thread. */
    internal fun recordAnswer(status: Int) {
        synchronized(healthLock) { _outage.value = health.record(status, System.currentTimeMillis()) }
    }

    /** A tile setting is a few hundred bytes; anything this large is not one. */
    const val MAX_SETTING_BYTES = 16L * 1024

    /**
     * Deletes tiles fetched before [cutoff]. Each cached answer's metadata file is written
     * when it is fetched (or checked again with the server), so its modification time is when
     * the tile was last fetched. The oldest is read first, from the file times alone, and the
     * cache is walked only when that one is past the cutoff; on most passes none is. File
     * I/O; off the main thread.
     */
    fun prune(context: Context, cutoff: Long) {
        val dir = cacheDir(context)
        if (!dir.isDirectory) return
        val oldest = dir.listFiles { f -> f.name.endsWith(".0") }?.minOfOrNull { it.lastModified() }
        if (!pruneDue(oldest, cutoff)) return
        runCatching {
            val urls = cache(context).urls()
            while (urls.hasNext()) {
                val url = urls.next().toHttpUrlOrNull()
                val fetched = url?.let { File(dir, Cache.key(it) + ".0").lastModified() } ?: 0L
                if (url == null || fetched < cutoff) urls.remove()
            }
        }.onFailure { Log.w(TAG, "The tile cache could not be pruned: ${it.message}") }
    }

    /** Whether a cache whose oldest tile was fetched at [oldestFetched] (null when it holds none) has any to delete for [cutoff]. */
    internal fun pruneDue(oldestFetched: Long?, cutoff: Long): Boolean = ScanPacing.holdsOlderThan(oldestFetched, cutoff)
}
