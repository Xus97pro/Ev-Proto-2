package de.evnav.spring

import android.content.Intent
import android.os.Bundle
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.model.*
import androidx.car.app.validation.HostValidator
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

// ============================================================================
// 1. FAHRZEUG- & BASIS-KONFIGURATION (Dacia Spring)
// ============================================================================
data class VehicleConfig(
    val batteryCapacityKWh: Double = 24.0,     // Netto-Batteriekapazität
    val baseConsumptionKWh100: Double = 16.0,  // Basisverbrauch kWh/100 km
    val safetyBufferPercent: Double = 10.0,    // Fester Sicherheits-Puffer (%)
    val manualCorrectionFactor: Double = 1.0,  // Im Cockpit anpassbar (z. B. 0.85 bis 1.35)
    val maxPricePerKWh: Double = 0.50,         // Max. Kosten in EUR/kWh
    val maxDetourMinutes: Int = 5,             // Max. Umwegzeit
    val minFreePorts: Int = 4                  // Min. freie Ladepunkte
)

// ============================================================================
// 2. DATENMODELLE (Navigation, Telemetrie & Ladesäulen)
// ============================================================================
data class GeoPoint(
    val latitude: Double,
    val longitude: Double
)

data class ChargingStation(
    val id: String,
    val name: String,
    val location: GeoPoint,
    val powerKW: Double,
    val pricePerKWh: Double,
    val freePorts: Int,
    val totalPorts: Int,
    val detourMinutes: Int,
    val isOperational: Boolean = true
)

data class RouteState(
    val currentLocation: GeoPoint,
    val destination: GeoPoint,
    val remainingDistanceKm: Double,
    val currentSocPercent: Double,
    val activeChargingStop: ChargingStation? = null,
    val isOfflineMode: Boolean = false,
    val isSafetyStopPending: Boolean = false,
    val statusMessage: String = "Route aktiv"
)

// ============================================================================
// 3. REICHWEITEN- & VERBRAUCHSLOGIK
// ============================================================================
class RangeCalculator(private val config: VehicleConfig) {

    fun getEffectiveConsumptionKWh100(correctionFactor: Double = config.manualCorrectionFactor): Double {
        return config.baseConsumptionKWh100 * correctionFactor
    }

    /**
     * Berechnet die nutzbare Reichweite in km unter Berücksichtigung des 10%-Puffers.
     */
    fun calculateUsableRangeKm(
        socPercent: Double,
        correctionFactor: Double = config.manualCorrectionFactor
    ): Double {
        val usableSocPercent = (socPercent - config.safetyBufferPercent).coerceAtLeast(0.0)
        val usableEnergyKWh = config.batteryCapacityKWh * (usableSocPercent / 100.0)
        val consumptionPerKm = getEffectiveConsumptionKWh100(correctionFactor) / 100.0
        return usableEnergyKWh / consumptionPerKm
    }

    fun needsChargingStop(
        socPercent: Double,
        remainingDistanceKm: Double,
        correctionFactor: Double = config.manualCorrectionFactor
    ): Boolean {
        return calculateUsableRangeKm(socPercent, correctionFactor) <= remainingDistanceKm
    }
}

// ============================================================================
// 4. LADEFILTER & API-SCHNITTSTELLE (HERE / Google Maps kompatibel)
// ============================================================================
interface ChargingApiService {
    suspend fun searchStationsAlongRoute(
        location: GeoPoint,
        maxDetourMinutes: Int
    ): List<ChargingStation>
}

class StationFilterEngine(private val config: VehicleConfig) {

    /**
     * Wendet alle harten Filter (Preis, Umweg, freie Plätze, Status) an
     * und sortiert nach geringstem Umweg + günstigstem Preis.
     */
    fun filterAndRank(stations: List<ChargingStation>): List<ChargingStation> {
        return stations
            .filter { station ->
                station.isOperational &&
                station.pricePerKWh <= config.maxPricePerKWh &&
                station.detourMinutes <= config.maxDetourMinutes &&
                station.freePorts >= config.minFreePorts
            }
            .sortedWith(
                compareBy<ChargingStation> { it.detourMinutes }
                    .thenBy { it.pricePerKWh }
                    .thenByDescending { it.freePorts }
            )
    }
}

// ============================================================================
// 5. VOICE-HANDLING (Sprachbefehle Deutsch)
// ============================================================================
enum class VoiceIntent {
    CONFIRM_STOP,
    SHIFT_STOP,
    INCREASE_CORRECTION,
    DECREASE_CORRECTION,
    UNKNOWN
}

