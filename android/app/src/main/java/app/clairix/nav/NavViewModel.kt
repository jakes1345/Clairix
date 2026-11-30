package app.clairix.nav

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.location.Location
import android.net.ConnectivityManager
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.clairix.analysis.FixRequest
import app.clairix.analysis.LocationClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.Locale
import kotlin.math.abs

/** How a stretch of road is flowing compared with its free-flow speed. */
enum class TrafficLevel { FREE, SLOW, HEAVY, STOPPED, UNKNOWN }

/** Consecutive route edges with the same [level], drawn as one polyline. */
data class TrafficRun(val points: List<LatLon>, val level: TrafficLevel)

/** Whether a road graph is loaded for navigation. */
sealed interface GraphState {
    data object None : GraphState
    data class Loading(val slug: String, val name: String) : GraphState
    data class Ready(val slug: String, val name: String, val graph: RoadGraph) : GraphState
    data class Failed(val slug: String, val name: String, val message: String) : GraphState
}

/** Where a search's results came from. */
enum class SearchSource { NONE, OFFLINE, ONLINE }

/**
 * What a map download would cost, asked before it starts: the road graph
 * ([NavViewModel.prepareDownload]) or the optional offline vector map
 * ([NavViewModel.prepareVectorDownload]).
 */
sealed interface DownloadPrompt {
    val region: MapRegion

    /** The published map is being weighed; [vector] for the offline vector map. */
    data class Checking(override val region: MapRegion, val vector: Boolean = false) : DownloadPrompt

    /** The offline vector map's cost, as [MapDownloads.vectorPlan] works it out. */
    data class VectorReady(
        override val region: MapRegion,
        /** Null when the map's size could not be read (no connection, or GitHub did not answer). */
        val published: PublishedVectorMap?,
        val plan: MapDownloads.Plan,
        /** Whether this state's vector map is already on the phone. */
        val installed: Boolean,
    ) : DownloadPrompt

    data class Ready(
        override val region: MapRegion,
        /** Null when the map's size and date could not be read (no connection, or GitHub did not answer). */
        val published: PublishedGraph?,
        val plan: MapDownloads.Plan,
        /** When the map of this region already on the phone was built; null when there is none. */
        val installedBuiltAtSec: Long?,
    ) : DownloadPrompt
}

data class SearchState(
    val query: String = "",
    val loading: Boolean = false,
    val results: List<Place> = emptyList(),
    val error: String? = null,
    val source: SearchSource = SearchSource.NONE,
)

/** The route choice shown before navigating to [dest]. */
data class RouteOptions(
    val dest: Place,
    val loading: Boolean = true,
    val routes: List<Route> = emptyList(),
    val selected: Int = 0,
    val error: String? = null,
    /** Known plate readers each of [routes] passes, by index; empty until the region's list is known. */
    val cameraCounts: List<Int> = emptyList(),
) {
    val selectedRoute: Route? get() = routes.getOrNull(selected)

    /** How many known readers route [index] passes, or null when the list is not known for this map. */
    fun camerasOn(index: Int): Int? = cameraCounts.getOrNull(index)
}

