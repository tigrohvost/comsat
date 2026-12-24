package com.comsat.audio.viewmodel

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.IBinder
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.comsat.audio.captions.CaptionController
import com.comsat.audio.captions.CaptionModels
import com.comsat.audio.data.model.Airport
import com.comsat.audio.data.model.AtisData
import com.comsat.audio.data.model.SavedMix
import com.comsat.audio.data.repository.AppSettings
import com.comsat.audio.data.repository.restoredStation
import com.comsat.audio.data.model.SomaStation
import com.comsat.audio.data.model.StreamState
import com.comsat.audio.data.model.StreamStatus
import com.comsat.audio.data.repository.AirportCatalog
import com.comsat.audio.data.repository.LiveAtcRepository
import com.comsat.audio.data.repository.MetarRepository
import com.comsat.audio.data.repository.SettingsRepository
import com.comsat.audio.data.repository.SomaFmRepository
import com.comsat.audio.service.AudioService
import com.comsat.audio.widget.PlaybackSnapshotRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@HiltViewModel
class MainViewModel @Inject constructor(
    private val airportCatalog: AirportCatalog,
    application: Application,
    captionModels: CaptionModels,
    private val liveAtcRepo: LiveAtcRepository,
    private val somaRepo: SomaFmRepository,
    private val settingsRepo: SettingsRepository,
    private val metarRepo: MetarRepository,
    private val playbackSnapshotRepository: PlaybackSnapshotRepository
) : AndroidViewModel(application) {

    private val serviceFlow = MutableStateFlow<AudioService?>(null)
    private var audioService: AudioService?
        get() = serviceFlow.value
        set(value) { serviceFlow.value = value }
    val settings = settingsRepo.settings.stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())
    private val captionController = CaptionController(
        scope = viewModelScope,
        enabled = settings.map { it.captionsEnabled },
        source = serviceFlow.flatMapLatest { it?.captionStream ?: flowOf(null) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, null),
        prepare = captionModels::prepare
    )
    val captions = captionController.state

    fun setCaptionsVisible(visible: Boolean) = captionController.setVisible(visible)
    fun retryCaptions() = captionController.retry()
    fun setCaptionsEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setCaptionsEnabled(enabled) }
    }

    val sleepRemaining = serviceFlow.flatMapLatest { it?.sleepRemaining ?: flowOf(null) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    private var serviceBound = false
    private val collectJobs = mutableListOf<Job>()

    // Play requests issued before the service connection completes
    private var pendingAtc: Pair<String, String>? = null
    private var pendingSomaStation: SomaStation? = null

    // ─── Service binding ──────────────────────────────────────────────────────

    val somaState: StateFlow<StreamState> get() = _somaState

    private val _atcState = MutableStateFlow(StreamState())
    private val _somaState = MutableStateFlow(StreamState())
    private val atcTuning = MutableStateFlow(false)
    val atcState: StateFlow<StreamState> = combine(_atcState, atcTuning) { state, tuning ->
        if (tuning) StreamState(StreamStatus.LOADING) else state
    }.stateIn(viewModelScope, SharingStarted.Eagerly, StreamState())

    private val _somaNowPlaying = MutableStateFlow<String?>(null)
    val somaNowPlaying: StateFlow<String?> = _somaNowPlaying

    // Stop collecting upstream FFT when the visible panel has no subscribers.
    val atcSpectrum = serviceFlow.flatMapLatest { it?.atcSpectrum ?: flowOf(FloatArray(0)) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), FloatArray(0))
    val somaSpectrum = serviceFlow.flatMapLatest { it?.somaSpectrum ?: flowOf(FloatArray(0)) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), FloatArray(0))

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val svc = (binder as AudioService.AudioBinder).getService()
            audioService = svc

            collectJobs.forEach { it.cancel() }
            collectJobs.clear()
            collectJobs += viewModelScope.launch { svc.atcState.collect { _atcState.value = it } }
            collectJobs += viewModelScope.launch { svc.somaState.collect { _somaState.value = it } }
            collectJobs += viewModelScope.launch { svc.somaNowPlaying.collect { _somaNowPlaying.value = it } }
            collectJobs += viewModelScope.launch {
                svc.stopGeneration.drop(1).collect {
                    ++atcSelectionGeneration
                    selectJob?.cancel()
                    pendingAtc = null
                    pendingSomaStation = null
                    setAtcTuning(false)
                    playbackSnapshotRepository.setSomaPreparing(false)
                }
            }

            svc.setAtcVolume(_atcVolume.value)
            svc.setSomaVolume(_somaVolume.value)

            pendingAtc?.let { (url, label) -> svc.playAtc(url, label) }
            pendingAtc = null
            playbackSnapshotRepository.setAtcPreparing(atcTuning.value)
            pendingSomaStation?.let { startSoma(svc, it) }
            pendingSomaStation = null
            playbackSnapshotRepository.setSomaPreparing(false)
        }

        override fun onServiceDisconnected(name: ComponentName) {
            audioService = null
            collectJobs.forEach { it.cancel() }
            collectJobs.clear()
        }
    }

    // ─── Airport state ────────────────────────────────────────────────────────

    // Starts as the bundled catalog (map + list render immediately); the status
    // probe swaps in copies with activeFeed set.
    private val _airports = MutableStateFlow(airportCatalog.airports)
    val airports: StateFlow<List<Airport>> = _airports

    private val _airportsLoading = MutableStateFlow(false)
    val airportsLoading: StateFlow<Boolean> = _airportsLoading

    private val _selectedAirport = MutableStateFlow<Airport?>(null)
    val selectedAirport: StateFlow<Airport?> = _selectedAirport

    // ─── ATIS / METAR state ───────────────────────────────────────────────────

    private val _atisData = MutableStateFlow<AtisData?>(null)
    val atisData: StateFlow<AtisData?> = _atisData
    private val _atisLastSuccess = MutableStateFlow<Long?>(null)
    val atisLastSuccess: StateFlow<Long?> = _atisLastSuccess
    private val _atisRequestFailed = MutableStateFlow(false)
    val atisRequestFailed: StateFlow<Boolean> = _atisRequestFailed

    // ─── Network status (footer telemetry) ────────────────────────────────────

    private val _networkOnline = MutableStateFlow(true)
    val networkOnline: StateFlow<Boolean> = _networkOnline

    private val connectivityManager: ConnectivityManager =
        application.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = updateNetworkStatus()

        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities
        ) {
            _networkOnline.value = networkCapabilities.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_VALIDATED
            )
            if (_networkOnline.value) viewModelScope.launch {
                if (_stationsError.value != null) loadStations()
            }
        }

        override fun onLost(network: Network) = updateNetworkStatus()
    }

    // ─── Station state ────────────────────────────────────────────────────────

    private val _stations = MutableStateFlow(somaRepo.customStations)
    val stations: StateFlow<List<SomaStation>> = _stations

    private val _stationsLoading = MutableStateFlow(false)
    val stationsLoading: StateFlow<Boolean> = _stationsLoading

    private val _stationsError = MutableStateFlow<String?>(null)
    val stationsError: StateFlow<String?> = _stationsError

    private val _selectedStation = MutableStateFlow<SomaStation?>(null)
    val selectedStation: StateFlow<SomaStation?> = _selectedStation

    // ─── Volume state ─────────────────────────────────────────────────────────

    private val _atcVolume = MutableStateFlow(0.8f)
    val atcVolume: StateFlow<Float> = _atcVolume

    private val _somaVolume = MutableStateFlow(0.5f)
    val somaVolume: StateFlow<Float> = _somaVolume

    // ─── Init ─────────────────────────────────────────────────────────────────

    private var restoredSettings: AppSettings? = null
    private var persistVolumesJob: Job? = null
    private var stationsJob: Job? = null

    init {
        bindService()
        restoreSettings()
        applyCachedAirportStatus()
        loadStations()
        observeAtis()
        registerNetworkCallback()
    }

    private fun restoreSettings() {
        viewModelScope.launch {
            val s = settingsRepo.settings.first()
            _atcVolume.value = s.atcVolume
            _somaVolume.value = s.somaVolume
            // Service may connect later; onServiceConnected re-applies current values
            audioService?.setAtcVolume(s.atcVolume)
            audioService?.setSomaVolume(s.somaVolume)
            s.airportIcao?.let { icao ->
                if (_selectedAirport.value == null) {
                    _selectedAirport.value = _airports.value.find { it.icao == icao }
                }
            }
            restoredSettings = s
            applyRestoredStation()
        }
    }

    private fun applyRestoredStation() {
        val current = _selectedStation.value
        val restored = current?.let { selection -> _stations.value.find { it.id == selection.id } }
            ?: current ?: restoredSettings?.let { restoredStation(it, _stations.value) }
        if (restored != null) {
            _selectedStation.value = restored
            if (_stations.value.none { it.id == restored.id }) _stations.value += restored
            viewModelScope.launch { settingsRepo.setStation(restored) }
        }
    }

    private fun bindService() {
        val ctx = getApplication<Application>()
        serviceBound = ctx.bindService(
            Intent(ctx, AudioService::class.java), serviceConnection, Context.BIND_AUTO_CREATE
        )
    }

    // ─── Actions ──────────────────────────────────────────────────────────────

    // Launch never sweeps the whole catalog: that is 36+ stream connections
    // to LiveATC every time the app opens, the pattern that gets an IP
    // rate-limited. Show what the cache still knows and probe only the
    // airport that is actually about to play.
    private fun applyCachedAirportStatus() {
        viewModelScope.launch {
            runCatching { liveAtcRepo.getAirportsFromCache() }
                .getOrNull()?.let { _airports.value = it }
        }
    }

    private var airportsJob: Job? = null

    // Full sweep. force = false only probes airports whose cached status has
    // expired; the refresh button passes force = true.
    fun loadAirports(force: Boolean = false) {
        if (airportsJob?.isActive == true) return
        airportsJob = viewModelScope.launch {
            _airportsLoading.value = true
            try {
                updateAirports(liveAtcRepo.getAirportsWithStatus(force))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The catalog itself is bundled; only online probes are lost.
            } finally {
                _airportsLoading.value = false
            }
        }
    }

    // Called when the airport list opens: cheap if the cache is fresh.
    fun ensureAirportsProbed() {
        if (_airports.value.all { it.probed }) return
        loadAirports(force = false)
    }

    private fun updateAirports(probed: List<Airport>) {
        _airports.value = probed
        // Keep the selection in step so its label/feed reflect the probe,
        // without touching whatever is already playing.
        _selectedAirport.value?.let { sel ->
            probed.find { it.icao == sel.icao }?.let { _selectedAirport.value = it }
        }
    }

    private fun updateAirport(probed: Airport) {
        _airports.value = _airports.value.map { if (it.icao == probed.icao) probed else it }
        if (_selectedAirport.value?.icao == probed.icao) _selectedAirport.value = probed
    }

    fun loadStations() {
        if (stationsJob?.isActive == true) return
        stationsJob = viewModelScope.launch {
            _stationsLoading.value = true
            _stationsError.value = null
            try {
                _stations.value = somaRepo.getStations()
                applyRestoredStation()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Rain's own stations don't depend on the SomaFM API — keep
                // them selectable even when the directory is down.
                // Keep the last directory during a temporary outage.
                if (_stations.value.isEmpty()) _stations.value = somaRepo.customStations
                applyRestoredStation()
                _stationsError.value = friendlyLoadError(e)
            } finally {
                _stationsLoading.value = false
            }
        }
    }

    // METAR updates roughly twice an hour; refetch on airport change, then poll.
    // Failed fetches keep the last value — collectLatest resets it per airport.
    private fun observeAtis() {
        viewModelScope.launch {
            _selectedAirport.map { it?.icao }.distinctUntilChanged().collectLatest { icao ->
                _atisData.value = null
                _atisLastSuccess.value = null
                _atisRequestFailed.value = false
                if (icao == null) return@collectLatest
                while (true) {
                    val data = metarRepo.fetchMetar(icao)
                    _atisRequestFailed.value = data == null
                    if (data != null) {
                        _atisData.value = data
                        _atisLastSuccess.value = System.currentTimeMillis()
                    }
                    delay(10 * 60 * 1000L)
                }
            }
        }
    }

    private fun registerNetworkCallback() {
        updateNetworkStatus()
        connectivityManager.registerDefaultNetworkCallback(networkCallback)
    }

    private fun updateNetworkStatus() {
        val active = connectivityManager.activeNetwork
        val capabilities = active?.let(connectivityManager::getNetworkCapabilities)
        _networkOnline.value = capabilities?.hasCapability(
            NetworkCapabilities.NET_CAPABILITY_VALIDATED
        ) == true
    }

    // Raw exception messages are user-hostile; collapse into short HUD-style statuses
    private fun friendlyLoadError(t: Throwable): String = when (t) {
        is java.net.UnknownHostException,
        is java.net.ConnectException,
        is java.net.SocketTimeoutException -> "NO SIGNAL · CHECK CONNECTION"
        is java.io.IOException -> "NETWORK FAULT"
        else -> "STATION LIST UNAVAILABLE"
    }

    private var selectJob: Job? = null
    private var atcSelectionGeneration = 0L

    fun selectAirport(airport: Airport) {
        _selectedAirport.value = airport
        viewModelScope.launch { settingsRepo.setAirport(airport.icao) }
        selectJob?.cancel()
        pendingAtc = null
        audioService?.stopAtc(keepForRetune = true)
        val generation = ++atcSelectionGeneration
        setAtcTuning(true)
        selectJob = viewModelScope.launch {
            try {
                val resolved = try {
                    liveAtcRepo.probeAirport(airport)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    airport
                }
                currentCoroutineContext().ensureActive()
                if (generation != atcSelectionGeneration) return@launch
                updateAirport(resolved)
                playAtc(resolved)
            } finally {
                if (generation == atcSelectionGeneration) setAtcTuning(false)
            }
        }
    }

    private fun setAtcTuning(tuning: Boolean) {
        atcTuning.value = tuning
        playbackSnapshotRepository.setAtcPreparing(tuning || pendingAtc != null)
    }

    private fun playAtc(airport: Airport) {
        val ctx = getApplication<Application>()
        ctx.startService(Intent(ctx, AudioService::class.java))
        val label = "${airport.icao} ${airport.name}"
        val svc = audioService
        if (svc != null) svc.playAtc(airport.streamUrl, label)
        else {
            pendingAtc = airport.streamUrl to label
            _atcState.value = StreamState(StreamStatus.LOADING)
        }
    }

    fun toggleAtcPlayback() {
        if (atcTuning.value || pendingAtc != null || _atcState.value.canPause) {
            ++atcSelectionGeneration
            selectJob?.cancel()
            pendingAtc = null
            setAtcTuning(false)
            audioService?.stopAtc()
            _atcState.value = StreamState()
        } else _selectedAirport.value?.let { selectAirport(it) }
    }

    fun selectStation(station: SomaStation) {
        restoredSettings = null
        _selectedStation.value = station
        viewModelScope.launch { settingsRepo.setStation(station) }
        val ctx = getApplication<Application>()
        ctx.startService(Intent(ctx, AudioService::class.java))
        val svc = audioService
        if (svc != null) startSoma(svc, station)
        else {
            pendingSomaStation = station
            playbackSnapshotRepository.setSomaPreparing(true)
            _somaState.value = StreamState(StreamStatus.LOADING)
        }
    }

    private fun startSoma(svc: AudioService, station: SomaStation) {
        val apiBase = station.nextTrackApiBase
        // Direct stations carry a plain stream URL; chained ones (Rain Radio)
        // resolve tracks through their /next-track API inside the service.
        if (apiBase != null) svc.playSomaChained(apiBase, station.title)
        else svc.playSoma(station.streamUrl, station.title)
    }

    fun toggleSomaPlayback() {
        if (pendingSomaStation != null || _somaState.value.canPause) {
            pendingSomaStation = null
            playbackSnapshotRepository.setSomaPreparing(false)
            audioService?.stopSoma()
            _somaState.value = StreamState()
        } else _selectedStation.value?.let { selectStation(it) }
    }

    fun setAtcVolume(v: Float) {
        _atcVolume.value = v
        audioService?.setAtcVolume(v)
        persistVolumesDebounced()
    }

    fun setSomaVolume(v: Float) {
        _somaVolume.value = v
        audioService?.setSomaVolume(v)
        persistVolumesDebounced()
    }

    // Slider drags fire per-pixel; coalesce DataStore writes
    private fun persistVolumesDebounced() {
        persistVolumesJob?.cancel()
        persistVolumesJob = viewModelScope.launch {
            delay(300)
            settingsRepo.setVolumes(_atcVolume.value, _somaVolume.value)
        }
    }

    fun toggleFavoriteAirport(icao: String) {
        viewModelScope.launch { settingsRepo.toggleFavorite(icao, airport = true) }
    }

    fun toggleFavoriteStation(id: String) {
        viewModelScope.launch { settingsRepo.toggleFavorite(id, airport = false) }
    }

    fun saveMix(name: String) {
        if (name.isBlank() || (_selectedAirport.value == null && _selectedStation.value == null)) return
        val mix = SavedMix(name = name.trim().take(80), airportIcao = _selectedAirport.value?.icao,
            station = _selectedStation.value, atcVolume = _atcVolume.value, somaVolume = _somaVolume.value)
        viewModelScope.launch { settingsRepo.saveMix(mix) }
    }

    fun deleteMix(id: String) { viewModelScope.launch { settingsRepo.deleteMix(id) } }

    fun playMix(mix: SavedMix) {
        restoredSettings = null
        setAtcVolume(mix.atcVolume)
        setSomaVolume(mix.somaVolume)
        if (mix.station == null) {
            pendingSomaStation = null
            _selectedStation.value = null
            playbackSnapshotRepository.setSomaPreparing(false)
            audioService?.stopSoma(keepForRetune = mix.airportIcao != null)
            viewModelScope.launch { settingsRepo.clearStation() }
        }
        if (mix.airportIcao == null) {
            ++atcSelectionGeneration
            selectJob?.cancel()
            pendingAtc = null
            setAtcTuning(false)
            _selectedAirport.value = null
            audioService?.stopAtc(keepForRetune = mix.station != null)
            viewModelScope.launch { settingsRepo.clearAirport() }
        }
        mix.station?.let { snapshot ->
            selectStation(_stations.value.find { it.id == snapshot.id } ?: snapshot)
        }
        mix.airportIcao?.let { icao -> _airports.value.find { it.icao == icao }?.let(::selectAirport) }
    }

    fun setSleepTimer(minutes: Int) {
        if (minutes in 1..1440) audioService?.setSleepTimer(minutes * 60_000L)
    }
    fun cancelSleepTimer() { audioService?.cancelSleepTimer() }
    fun retryAtc() { audioService?.retryNow(true) }
    fun retrySoma() { audioService?.retryNow(false) }
    fun setAtcDucking(enabled: Boolean) { viewModelScope.launch { settingsRepo.setAtcDucking(enabled) } }
    fun setDuckingDepth(depth: Float) { viewModelScope.launch { settingsRepo.setDuckingDepth(depth) } }
    fun setMapMotion(enabled: Boolean) { viewModelScope.launch { settingsRepo.setMapMotion(enabled) } }

    override fun onCleared() {
        playbackSnapshotRepository.setAtcPreparing(false)
        playbackSnapshotRepository.setSomaPreparing(false)
        connectivityManager.unregisterNetworkCallback(networkCallback)
        if (serviceBound) {
            getApplication<Application>().unbindService(serviceConnection)
            serviceBound = false
        }
        super.onCleared()
    }
}