class VoiceCommandParser {
    fun parse(spokenText: String): VoiceIntent {
        val normalized = spokenText.lowercase(Locale.GERMAN)
        return when {
            normalized.contains("weiter") || normalized.contains("bestätigen") || normalized.contains("ja") ->
                VoiceIntent.CONFIRM_STOP
            normalized.contains("verschieben") || normalized.contains("andere") || normalized.contains("wechseln") ->
                VoiceIntent.SHIFT_STOP
            normalized.contains("verbrauch höher") ->
                VoiceIntent.INCREASE_CORRECTION
            normalized.contains("verbrauch niedriger") ->
                VoiceIntent.DECREASE_CORRECTION
            else -> VoiceIntent.UNKNOWN
        }
    }
}

// ============================================================================
// 6. ZENTRALER NAVIGATIONS- & LADEMANAGER (State-Orchestrator)
// ============================================================================
class NavigationManager(
    private var config: VehicleConfig = VehicleConfig(),
    private val chargingApi: ChargingApiService,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) {
    private val rangeCalculator = RangeCalculator(config)
    private val filterEngine = StationFilterEngine(config)
    private val voiceParser = VoiceCommandParser()

    private val _routeState = MutableStateFlow(
        RouteState(
            currentLocation = GeoPoint(51.3671, 7.4633), // Startpunkt-Platzhalter
            destination = GeoPoint(51.5136, 7.4653),
            remainingDistanceKm = 110.0,
            currentSocPercent = 85.0
        )
    )
    val routeState: StateFlow<RouteState> = _routeState.asStateFlow()

    val correctionFactor: Double
        get() = config.manualCorrectionFactor

    fun getUsableRangeKm(): Double {
        val state = _routeState.value
        return rangeCalculator.calculateUsableRangeKm(
            socPercent = state.currentSocPercent,
            correctionFactor = config.manualCorrectionFactor
        )
    }

    /**
     * Manuelle Anpassung des Verbrauchsfaktors direkt im Cockpit.
     */
    fun updateCorrectionFactor(newFactor: Double) {
        val clamped = newFactor.coerceIn(0.7, 1.5)
        config = config.copy(manualCorrectionFactor = clamped)
        recalculateIfNeeded()
    }

    /**
     * Laufendes Telemetrie-Update (GPS, SoC, Restdistanz, Netzwerkstatus).
     */
    fun updateTelemetry(
        location: GeoPoint,
        socPercent: Double,
        remainingDistanceKm: Double,
        isOffline: Boolean
    ) {
        _routeState.value = _routeState.value.copy(
            currentLocation = location,
            currentSocPercent = socPercent,
            remainingDistanceKm = remainingDistanceKm,
            isOfflineMode = isOffline
        )
        recalculateIfNeeded()
    }

    /**
     * Sofortige Auslösung bei besetzter oder defekter Ladesäule.
     */
    fun onChargerUnavailable(stationId: String) {
        if (_routeState.value.activeChargingStop?.id == stationId) {
            triggerDynamicStopSearch(excludeStationId = stationId)
        }
    }

    fun handleVoiceCommand(spokenText: String) {
        when (voiceParser.parse(spokenText)) {
            VoiceIntent.CONFIRM_STOP -> {
                _routeState.value = _routeState.value.copy(
                    isSafetyStopPending = false,
                    statusMessage = "Ladestopp bestätigt"
                )
            }
            VoiceIntent.SHIFT_STOP -> {
                val currentId = _routeState.value.activeChargingStop?.id
                triggerDynamicStopSearch(excludeStationId = currentId)
            }
            VoiceIntent.INCREASE_CORRECTION -> updateCorrectionFactor(config.manualCorrectionFactor + 0.05)
            VoiceIntent.DECREASE_CORRECTION -> updateCorrectionFactor(config.manualCorrectionFactor - 0.05)
            VoiceIntent.UNKNOWN -> Unit
        }
    }

    private fun recalculateIfNeeded() {
        val state = _routeState.value
        val needsStop = rangeCalculator.needsChargingStop(
            socPercent = state.currentSocPercent,
            remainingDistanceKm = state.remainingDistanceKm,
            correctionFactor = config.manualCorrectionFactor
        )

        if (needsStop && state.activeChargingStop == null) {
            _routeState.value = state.copy(
                isSafetyStopPending = true,
                statusMessage = "Ladestopp erforderlich (10 % Puffer)"
            )
            triggerDynamicStopSearch()
        }
    }

    private fun triggerDynamicStopSearch(excludeStationId: String? = null) {
        val state = _routeState.value

        // Offline-Fallback: Keine API-Abfrage, 10%-Puffer bleibt zwingend aktiv
        if (state.isOfflineMode) {
            _routeState.value = state.copy(
                statusMessage = "Offline-Modus: Lokale Karte aktiv, Puffer ${config.safetyBufferPercent.toInt()} %"
            )
            return
        }

        scope.launch {
            try {
                val rawStations = chargingApi.searchStationsAlongRoute(
                    location = state.currentLocation,
                    maxDetourMinutes = config.maxDetourMinutes
                )
                val filtered = filterEngine.filterAndRank(rawStations)
                    .filter { it.id != excludeStationId }

                val bestStop = filtered.firstOrNull()
                _routeState.value = _routeState.value.copy(
                    activeChargingStop = bestStop,
                    isSafetyStopPending = bestStop != null,
                    statusMessage = if (bestStop != null) {
                        "Vorschlag: ${bestStop.name} (${bestStop.pricePerKWh} €/kWh, ${bestStop.freePorts} frei)"
                    } else {
                        "Keine passende Säule im ${config.maxDetourMinutes}-Min-Umkreis gefunden"
                    }
                )
            } catch (e: Exception) {
                _routeState.value = _routeState.value.copy(
                    isOfflineMode = true,
                    statusMessage = "API-Fehler – Fallback auf Offline-Karte"
                )
            }
        }
    }

    fun clear() {
        scope.cancel()
    }
}