/**
 * Owns one region's navigation stack (graph, traffic, router, probes, navigator) for the Drive
 * tab, plus the destination search and route preview that come before navigating.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NavViewModel(app: Application) : AndroidViewModel(app) {

    private companion object {
        const val PREFS = "nav"
        const val KEY_REGION = "region"
        const val KEY_FUEL_PRICE = "fuel_price_per_gal"
        const val KEY_MUTED = "muted"
        const val KEY_AVOID_CAMERAS = "avoid_cameras"
        const val KEY_WARN_CAMERAS = "warn_cameras"
        const val KEY_SHARE_TRAFFIC = "share_traffic"
        /** Per region: when its published map was last compared with the one on the phone, and what was found. */
        const val KEY_UPDATE_CHECKED = "update_checked_"
        const val KEY_UPDATE_SEEN = "update_seen_"
        /** Per region: when its published vector map was last compared with the one on the phone, and whether it differed. */
        const val KEY_VECTOR_CHECKED = "vector_checked_"
        const val KEY_VECTOR_STALE = "vector_stale_"
        /** How long the size and date of a published map may take to read before the download is offered without them. */
        const val PROBE_TIMEOUT_MS = 15_000L
        const val DEFAULT_FUEL_PRICE = 3.50f
        const val RECOLOR_INTERVAL_MS = 30_000L
        const val IDLE_TRAFFIC_INTERVAL_MS = 60_000L
        /** HERE / TomTom incidents while previewing routes; the navigator refreshes them every 2 min while driving. */
        const val PROVIDER_PREVIEW_INTERVAL_MS = 5 * 60_000L
        /** How often closures are re-evaluated, so work zones take effect and lapse on time. */
        const val CLOSURE_TICK_MS = 60_000L
        const val LOCATION_INTERVAL_MS = 2_000L
        const val FIRST_FIX_WAIT_MS = 20_000L
        const val LIVE_TRAFFIC_WAIT_MS = 4_000L
        /** Share of the free heap a region's routing arrays and spatial index may take. */
        const val HEAP_BUDGET_SHARE = 0.6
        const val REPORT_SNAP_M = 35.0
        const val REPORT_HEADING_TOLERANCE_DEG = 60.0
        /** Destinations this far outside the map's box cannot be snapped to any road in it. */
        const val OUTSIDE_MARGIN_DEG = 0.05
        val CLASS_KPH = doubleArrayOf(105.0, 85.0, 65.0, 55.0, 45.0, 40.0, 30.0, 15.0)
    }

    /** Everything built from one installed graph. */
    private class Session(
        val slug: String,
        val graph: RoadGraph,
        val traffic: TrafficClient,
        val router: Router,
        val navigator: Navigator,
        val workZones: WorkZoneFeed,
        val closures: RoadClosures,
        val cameras: CameraFeed,
        val cameraPenalties: CameraPenalties,
    )

    private val ctx: Context get() = getApplication()
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val store = GraphStore(app)
    private val vectorStore = VectorMapStore(app)
    private val geocoder = Geocoder(app)

    private val session = MutableStateFlow<Session?>(null)

    private val _graph = MutableStateFlow<GraphState>(GraphState.None)
    val graph: StateFlow<GraphState> = _graph.asStateFlow()

    private val _installed = MutableStateFlow<List<InstalledRegion>>(emptyList())
    val installed: StateFlow<List<InstalledRegion>> = _installed.asStateFlow()

    val download: StateFlow<GraphDownload> = store.progress

    private val _vectorMaps = MutableStateFlow<List<InstalledVectorMap>>(emptyList())
    /** The offline vector maps on the phone. */
    val vectorMaps: StateFlow<List<InstalledVectorMap>> = _vectorMaps.asStateFlow()

    /** Where an offline vector map download stands. */
    val vectorDownload: StateFlow<GraphDownload> = vectorStore.progress

    private val _vectorUpdates = MutableStateFlow<Set<String>>(emptySet())
    /** States whose published vector map differs from the one on the phone ([MapDownloads.vectorOffer]). */
    val vectorUpdates: StateFlow<Set<String>> = _vectorUpdates.asStateFlow()
    val regions: List<MapRegion> = GraphStore.US_STATES

    private val _location = MutableStateFlow<Location?>(null)
    /** The latest fix from this screen's own location updates (used before and between drives). */
    val location: StateFlow<Location?> = _location.asStateFlow()

    private val _hasPermission = MutableStateFlow(checkPermission())
    val hasPermission: StateFlow<Boolean> = _hasPermission.asStateFlow()

    private val _search = MutableStateFlow(SearchState())
    val search: StateFlow<SearchState> = _search.asStateFlow()

    private val _options = MutableStateFlow<RouteOptions?>(null)
    val options: StateFlow<RouteOptions?> = _options.asStateFlow()

    val navState: StateFlow<NavState> = session
        .flatMapLatest { it?.navigator?.state ?: flowOf(NavState.Idle()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, NavState.Idle())

    val incidents: StateFlow<List<Incident>> = session
        .flatMapLatest { it?.traffic?.incidents ?: flowOf(emptyList()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val trafficAvailable: StateFlow<Boolean> = session
        .flatMapLatest { it?.traffic?.available ?: flowOf(false) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _muted = MutableStateFlow(prefs.getBoolean(KEY_MUTED, false))
    val muted: StateFlow<Boolean> = _muted.asStateFlow()

    private val _avoidCameras = MutableStateFlow(prefs.getBoolean(KEY_AVOID_CAMERAS, true))
    /** Route around known plate readers: each one on a route costs a detour of up to [CameraPenalties.PENALTY_SEC]. */
    val avoidCameras: StateFlow<Boolean> = _avoidCameras.asStateFlow()

    private val _warnCameras = MutableStateFlow(prefs.getBoolean(KEY_WARN_CAMERAS, true))
    /** Say "plate reader ahead" while driving; the reader is shown on the map and in the banner either way. */
    val warnCameras: StateFlow<Boolean> = _warnCameras.asStateFlow()

    private val _shareTraffic = MutableStateFlow(prefs.getBoolean(KEY_SHARE_TRAFFIC, true))
    /**
     * "Share traffic data": while navigating, anonymous speed samples, and while
     * navigating or previewing a route, the box around it for HERE/TomTom incidents.
     * Off, neither is sent; reports you make yourself and live speeds for the region still work.
     */
    val shareTraffic: StateFlow<Boolean> = _shareTraffic.asStateFlow()

    /** The loaded region's known plate readers, for the map. */
    val knownCameras: StateFlow<List<KnownCamera>> = session
        .flatMapLatest { it?.cameras?.cameras ?: flowOf(emptyList()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val cameraStatus: StateFlow<CameraFeed.Status> = session
        .flatMapLatest { it?.cameras?.status ?: flowOf(CameraFeed.Status.Unknown) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, CameraFeed.Status.Unknown)

    /** Whether the loaded region has a work-zone list and how old it is, for the route options sheet. */
    val workZoneStatus: StateFlow<WorkZoneFeed.Status> = session
        .flatMapLatest { it?.workZones?.status ?: flowOf(WorkZoneFeed.Status.Unknown) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, WorkZoneFeed.Status.Unknown)

    /** Where spoken directions are made; the route options say so when it may be off the phone. */
    val voice: StateFlow<VoiceSource> = session
        .flatMapLatest { it?.navigator?.voice ?: flowOf(VoiceSource.UNKNOWN) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, VoiceSource.UNKNOWN)

    /** A drive under way with the battery low: its timers run every 5 minutes ([Navigator.lowBattery]). */
    val lowBattery: StateFlow<Boolean> = session
        .flatMapLatest { it?.navigator?.lowBattery ?: flowOf(false) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _updates = MutableStateFlow<Map<String, PublishedGraph>>(emptyMap())
    /** Regions on the phone with a newer published map, and what that map weighs; see [MapDownloads]. */
    val updates: StateFlow<Map<String, PublishedGraph>> = _updates.asStateFlow()

    private val _downloadPrompt = MutableStateFlow<DownloadPrompt?>(null)
    /** The download being weighed or offered, before anything is fetched. */
    val downloadPrompt: StateFlow<DownloadPrompt?> = _downloadPrompt.asStateFlow()

    private val _fuelPrice = MutableStateFlow(prefs.getFloat(KEY_FUEL_PRICE, DEFAULT_FUEL_PRICE).toDouble())
    /** US dollars per gallon, for the fuel cost shown on each route. */
    val fuelPricePerGal: StateFlow<Double> = _fuelPrice.asStateFlow()

    private val _answered = MutableStateFlow<Set<String>>(emptySet())
    /** Incidents already answered (or dismissed) at the "Still there?" prompt this session. */
    val answeredIncidents: StateFlow<Set<String>> = _answered.asStateFlow()

    private val messageChannel = Channel<String>(Channel.BUFFERED)
    val messages: Flow<String> = messageChannel.receiveAsFlow()

    private val tick: Flow<Unit> = flow {
        while (true) {
            emit(Unit)
            delay(RECOLOR_INTERVAL_MS)
        }
    }

    /** Traffic colouring of the previewed route. */
    val previewRuns: StateFlow<List<TrafficRun>> = runsFor(_options.map { it?.selectedRoute })

    /** Traffic colouring of the route being driven. */
    val navRuns: StateFlow<List<TrafficRun>> = runsFor(navState.map { (it as? NavState.Navigating)?.route })

    /** The map's fixes: Google Play services where the phone has it, Android's own location service otherwise. */
    private val positionClient = LocationClient(app) { fixes -> fixes.lastOrNull()?.let { _location.value = it } }
    private var locationActive = false
    /** Whether the Drive screen is in front, as [setLocationActive] is told; the minute loop waits on it. */
    private val screenResumed = MutableStateFlow(false)

    private var loadJob: Job? = null
    private var downloadJob: Job? = null
    private var pendingLoadJob: Job? = null
    private var searchJob: Job? = null
    private var routeJob: Job? = null
    private var reverseJob: Job? = null
    private var promptJob: Job? = null
    private var vectorJob: Job? = null

    /** Gives back routing memory when Android asks; see [NavMemory]. */
    private val memoryCallbacks = object : ComponentCallbacks2 {
        override fun onTrimMemory(level: Int) = trimMemory(level)
        override fun onConfigurationChanged(newConfig: Configuration) = Unit
        override fun onLowMemory() = trimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }

    /** How far from a dropped pin the road it is named after may be. */
    private val PIN_NAME_RADIUS_M = 300.0

    init {
        app.registerComponentCallbacks(memoryCallbacks)
        viewModelScope.launch {
            refreshInstalled()
            val saved = prefs.getString(KEY_REGION, null)
            val pick = _installed.value.firstOrNull { it.slug == saved } ?: _installed.value.firstOrNull()
            // A region chosen or downloaded meanwhile wins over the remembered one.
            if (pick != null && _graph.value == GraphState.None) load(pick.slug)
            checkForUpdates()
        }
        // While not navigating, keep incidents on the map current while the Drive screen is
        // in front; in the background the loop waits for it to return instead of waking
        // every minute. The navigator refreshes traffic itself while driving. See [DriveRefresh].
        viewModelScope.launch {
            val awake = combine(navState, screenResumed) { st, resumed -> DriveRefresh.awake(st is NavState.Navigating, resumed) }
            while (isActive) {
                awake.first { it }
                val s = session.value
                val plan = DriveRefresh.plan(
                    hasSession = s != null, navigating = navState.value is NavState.Navigating,
                    previewing = _options.value != null, resumed = screenResumed.value
                )
                if (s != null) {
                    if (plan.live) s.traffic.refreshLive()
                    if (plan.providers) s.traffic.refreshProviders(PROVIDER_PREVIEW_INTERVAL_MS)
                    if (plan.workZones) s.workZones.refreshIfStale()
                }
                delay(DrivePower.navTimerMs(IDLE_TRAFFIC_INTERVAL_MS, lowBattery.value))
            }
        }
        // Work zones and provider closures feed both the map and the router's closed and slowed edges.
        viewModelScope.launch {
            session.collectLatest { s ->
                if (s == null) return@collectLatest
                val minutes = flow { while (true) { emit(Unit); delay(CLOSURE_TICK_MS) } }
                combine(s.workZones.zones, s.traffic.providerIncidents, minutes) { z, p, _ -> z to p }
                    .collect { (zones, provider) ->
                        // Both walk every zone's geometry; neither belongs on the main thread.
                        withContext(Dispatchers.Default) {
                            s.traffic.setWorkZones(zones)
                            s.closures.update(zones, provider, System.currentTimeMillis() / 1000)
                        }
                    }
            }
        }
        // Known plate readers feed the map, the router's penalties and the navigator's warnings.
        viewModelScope.launch {
            session.collectLatest { s ->
                if (s == null) return@collectLatest
                combine(s.cameras.cameras, _avoidCameras) { c, a -> c to a }.collect { (cams, avoid) ->
                    // Matches every reader to the graph's edges; not on the main thread.
                    withContext(Dispatchers.Default) { s.cameraPenalties.update(cams, avoid) }
                    s.navigator.cameras = cams
                    _options.value?.let { cur ->
                        if (cur.routes.isNotEmpty()) _options.value = cur.copy(cameraCounts = countCameras(s, cur.routes))
                    }
                }
            }
        }
        viewModelScope.launch {
            navState.collect { st ->
                if (st is NavState.Idle && st.error != null) messageChannel.trySend(st.error)
            }
        }
    }

    private fun runsFor(routes: Flow<Route?>): StateFlow<List<TrafficRun>> =
        combine(routes.distinctUntilChanged(), session, tick) { r, s, _ -> r to s }
            .mapLatest { (r, s) ->
                if (r == null || s == null) emptyList() else withContext(Dispatchers.Default) { trafficRuns(s, r) }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // ── Regions ─────────────────────────────────────────────────────────

    /** Lists the graphs on disk (reads each file's header) off the main thread. */
    private suspend fun refreshInstalled() {
        _installed.value = withContext(Dispatchers.IO) { store.installed() }
        _vectorMaps.value = withContext(Dispatchers.IO) { vectorStore.installed() }
        showKnownUpdates()
    }

    /**
     * Weighs [region]'s published map and looks at the phone's free space and connection,
     * before anything is downloaded: [downloadPrompt] shows it, [confirmDownload] starts
     * the download. Without a connection the size is unknown and the prompt says so.
     */
    fun prepareDownload(region: MapRegion) {
        if (downloadJob?.isActive == true) return
        promptJob?.cancel()
        _downloadPrompt.value = DownloadPrompt.Checking(region)
        promptJob = viewModelScope.launch {
            val published = withTimeoutOrNull(PROBE_TIMEOUT_MS) { publishedOrNull(region.slug) }
            val installed = _installed.value.firstOrNull { it.slug == region.slug }
            val free = freeSpace()
            val plan = MapDownloads.plan(published?.compressedBytes, published?.unpackedBytes, free, metered(), installed != null)
            if (installed != null && published != null) rememberPublished(published, System.currentTimeMillis())
            _downloadPrompt.value = DownloadPrompt.Ready(region, published, plan, installed?.builtAtEpochSec)
        }
    }

    /**
     * Weighs [region]'s published offline vector map, as [prepareDownload] does its road
     * graph: its size, the phone's free space and whether the connection is metered, shown
     * before anything is downloaded.
     */
    fun prepareVectorDownload(region: MapRegion) {
        if (vectorJob?.isActive == true) return
        promptJob?.cancel()
        _downloadPrompt.value = DownloadPrompt.Checking(region, vector = true)
        promptJob = viewModelScope.launch {
            val published = withTimeoutOrNull(PROBE_TIMEOUT_MS) { publishedVectorOrNull(region.slug) }
            val installed = _vectorMaps.value.any { it.slug == region.slug }
            val free = freeSpace()
            val plan = MapDownloads.vectorPlan(published?.bytes, free, metered(), installed)
            _downloadPrompt.value = DownloadPrompt.VectorReady(region, published, plan, installed)
        }
    }

    private suspend fun publishedVectorOrNull(slug: String): PublishedVectorMap? = try {
        vectorStore.published(slug)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /** Free space where the maps are kept (the road maps and the offline maps share the app's data partition). */
    private suspend fun freeSpace(): Long = withContext(Dispatchers.IO) { runCatching { ctx.filesDir.usableSpace }.getOrDefault(0L) }

    /** Starts the download [downloadPrompt] offered, if there is room for it. */
    fun confirmDownload() {
        when (val p = _downloadPrompt.value) {
            is DownloadPrompt.Ready -> if (p.plan.enoughSpace) {
                _downloadPrompt.value = null
                downloadRegion(p.region)
            }
            is DownloadPrompt.VectorReady -> if (p.plan.enoughSpace) {
                _downloadPrompt.value = null
                downloadVector(p.region)
            }
            else -> Unit
        }
    }

    /** Downloads [region]'s offline vector map; every map in the app draws from it once it is installed. */
    private fun downloadVector(region: MapRegion) {
        if (vectorJob?.isActive == true) return
        vectorJob = viewModelScope.launch {
            vectorStore.download(region.slug).onSuccess {
                prefs.edit { putLong(KEY_VECTOR_CHECKED + region.slug, System.currentTimeMillis()).remove(KEY_VECTOR_STALE + region.slug) }
                refreshInstalled()
                showKnownUpdates()
            }.onFailure { e ->
                messageChannel.trySend("${region.name} offline map: ${e.message ?: "download failed"}")
            }
        }
    }

    fun cancelVectorDownload() {
        vectorJob?.cancel()
        vectorJob = null
    }

    /** Removes [slug]'s offline vector map; the maps go back to the tile server if it was the last. */
    fun deleteVector(slug: String) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { vectorStore.delete(slug) }
            if (!ok) messageChannel.trySend("Could not delete the ${regionName(slug)} offline map")
            prefs.edit { remove(KEY_VECTOR_CHECKED + slug).remove(KEY_VECTOR_STALE + slug) }
            refreshInstalled()
        }
    }

    fun dismissDownload() {
        promptJob?.cancel()
        _downloadPrompt.value = null
    }

    /** Whether the connection is one the owner may pay for by the megabyte (mobile data, a hotspot); unknown counts as metered. */
    private fun metered(): Boolean =
        runCatching { ctx.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered }.getOrNull() ?: true

    /**
     * Compares each map on the phone with the published one, at most once a week per
     * region and only on an unmetered connection ([MapDownloads.updateCheckDue]). First the
     * signed checksum (about a hundred bytes and its signature, verified as a download's
     * is): when it is the one recorded at install, the map is current and that is all.
     * Otherwise two small reads from GitHub, the first few kilobytes and the last four
     * bytes of the file, give the newer map's build date and size. A checksum that does
     * not verify, or no connection, leaves it for next time.
     */
    private suspend fun checkForUpdates() {
        val now = System.currentTimeMillis()
        for (r in _installed.value) {
            if (!MapDownloads.updateCheckDue(prefs.getLong(KEY_UPDATE_CHECKED + r.slug, 0L), now, metered())) continue
            val signed = publishedChecksumOrNull(r.slug) ?: continue
            val recorded = withContext(Dispatchers.IO) { store.recordedChecksum(r.slug) }
            if (MapDownloads.checksumCurrent(recorded, signed)) {
                rememberCurrent(r.slug, now)
                continue
            }
            val published = publishedOrNull(r.slug) ?: continue
            rememberPublished(published, now)
        }
        checkVectorUpdates(now)
        showKnownUpdates()
    }

    /**
     * The offline vector maps' half of [checkForUpdates]: the same weekly, unmetered check of
     * the signed checksum against the one recorded at install. A map whose checksum differs
     * is offered as an update ([vectorUpdates]); one that does not verify, or no connection,
     * leaves it for next time.
     */
    private suspend fun checkVectorUpdates(now: Long) {
        for (m in _vectorMaps.value) {
            if (!MapDownloads.updateCheckDue(prefs.getLong(KEY_VECTOR_CHECKED + m.slug, 0L), now, metered())) continue
            val signed = try {
                vectorStore.publishedChecksum(m.slug)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                continue
            }
            val recorded = withContext(Dispatchers.IO) { vectorStore.recordedChecksum(m.slug) }
            val offer = MapDownloads.vectorOffer(installed = true, recorded = recorded, published = signed)
            prefs.edit { putLong(KEY_VECTOR_CHECKED + m.slug, now).putBoolean(KEY_VECTOR_STALE + m.slug, offer == MapDownloads.VectorOffer.UPDATE) }
        }
    }

    /** [GraphStore.publishedChecksum], or null when it could not be read or did not verify. */
    private suspend fun publishedChecksumOrNull(slug: String): String? = try {
        store.publishedChecksum(slug)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /** The map on the phone is the published one: checked now, and nothing newer to offer. */
    private fun rememberCurrent(slug: String, now: Long) {
        prefs.edit().putLong(KEY_UPDATE_CHECKED + slug, now).remove(KEY_UPDATE_SEEN + slug).apply()
        showKnownUpdates()
    }

    /** [GraphStore.published], or null when the map could not be weighed (offline, GitHub not answering). */
    private suspend fun publishedOrNull(slug: String): PublishedGraph? = try {
        store.published(slug)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private fun rememberPublished(p: PublishedGraph, now: Long) {
        prefs.edit()
            .putLong(KEY_UPDATE_CHECKED + p.slug, now)
            .putString(KEY_UPDATE_SEEN + p.slug, "${p.builtAtEpochSec ?: ""}|${p.compressedBytes}|${p.unpackedBytes ?: ""}")
            .apply()
        showKnownUpdates()
    }

    /** The regions on the phone whose last-seen published map is newer than theirs. */
    private fun showKnownUpdates() {
        _vectorUpdates.value = _vectorMaps.value.filter { prefs.getBoolean(KEY_VECTOR_STALE + it.slug, false) }.map { it.slug }.toSet()
        _updates.value = _installed.value.mapNotNull { r ->
            val parts = prefs.getString(KEY_UPDATE_SEEN + r.slug, null)?.split('|') ?: return@mapNotNull null
            if (parts.size != 3) return@mapNotNull null
            val p = PublishedGraph(r.slug, parts[1].toLongOrNull() ?: return@mapNotNull null, parts[2].toLongOrNull(), parts[0].toLongOrNull())
            if (MapDownloads.isNewer(r.builtAtEpochSec, p.builtAtEpochSec) == true) r.slug to p else null
        }.toMap()
    }

    private fun regionName(slug: String): String = regions.firstOrNull { it.slug == slug }?.name ?: slug

    /** Switches navigation to an installed region. */
    fun selectRegion(slug: String) {
        // An explicit choice overrides a map that was waiting for the drive to end.
        pendingLoadJob?.cancel()
        if ((session.value?.slug == slug) && _graph.value is GraphState.Ready) return
        load(slug)
    }

    private fun load(slug: String) {
        loadJob?.cancel()
        closeSession()
        prefs.edit().putString(KEY_REGION, slug).apply()
        val name = regionName(slug)
        _graph.value = GraphState.Loading(slug, name)
        loadJob = viewModelScope.launch {
            try {
                val s = withContext(Dispatchers.IO) {
                    val graph = store.open(slug)
                    val rt = Runtime.getRuntime()
                    val headroom = rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())
                    // The rest of the app and each search's frontier need the remaining 40%.
                    if (Router.estimatedHeapBytes(graph) > headroom * HEAP_BUDGET_SHARE) {
                        throw IllegalStateException("This map is too large for this phone's memory")
                    }
                    // Builds the spatial index now rather than on the first tap or route request.
                    graph.nearestEdges((graph.minLat + graph.maxLat) / 2, (graph.minLon + graph.maxLon) / 2, 50.0, 1)
                    // One pseudonym per drive, shared by probes, reports and votes, so the
                    // relay sees one vehicle and never a phone.
                    val trip = TripPseudonym()
                    val traffic = TrafficClient(ctx, slug, trip)
                    traffic.focus = ::providerFocus
                    val closures = RoadClosures(graph)
                    val cameraPenalties = CameraPenalties(graph)
                    val router = Router(graph, traffic, restrictions = closures, penalties = cameraPenalties)
                    val probe = ProbeReporter(ctx, slug, trip)
                    val navigator = Navigator(ctx, graph, router, traffic, probe)
                    navigator.muted = _muted.value
                    navigator.cameraWarnings = _warnCameras.value
                    navigator.shareTraffic = _shareTraffic.value
                    Session(slug, graph, traffic, router, navigator, WorkZoneFeed(ctx, slug), closures, CameraFeed(ctx, slug), cameraPenalties)
                }
                session.value = s
                _graph.value = GraphState.Ready(slug, name, s.graph)
                // Tokens first, so the first poll (and the first drive) spends ones
                // fetched well before, not ones fetched the moment before.
                launch {
                    s.traffic.prefetchTokens()
                    if (locationActive) s.traffic.refreshLive()
                }
                launch { s.workZones.refresh() }
                launch { s.cameras.refresh() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _graph.value = GraphState.Failed(slug, name, e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun closeSession() {
        val s = session.value ?: return
        session.value = null
        s.navigator.release()
        s.traffic.stopLive()
        routeJob?.cancel()
        _options.value = null
    }

    fun downloadRegion(region: MapRegion) {
        if (downloadJob?.isActive == true) return
        val active = session.value
        if (active?.slug == region.slug && active.navigator.state.value !is NavState.Idle) {
            messageChannel.trySend("End the drive before updating the ${region.name} map")
            return
        }
        downloadJob = viewModelScope.launch {
            store.download(region).onSuccess {
                refreshInstalled()
                // A drive may have started while the file was downloading; swapping graphs would end it.
                val driving = session.value?.navigator?.state?.value.let { it != null && it !is NavState.Idle }
                if (driving) {
                    messageChannel.trySend("${region.name} map downloaded; it will be used after this drive")
                    pendingLoadJob?.cancel()
                    pendingLoadJob = viewModelScope.launch {
                        navState.first { it is NavState.Idle }
                        load(region.slug)
                    }
                } else {
                    load(region.slug)
                }
            }.onFailure { e ->
                messageChannel.trySend("${region.name}: ${e.message ?: "download failed"}")
            }
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
    }

    fun deleteRegion(slug: String) {
        val active = session.value
        if (active?.slug == slug && active.navigator.state.value !is NavState.Idle) {
            messageChannel.trySend("End the drive before deleting the ${regionName(slug)} map")
            return
        }
        if (active?.slug == slug) {
            loadJob?.cancel()
            closeSession()
        }
        viewModelScope.launch {
            // The state's offline vector map goes with its road map: one Delete frees both.
            val ok = withContext(Dispatchers.IO) { store.delete(slug) and vectorStore.delete(slug) }
            prefs.edit { remove(KEY_VECTOR_CHECKED + slug).remove(KEY_VECTOR_STALE + slug) }
            if (!ok) messageChannel.trySend("Could not delete the ${regionName(slug)} map")
            refreshInstalled()
            val current = _graph.value
            val currentSlug = when (current) {
                is GraphState.Ready -> current.slug
                is GraphState.Loading -> current.slug
                is GraphState.Failed -> current.slug
                GraphState.None -> null
            }
            if (currentSlug == slug || currentSlug == null) {
                val next = _installed.value.firstOrNull()
                if (next != null) load(next.slug) else {
                    prefs.edit().remove(KEY_REGION).apply()
                    _graph.value = GraphState.None
                }
            }
        }
    }

    // ── Location ────────────────────────────────────────────────────────

    private fun checkPermission(): Boolean =
        ContextCompat.checkSelfPermission(getApplication(), Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Called after the permission dialog closes. */
    fun onPermissionResult() {
        _hasPermission.value = checkPermission()
        if (locationActive) {
            locationActive = false
            setLocationActive(true)
        }
    }

    /** Location updates for the map while the screen is visible, and the minute loop's refreshes; see [DriveRefresh]. */
    @SuppressLint("MissingPermission") // checked just before
    fun setLocationActive(active: Boolean) {
        screenResumed.value = active
        if (active == locationActive) return
        if (!active) {
            locationActive = false
            positionClient.stop()
            return
        }
        locationActive = true
        _hasPermission.value = checkPermission()
        if (!_hasPermission.value) return
        try {
            positionClient.lastKnown { l -> if (l != null && _location.value == null) _location.value = l }
            positionClient.request(
                FixRequest(highAccuracy = true, intervalMs = LOCATION_INTERVAL_MS, minIntervalMs = LOCATION_INTERVAL_MS / 2)
            )
        } catch (e: SecurityException) {
            _hasPermission.value = false
        }
    }

    /**
     * Where HERE / TomTom incidents are worth fetching: the route ahead while driving, the
     * previewed route (or the line to the chosen place while it is still being planned), else
     * the current position.
     */
    private fun providerFocus(): List<LatLon>? {
        val nav = navState.value
        if (nav is NavState.Navigating) return routeAhead(nav.route.geometry, nav.progressM)
        val pos = currentPosition()?.let { LatLon(it.first, it.second) }
        _options.value?.let { o ->
            o.selectedRoute?.let { return it.geometry }
            return listOfNotNull(pos, LatLon(o.dest.lat, o.dest.lon))
        }
        return pos?.let { listOf(it) }
    }

    /** The part of [geometry] from [progressM] along it onward. */
    private fun routeAhead(geometry: List<LatLon>, progressM: Double): List<LatLon> {
        var along = 0.0
        for (i in 1 until geometry.size) {
            along += RoadGeo.haversineM(geometry[i - 1].lat, geometry[i - 1].lon, geometry[i].lat, geometry[i].lon)
            if (along >= progressM) return geometry.subList(i - 1, geometry.size)
        }
        return geometry.takeLast(1)
    }

    /** Best known position: the navigator's snapped one while driving, else the latest fix. */
    private fun currentPosition(): Triple<Double, Double, Float?>? {
        val nav = navState.value
        if (nav is NavState.Navigating) nav.position?.let { return Triple(it.lat, it.lon, nav.bearingDeg) }
        val l = _location.value ?: return null
        return Triple(l.latitude, l.longitude, if (l.hasBearing()) l.bearing else null)
    }

    // ── Search ──────────────────────────────────────────────────────────

    fun setQuery(q: String) {
        _search.value = _search.value.copy(query = q, error = null)
    }

    /** The road-name index of the loaded graph, built once per graph. */
    private var local: Pair<RoadGraph, LocalGeocoder>? = null

    private fun localGeocoder(graph: RoadGraph): LocalGeocoder {
        local?.let { (g, geocoder) -> if (g === graph) return geocoder }
        val name = (_graph.value as? GraphState.Ready)?.name ?: session.value?.slug ?: "this region"
        return LocalGeocoder(graph, name).also { local = graph to it }
    }

    /**
     * Runs the typed search on the phone, over the road names of the loaded
     * map, so nothing typed leaves it. Only without a map does it go online
     * at once; otherwise online is a separate tap ([searchOnline]). Only on
     * submit either way: Nominatim's usage policy forbids search-as-you-type.
     */
    fun submitSearch() {
        val q = _search.value.query.trim()
        if (q.isEmpty()) return
        val graph = session.value?.graph
        if (graph == null) {
            searchOnline()
            return
        }
        searchJob?.cancel()
        _search.value = _search.value.copy(loading = true, error = null, results = emptyList(), source = SearchSource.OFFLINE)
        searchJob = viewModelScope.launch {
            val here = _location.value
            val results = withContext(Dispatchers.Default) {
                localGeocoder(graph).search(q, here?.latitude, here?.longitude)
            }
            _search.value = _search.value.copy(
                loading = false,
                results = results,
                source = SearchSource.OFFLINE,
                error = if (results.isEmpty()) "No road named like that on the offline map. Search online to look further." else null,
            )
        }
    }

    /** Sends the typed search to OpenStreetMap, on the owner's say-so. */
    fun searchOnline() {
        val q = _search.value.query.trim()
        if (q.isEmpty()) return
        searchJob?.cancel()
        _search.value = _search.value.copy(loading = true, error = null, results = emptyList(), source = SearchSource.ONLINE)
        searchJob = viewModelScope.launch {
            try {
                val results = geocoder.search(q, session.value?.graph)
                _search.value = _search.value.copy(
                    loading = false,
                    results = results,
                    source = SearchSource.ONLINE,
                    error = if (results.isEmpty()) "No places found for \"$q\"" else null,
                )
            } catch (e: IOException) {
                _search.value = _search.value.copy(loading = false, error = e.message ?: "Search failed")
            }
        }
    }

    fun clearSearch() {
        searchJob?.cancel()
        _search.value = SearchState()
    }

    // ── Route preview ───────────────────────────────────────────────────

    fun chooseDestination(place: Place) {
        searchJob?.cancel()
        _search.value = SearchState(query = place.name)
        computeRoutes(place, RouteProfile.FASTEST)
    }

    /**
     * Long-press on the map: route there at once, and name the spot after the
     * nearest road on the offline map. The spot is the owner's destination, so
     * it is never sent anywhere to be named; without a map it stays a pin.
     */
    fun pickPoint(lat: Double, lon: Double) {
        val label = String.format(Locale.US, "%.5f, %.5f", lat, lon)
        val pin = Place("Dropped pin", label, lat, lon)
        _search.value = SearchState()
        computeRoutes(pin, RouteProfile.FASTEST)
        reverseJob?.cancel()
        val graph = session.value?.graph ?: return
        reverseJob = viewModelScope.launch {
            val road = withContext(Dispatchers.Default) {
                graph.nearestEdges(lat, lon, PIN_NAME_RADIUS_M, 8).firstNotNullOfOrNull { graph.edgeName(it.edge) }
            } ?: return@launch
            // Keep the pin's exact coordinates: the owner chose that spot, not the road.
            val named = Place("Dropped pin near $road", label, lat, lon)
            val cur = _options.value ?: return@launch
            if (cur.dest.lat == lat && cur.dest.lon == lon) _options.value = cur.copy(dest = named)
        }
    }

    fun closeOptions() {
        routeJob?.cancel()
        reverseJob?.cancel()
        _options.value = null
    }

    private fun computeRoutes(dest: Place, preferred: RouteProfile) {
        routeJob?.cancel()
        _options.value = RouteOptions(dest)
        val s = session.value
        if (s == null) {
            _options.value = RouteOptions(dest, loading = false, error = "No road map is loaded")
            return
        }
        // So the route options can say where spoken directions will be made before GO.
        s.navigator.prepareVoice()
        val g = s.graph
        if (dest.lat < g.minLat - OUTSIDE_MARGIN_DEG || dest.lat > g.maxLat + OUTSIDE_MARGIN_DEG ||
            dest.lon < g.minLon - OUTSIDE_MARGIN_DEG || dest.lon > g.maxLon + OUTSIDE_MARGIN_DEG
        ) {
            _options.value = RouteOptions(dest, loading = false, error = "This place is outside the ${regionName(s.slug)} map")
            return
        }
        routeJob = viewModelScope.launch {
            if (currentPosition() == null && _hasPermission.value) {
                withTimeoutOrNull(FIRST_FIX_WAIT_MS) { _location.filterNotNull().first() }
            }
            val from = currentPosition() ?: run {
                _options.value = RouteOptions(
                    dest,
                    loading = false,
                    error = if (_hasPermission.value) "Your location is not known yet; try again in a moment" else "Location permission is needed to plan a route",
                )
                return@launch
            }
            // Offline routing must not wait on a stalled connection; stale traffic is better than none.
            val liveRefresh = launch { s.traffic.refreshLive() }
            launch { s.traffic.refreshProviders(PROVIDER_PREVIEW_INTERVAL_MS) }
            launch { s.workZones.refreshIfStale() }
            launch { s.cameras.refreshIfStale() }
            withTimeoutOrNull(LIVE_TRAFFIC_WAIT_MS) { liveRefresh.join() }
            val now = System.currentTimeMillis() / 1000
            var routes = withContext(Dispatchers.Default) { s.router.alternatives(from.first, from.second, dest.lat, dest.lon, now) }
            if (routes.isEmpty()) {
                _options.value = RouteOptions(dest, loading = false, error = "No route found to this place")
                return@launch
            }
            publishRoutes(dest, routes, preferred)
            // Typical speeds for these roads may only now be fetched; the second pass prices them in.
            s.traffic.ensureTypical(routes.flatMap { r -> r.edges.map { g.segmentKey(it) } }.toSet())
            if (s.traffic.available.value) {
                val again = withContext(Dispatchers.Default) { s.router.alternatives(from.first, from.second, dest.lat, dest.lon, now) }
                if (again.isNotEmpty()) {
                    routes = again
                    val shown = _options.value
                    publishRoutes(dest, routes, shown?.selectedRoute?.profile ?: preferred)
                }
            }
        }
    }

    private fun publishRoutes(dest: Place, routes: List<Route>, preferred: RouteProfile) {
        val idx = routes.indexOfFirst { it.profile == preferred }.coerceAtLeast(0)
        val cur = _options.value
        // Keep a name the reverse lookup filled in meanwhile.
        val d = if (cur != null && cur.dest.lat == dest.lat && cur.dest.lon == dest.lon) cur.dest else dest
        val counts = session.value?.let { countCameras(it, routes) } ?: emptyList()
        _options.value = RouteOptions(d, loading = false, routes = routes, selected = idx, cameraCounts = counts)
    }

    /** Known readers each route passes, or an empty list while the region has no list to count against. */
    private fun countCameras(s: Session, routes: List<Route>): List<Int> =
        if (s.cameraPenalties.cameras.isEmpty()) emptyList() else routes.map { s.cameraPenalties.camerasAlong(it.edges).size }

    fun selectRoute(index: Int) {
        val cur = _options.value ?: return
        if (index in cur.routes.indices) _options.value = cur.copy(selected = index)
    }

    /**
     * Selects the route for [profile]. Alternatives that matched another profile's route were
     * merged away, so a missing one is computed now and joins the list unless it is a duplicate.
     */
    fun selectProfile(profile: RouteProfile) {
        val cur = _options.value ?: return
        val have = cur.routes.indexOfFirst { it.profile == profile }
        if (have >= 0) {
            _options.value = cur.copy(selected = have)
            return
        }
        val s = session.value ?: return
        routeJob?.cancel()
        _options.value = cur.copy(loading = true)
        routeJob = viewModelScope.launch {
            val from = currentPosition()
            val r = if (from == null) null else withContext(Dispatchers.Default) {
                s.router.route(from.first, from.second, cur.dest.lat, cur.dest.lon, profile, System.currentTimeMillis() / 1000)
            }
            val latest = _options.value ?: return@launch
            if (r == null) {
                _options.value = latest.copy(loading = false)
                messageChannel.trySend("No ${profileLabel(profile).lowercase(Locale.US)} route found")
                return@launch
            }
            val same = latest.routes.indexOfFirst { it.edges.contentEquals(r.edges) }
            if (same >= 0) {
                // Same roads as an existing option: show it under the requested profile so GO navigates with it.
                val list = latest.routes.toMutableList().also { it[same] = r }
                _options.value = latest.copy(loading = false, routes = list, selected = same, cameraCounts = countCameras(s, list))
            } else {
                val list = (latest.routes + r).sortedBy { it.durationSec }
                _options.value = latest.copy(loading = false, routes = list, selected = list.indexOf(r), cameraCounts = countCameras(s, list))
            }
        }
    }

    // ── Navigation ──────────────────────────────────────────────────────

    fun startNavigation() {
        val opts = _options.value ?: return
        val route = opts.selectedRoute ?: return
        val s = session.value ?: return
        _answered.value = emptySet()
        s.navigator.muted = _muted.value
        s.navigator.start(opts.dest.lat, opts.dest.lon, route.profile)
        routeJob?.cancel()
        _options.value = null
        _search.value = SearchState()
    }

    fun stopNavigation() {
        session.value?.navigator?.stop()
    }

    fun setMuted(m: Boolean) {
        _muted.value = m
        prefs.edit().putBoolean(KEY_MUTED, m).apply()
        session.value?.navigator?.muted = m
    }

    /** Turns routing around known plate readers on or off; routes on show are planned again. */
    fun setAvoidCameras(on: Boolean) {
        if (_avoidCameras.value == on) return
        _avoidCameras.value = on
        prefs.edit().putBoolean(KEY_AVOID_CAMERAS, on).apply()
        // The penalties read the flag at once (the list is unchanged, so nothing is re-matched).
        session.value?.let { it.cameraPenalties.update(it.cameraPenalties.cameras, on) }
        _options.value?.let { cur ->
            if (cur.routes.isNotEmpty() || cur.loading) computeRoutes(cur.dest, cur.selectedRoute?.profile ?: RouteProfile.FASTEST)
        }
    }

    fun setWarnCameras(on: Boolean) {
        _warnCameras.value = on
        prefs.edit().putBoolean(KEY_WARN_CAMERAS, on).apply()
        session.value?.navigator?.cameraWarnings = on
    }

    fun setShareTraffic(on: Boolean) {
        _shareTraffic.value = on
        prefs.edit().putBoolean(KEY_SHARE_TRAFFIC, on).apply()
        val s = session.value ?: return
        s.navigator.shareTraffic = on
        // Off, the HERE/TomTom incidents already on the map go at once; on, they come back with the next refresh.
        if (!on) viewModelScope.launch { s.traffic.refreshProviders(0) }
    }

    fun setFuelPrice(dollarsPerGal: Double) {
        if (dollarsPerGal.isNaN() || dollarsPerGal <= 0 || dollarsPerGal > 50) return
        _fuelPrice.value = dollarsPerGal
        prefs.edit().putFloat(KEY_FUEL_PRICE, dollarsPerGal.toFloat()).apply()
    }

    // ── Reports ─────────────────────────────────────────────────────────

    /** Reports an incident where the car is, tied to the road segment being driven when it is clear which one. */
    fun report(type: String) {
        val s = session.value ?: run { messageChannel.trySend("No road map is loaded"); return }
        val pos = currentPosition() ?: run { messageChannel.trySend("Your location is not known yet"); return }
        viewModelScope.launch {
            val seg = withContext(Dispatchers.Default) { segmentAt(s.graph, pos.first, pos.second, pos.third) }
            s.traffic.report(type, pos.first, pos.second, seg)
                .onSuccess { inc ->
                    val n = inc.confirmations
                    messageChannel.trySend(
                        if (n > 1) "${incidentLabel(type)} confirmed ($n reports)" else "${incidentLabel(type)} reported"
                    )
                }
                .onFailure { e -> messageChannel.trySend("Report not sent: ${e.message ?: "relay unreachable"}") }
        }
    }

    private fun segmentAt(g: RoadGraph, lat: Double, lon: Double, bearing: Float?): String? {
        val hits = g.nearestEdges(lat, lon, REPORT_SNAP_M, 8)
        if (hits.isEmpty()) return null
        val hit = if (bearing != null) {
            hits.firstOrNull { abs(RoadGeo.deltaDeg(it.bearingDeg, bearing.toDouble())) <= REPORT_HEADING_TOLERANCE_DEG }
        } else {
            // Without a heading only an unambiguous road will do: one way, or a single direction of it.
            hits.takeIf { h -> h.size == 1 }?.first()
        }
        return hit?.let { g.segmentKey(it.edge) }
    }

    /** Answers "Still there?" for an incident ahead. */
    fun vote(incident: Incident, still: Boolean) {
        _answered.value = _answered.value + incident.id
        val s = session.value ?: return
        viewModelScope.launch {
            s.traffic.vote(incident.id, still)
                .onSuccess { messageChannel.trySend("Thanks for confirming") }
                .onFailure { e -> messageChannel.trySend("Vote not sent: ${e.message ?: "relay unreachable"}") }
        }
    }

    fun dismissIncident(incident: Incident) {
        _answered.value = _answered.value + incident.id
    }

    // ── Traffic colouring ───────────────────────────────────────────────

    private fun freeFlowKph(g: RoadGraph, e: Int): Double {
        val max = g.edgeMaxspeedKph(e)
        return if (max > 0) max * 0.9 else CLASS_KPH[g.edgeRoadClass(e).coerceIn(0, CLASS_KPH.size - 1)]
    }

    private fun levelOf(s: Session, e: Int, nowSec: Long): TrafficLevel {
        val key = s.graph.segmentKey(e)
        val kph = s.traffic.liveKph(key) ?: s.traffic.typicalKph(key, nowSec) ?: return TrafficLevel.UNKNOWN
        val ratio = kph / freeFlowKph(s.graph, e)
        return when {
            ratio >= 0.8 -> TrafficLevel.FREE
            ratio >= 0.5 -> TrafficLevel.SLOW
            ratio >= 0.25 -> TrafficLevel.HEAVY
            else -> TrafficLevel.STOPPED
        }
    }

    /** Splits [route]'s geometry at edge boundaries and merges neighbouring edges of equal level. */
    private fun trafficRuns(s: Session, route: Route): List<TrafficRun> {
        val geo = route.geometry
        val edges = route.edges
        if (geo.size < 2 || edges.isEmpty()) return emptyList()
        val g = s.graph
        val start = IntArray(edges.size)
        // Each later edge begins at its from-node, which the router placed in the geometry exactly.
        for (i in 1 until edges.size) {
            val n = g.edgeFrom(edges[i])
            val nLat = g.nodeLat(n)
            val nLon = g.nodeLon(n)
            var j = start[i - 1] + 1
            var found = -1
            while (j < geo.size) {
                if (RoadGeo.haversineM(geo[j].lat, geo[j].lon, nLat, nLon) < 0.5) { found = j; break }
                j++
            }
            start[i] = if (found >= 0) found else start[i - 1]
        }
        val now = System.currentTimeMillis() / 1000
        val runs = ArrayList<TrafficRun>()
        var curLevel: TrafficLevel? = null
        var curPts = ArrayList<LatLon>()
        for (i in edges.indices) {
            val from = start[i]
            val to = if (i + 1 < edges.size) start[i + 1] else geo.size - 1
            if (to <= from) continue
            val level = levelOf(s, edges[i], now)
            if (level != curLevel) {
                if (curLevel != null && curPts.size >= 2) runs.add(TrafficRun(curPts, curLevel))
                curLevel = level
                curPts = ArrayList()
                curPts.add(geo[from])
            }
            for (k in from + 1..to) curPts.add(geo[k])
        }
        if (curLevel != null && curPts.size >= 2) runs.add(TrafficRun(curPts, curLevel))
        return runs
    }

    // ── Memory ──────────────────────────────────────────────────────────

    /**
     * Android says memory is short. Without a drive under way the routing arrays, the
     * spatial index and the road-name index go; each is built again on its next use
     * ([NavMemory]). The map drops its own decoded tiles ([NavScreen]).
     */
    private fun trimMemory(level: Int) {
        if (!NavMemory.plan(level, navigating = navState.value !is NavState.Idle).routing) return
        val s = session.value ?: return
        local = null
        // The router finishes a search under way before it lets go; never on the main thread.
        viewModelScope.launch(Dispatchers.Default) {
            s.router.releaseWorkArrays()
            s.graph.releaseIndex()
        }
    }

    override fun onCleared() {
        getApplication<Application>().unregisterComponentCallbacks(memoryCallbacks)
        setLocationActive(false)
        loadJob?.cancel()
        downloadJob?.cancel()
        vectorJob?.cancel()
        promptJob?.cancel()
        closeSession()
        super.onCleared()
    }
}

fun profileLabel(p: RouteProfile): String = when (p) {
    RouteProfile.FASTEST -> "Fastest"
    RouteProfile.NO_TOLLS -> "No tolls"
    RouteProfile.SHORTEST -> "Shortest"
    RouteProfile.ECO -> "Eco"
    RouteProfile.NO_HIGHWAYS -> "No highways"
}

fun incidentLabel(type: String): String = when (type) {
    Incident.POLICE -> "Police"
    Incident.CRASH -> "Crash"
    Incident.HAZARD -> "Hazard"
    Incident.CLOSURE -> "Closure"
    Incident.JAM -> "Traffic jam"
    Incident.LANE_CLOSURE -> "Lane closure"
    Incident.WORK_ZONE -> "Work zone"
    Incident.DETOUR -> "Detour"
    Incident.RESTRICTION -> "Road restriction"
    Incident.OTHER -> "Incident"
    else -> type.replaceFirstChar { it.titlecase(Locale.US) }
}
