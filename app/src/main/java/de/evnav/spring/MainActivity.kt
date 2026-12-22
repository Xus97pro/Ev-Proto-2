package de.evnav.spring

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : Activity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val navManager = NavigationManager(chargingApi = PrototypeChargingApi())

    private lateinit var batteryText: TextView
    private lateinit var rangeText: TextView
    private lateinit var correctionText: TextView
    private lateinit var statusText: TextView
    private lateinit var stopText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val padding = (24 * resources.displayMetrics.density).toInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }

        content.addView(textView(getString(R.string.launcher_title), 26f))
        content.addView(textView(getString(R.string.launcher_message), 16f))

        batteryText = textView("", 20f)
        rangeText = textView("", 18f)
        correctionText = textView("", 18f)
        statusText = textView("", 18f)
        stopText = textView("", 18f)

        content.addView(batteryText)
        content.addView(rangeText)
        content.addView(correctionText)
        content.addView(statusText)
        content.addView(stopText)

        val correctionButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        correctionButtons.addView(button("Verbrauch -") {
            navManager.updateCorrectionFactor(navManager.correctionFactor - 0.05)
        })
        correctionButtons.addView(button("Verbrauch +") {
            navManager.updateCorrectionFactor(navManager.correctionFactor + 0.05)
        })
        content.addView(correctionButtons)

        content.addView(button("Akku simulieren -10 %") {
            val state = navManager.routeState.value
            navManager.updateTelemetry(
                location = state.currentLocation,
                socPercent = (state.currentSocPercent - 10.0).coerceAtLeast(5.0),
                remainingDistanceKm = state.remainingDistanceKm,
                isOffline = state.isOfflineMode
            )
        })
        content.addView(button("Anderer Ladestopp") {
            navManager.handleVoiceCommand("verschieben")
        })

        setContentView(ScrollView(this).apply {
            addView(content)
        })

        uiScope.launch {
            navManager.routeState.collect { state ->
                render(state)
            }
        }
    }

    private fun render(state: RouteState) {
        val locale = Locale.GERMAN
        batteryText.text = String.format(
            locale,
            "Akku: %.1f %% | Rest: %d km",
            state.currentSocPercent,
            state.remainingDistanceKm.toInt()
        )
        rangeText.text = String.format(
            locale,
            "Nutzbare Reichweite: %d km",
            navManager.getUsableRangeKm().toInt()
        )
        correctionText.text = String.format(
            locale,
            "Verbrauchsfaktor: %.2f",
            navManager.correctionFactor
        )
        statusText.text = state.statusMessage
        stopText.text = state.activeChargingStop?.let { stop ->
            String.format(
                locale,
                "Ladestopp: %s\n%d Min Umweg · %.2f €/kWh · %d frei",
                stop.name,
                stop.detourMinutes,
                stop.pricePerKWh,
                stop.freePorts
            )
        } ?: "Kein Ladestopp ausgewählt"
    }

    private fun textView(text: String, size: Float): TextView = TextView(this).apply {
        this.text = text
        textSize = size
        setPadding(0, 12, 0, 12)
    }

    private fun button(text: String, onClick: () -> Unit): Button = Button(this).apply {
        this.text = text
        setOnClickListener { onClick() }
    }

    override fun onDestroy() {
        uiScope.cancel()
        navManager.clear()
        super.onDestroy()
    }
}

private class PrototypeChargingApi : ChargingApiService {
    override suspend fun searchStationsAlongRoute(
        location: GeoPoint,
        maxDetourMinutes: Int
    ): List<ChargingStation> = listOf(
        ChargingStation(
            id = "nord",
            name = "Ladepark Nord",
            location = location,
            powerKW = 50.0,
            pricePerKWh = 0.45,
            freePorts = 6,
            totalPorts = 8,
            detourMinutes = 2
        ),
        ChargingStation(
            id = "sued",
            name = "Stadtladen Süd",
            location = location,
            powerKW = 22.0,
            pricePerKWh = 0.39,
            freePorts = 4,
            totalPorts = 6,
            detourMinutes = 4
        ),
        ChargingStation(
            id = "premium",
            name = "Premium Laden",
            location = location,
            powerKW = 150.0,
            pricePerKWh = 0.69,
            freePorts = 8,
            totalPorts = 10,
            detourMinutes = 1
        )
    )
}