// ============================================================================
// 7. ANDROID AUTO / ANDROID FOR CARS UI-LAYER
// ============================================================================
class EVNavCarAppService : CarAppService() {
    override fun createHostValidator(): HostValidator = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR

    override fun onCreateSession(): Session = EVNavSession()
}

class EVNavSession : Session() {
    // Platzhalter-Implementierung bis zur Anbindung von HERE/Google SDK
    private val dummyApi = object : ChargingApiService {
        override suspend fun searchStationsAlongRoute(
            location: GeoPoint,
            maxDetourMinutes: Int
        ): List<ChargingStation> = emptyList()
    }

    private val navManager = NavigationManager(chargingApi = dummyApi)

    override fun onCreateScreen(intent: Intent): Screen {
        return EVNavigationScreen(carContext, navManager)
    }
}

class EVNavigationScreen(
    carContext: CarContext,
    private val navManager: NavigationManager
) : Screen(carContext), DefaultLifecycleObserver {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    init {
        lifecycle.addObserver(this)
        uiScope.launch {
            navManager.routeState.collect {
                invalidate() // UI bei jeder Zustandsänderung neu zeichnen
            }
        }
    }

    override fun onGetTemplate(): Template {
        val state = navManager.routeState.value
        val paneBuilder = Pane.Builder()

        paneBuilder.addRow(
            Row.Builder()
                .setTitle("Akku: ${String.format(Locale.GERMAN, "%.1f", state.currentSocPercent)} % | Rest: ${state.remainingDistanceKm.toInt()} km")
                .addText(state.statusMessage)
                .build()
        )

        state.activeChargingStop?.let { stop ->
            paneBuilder.addRow(
                Row.Builder()
                    .setTitle(stop.name)
                    .addText("${stop.detourMinutes} Min Umweg · ${stop.pricePerKWh} €/kWh · ${stop.freePorts} frei")
                    .build()
            )
            paneBuilder.addAction(
                Action.Builder()
                    .setTitle("Anderer Stopp")
                    .setOnClickListener { navManager.handleVoiceCommand("verschieben") }
                    .build()
            )
        }

        if (state.isOfflineMode) {
            paneBuilder.addRow(
                Row.Builder()
                    .setTitle("Offline-Karte aktiv")
                    .addText("10 % Sicherheits-Puffer bleibt geschützt")
                    .build()
            )
        }

        return PaneTemplate.Builder(paneBuilder.build())
            .setTitle("Dacia Spring Lade-Navi")
            .setHeaderAction(Action.APP_ICON)
            .build()
    }

    override fun onDestroy(owner: LifecycleOwner) {
        uiScope.cancel()
        navManager.clear()
    }
}
