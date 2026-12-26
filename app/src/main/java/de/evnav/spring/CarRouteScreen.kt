package de.evnav.spring

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Pane
import androidx.car.app.model.PaneTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class CarRouteScreen(
    carContext: CarContext,
    private val routeStore: SavedRouteStore,
    private val vehicleProfileStore: VehicleProfileStore
) : Screen(carContext), DefaultLifecycleObserver {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var route: SavedRoute? = null
    private var plan: ChargingPlan? = null
    private var message: String? = null

    init {
        lifecycle.addObserver(this)
        uiScope.launch {
            val savedRoute = routeStore.loadLatest()
            route = savedRoute
            if (savedRoute == null) {
                message = "Keine gespeicherte Route. In der App eine Route speichern."
            } else {
                try {
                    val profile = savedRoute.vehicleProfileId?.let { id ->
                        vehicleProfileStore.load().firstOrNull { it.id == id }
                    }
                    val config = profile?.toConfig(savedRoute.correctionFactor)
                        ?: VehicleConfig(manualCorrectionFactor = savedRoute.correctionFactor)
                    val planner = ChargingPlanner(config)
                    plan = planner.findChargingPlan(
                        savedRoute.start,
                        savedRoute.destination,
                        savedRoute.socPercent,
                        savedRoute.correctionFactor,
                        savedRoute.includeDestinationStop
                    )
                    if (plan == null) message = "Keine Ladeplanung gefunden"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message = e.message ?: "Route konnte nicht geladen werden"
                }
            }
            invalidate()
        }
    }

    override fun onGetTemplate(): Template {
        val paneBuilder = Pane.Builder()
        val currentRoute = route
        val currentPlan = plan
        when {
            currentRoute == null && message != null -> {
                paneBuilder.addRow(
                    Row.Builder()
                        .setTitle("Gespeicherte Route")
                        .addText(message.orEmpty())
                        .build()
                )
            }
            currentRoute == null -> {
                paneBuilder.addRow(
                    Row.Builder()
                        .setTitle("Gespeicherte Route")
                        .addText("Route wird geladen …")
                        .build()
                )
            }
            currentPlan == null && message != null -> {
                paneBuilder.addRow(
                    Row.Builder()
                        .setTitle(currentRoute.name)
                        .addText(message.orEmpty())
                        .build()
                )
            }
            currentPlan == null -> {
                paneBuilder.addRow(
                    Row.Builder()
                        .setTitle(currentRoute.name)
                        .addText("Ladeplanung läuft …")
                        .build()
                )
            }
            else -> {
                paneBuilder.addRow(
                    Row.Builder()
                        .setTitle(currentRoute.name)
                        .addText(
                            "${currentPlan.routeDistanceKm.toInt()} km | ${currentPlan.stops.size} Ladestopps"
                        )
                        .build()
                )
                if (currentPlan.isFallback) {
                    paneBuilder.addRow(
                        Row.Builder()
                            .setTitle("Fallback")
                            .addText("Reservebasierte Planung nicht möglich")
                            .build()
                    )
                }
                if (currentPlan.stops.isEmpty()) {
                    paneBuilder.addRow(
                        Row.Builder()
                            .setTitle("Kein Ladestopp erforderlich")
                            .build()
                    )
                }
                currentPlan.stops.forEach { stop ->
                    paneBuilder.addRow(
                        Row.Builder()
                            .setTitle(stop.name)
                            .addText(
                                "Route-km ${stop.routePositionKm.toInt()} | ${stop.connectorDescription()} | ${stop.powerDescription()}"
                            )
                            .build()
                    )
                }
            }
        }
        return PaneTemplate.Builder(paneBuilder.build())
            .setTitle("EV Navigation")
            .build()
    }

    override fun onDestroy(owner: LifecycleOwner) {
        uiScope.cancel()
    }
}
