package de.evnav.spring

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale

class MainActivity : Activity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val rangeCalculator = RangeCalculator(VehicleConfig())
    private val chargingPlanner = ChargingPlanner()
    private val locationManager by lazy { getSystemService(LocationManager::class.java) }

    private lateinit var destinationInput: EditText
    private lateinit var gpsText: TextView
    private lateinit var distanceText: TextView
    private lateinit var batteryText: TextView
    private lateinit var rangeText: TextView
    private lateinit var correctionText: TextView
    private lateinit var statusText: TextView
    private lateinit var stopText: TextView
    private lateinit var openStopRouteButton: Button

    private var plannedStops: List<PlannedChargingStop> = emptyList()
    private var currentLocation: Location? = null
    private var destinationLocation: GeoPoint? = null
    private var remainingDistanceKm: Double? = null
    private var socPercent = 85.0
    private var correctionFactor = 1.0

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            currentLocation = location
            gpsText.text = String.format(
                Locale.GERMAN,
                "GPS: %.5f, %.5f",
                location.latitude,
                location.longitude
            )
            updateDistanceAndRange()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val padding = (24 * resources.displayMetrics.density).toInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }

        content.addView(textView(getString(R.string.launcher_title), 26f))
        content.addView(textView(getString(R.string.launcher_message), 16f))

        destinationInput = EditText(this).apply {
            hint = "Ziel-Adresse oder Ort"
            setPadding(0, 16, 0, 16)
        }
        content.addView(destinationInput)
        content.addView(button("Ziel für EV-Planung setzen") {
            setDestinationFromInput()
        })
        content.addView(button("Navigation mit Google Maps starten") {
            startGoogleMapsNavigation()
        })

        gpsText = textView("GPS wird gesucht …", 18f)
        distanceText = textView("Ziel noch nicht gesetzt", 18f)
        content.addView(gpsText)
        content.addView(distanceText)

        batteryText = textView("Akku: 85 %", 20f)
        val batterySeekBar = SeekBar(this).apply {
            max = 100
            progress = socPercent.toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    socPercent = progress.toDouble()
                    updateEvStatus()
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        content.addView(batteryText)
        content.addView(batterySeekBar)

        correctionText = textView("", 18f)
        content.addView(correctionText)
        val correctionButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        correctionButtons.addView(button("Verbrauch -") {
            correctionFactor = (correctionFactor - 0.05).coerceIn(0.5, 1.5)
            updateEvStatus()
        })
        correctionButtons.addView(button("Verbrauch +") {
            correctionFactor = (correctionFactor + 0.05).coerceIn(0.5, 1.5)
            updateEvStatus()
        })
        content.addView(correctionButtons)

        rangeText = textView("", 18f)
        statusText = textView("", 18f)
        content.addView(rangeText)
        content.addView(statusText)

        stopText = textView("Noch keine Ladestopps geplant", 18f)
        content.addView(stopText)
        content.addView(button("Ladestopps entlang Route planen") {
            planChargingStops()
        })
        openStopRouteButton = button("Route mit Ladestopps öffnen") {
            openRouteWithChargingStops()
        }
        openStopRouteButton.isEnabled = false
        content.addView(openStopRouteButton)

        setContentView(ScrollView(this).apply {
            addView(content)
        })

        updateEvStatus()
    }

    override fun onResume() {
        super.onResume()
        if (hasLocationPermission()) {
            startLocationUpdates()
        } else {
            requestPermissions(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ),
                REQUEST_LOCATION_PERMISSION
            )
        }
    }

    override fun onPause() {
        if (hasLocationPermission()) {
            locationManager.removeUpdates(locationListener)
        }
        super.onPause()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_LOCATION_PERMISSION && grantResults.any { it == PackageManager.PERMISSION_GRANTED }) {
            startLocationUpdates()
        } else if (requestCode == REQUEST_LOCATION_PERMISSION) {
            gpsText.text = "Standortzugriff wurde nicht erlaubt"
        }
    }

    private fun setDestinationFromInput() {
        val query = destinationInput.text.toString().trim()
        if (query.isEmpty()) {
            destinationInput.error = "Bitte ein Ziel eingeben"
            return
        }
        statusText.text = "Ziel wird gesucht …"
        uiScope.launch {
            val point = withContext(Dispatchers.IO) { geocode(query) }
            if (point == null) {
                statusText.text = "Ziel konnte nicht gefunden werden"
            } else {
                destinationLocation = point
                plannedStops = emptyList()
                openStopRouteButton.isEnabled = false
                stopText.text = "Noch keine Ladestopps geplant"
                updateDistanceAndRange()
                statusText.text = if (remainingDistanceKm == null) {
                    "Ziel gesetzt. GPS wird für die Distanz gesucht …"
                } else {
                    "Ziel gesetzt. Navigation kann gestartet werden."
                }
            }
        }
    }

    private fun startGoogleMapsNavigation() {
        val query = destinationInput.text.toString().trim()
        if (query.isEmpty()) {
            destinationInput.error = "Bitte ein Ziel eingeben"
            return
        }
        val origin = currentLocation
        val destination = destinationLocation
        val uri = if (origin != null && destination != null) {
            Uri.parse("google.maps:dir").buildUpon()
                .appendQueryParameter("origin", "${origin.latitude},${origin.longitude}")
                .appendQueryParameter("destination", "${destination.latitude},${destination.longitude}")
                .appendQueryParameter("mode", "driving")
                .build()
        } else {
            Uri.parse("google.navigation:q=${Uri.encode(query)}&mode=d")
        }
        startMapsIntent(uri)
    }

    private fun geocode(query: String): GeoPoint? {
        val geocoder = Geocoder(this, Locale.GERMAN)
        return try {
            @Suppress("DEPRECATION")
            val addresses = geocoder.getFromLocationName(query, 1)
            addresses?.firstOrNull()?.let { GeoPoint(it.latitude, it.longitude) }
        } catch (e: IOException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private fun updateDistanceAndRange() {
        val location = currentLocation
        val destination = destinationLocation
        if (location == null || destination == null) {
            remainingDistanceKm = null
            distanceText.text = if (destination == null) {
                "Ziel noch nicht gesetzt"
            } else {
                "GPS wird für die Distanz gesucht …"
            }
            updateEvStatus()
            return
        }
        val results = FloatArray(1)
        Location.distanceBetween(
            location.latitude,
            location.longitude,
            destination.latitude,
            destination.longitude,
            results
        )
        val distanceKm = results[0] / 1000.0
        remainingDistanceKm = distanceKm
        distanceText.text = String.format(
            Locale.GERMAN,
            "Distanz bis Ziel (Luftlinie): %.1f km",
            distanceKm
        )
        updateEvStatus()
    }

    private fun updateEvStatus() {
        val usableRange = rangeCalculator.calculateUsableRangeKm(socPercent, correctionFactor)
        batteryText.text = String.format(Locale.GERMAN, "Akku: %.0f %%", socPercent)
        rangeText.text = String.format(
            Locale.GERMAN,
            "Nutzbare Reichweite: %.0f km",
            usableRange
        )
        correctionText.text = String.format(
            Locale.GERMAN,
            "Verbrauchsfaktor: %.2f",
            correctionFactor
        )
        val distance = remainingDistanceKm
        if (distance == null) {
            statusText.text = "Ziel und GPS für die Reichweitenprüfung nötig"
            return
        }
        statusText.text = if (rangeCalculator.needsChargingStop(socPercent, distance, correctionFactor)) {
            "Ladestopp empfohlen: Die Reichweite reicht nicht bis zum Ziel. Ladestopps können geplant werden."
        } else {
            "Die Reichweite reicht für das Ziel."
        }
    }

    private fun planChargingStops() {
        val location = currentLocation
        val destination = destinationLocation
        if (location == null || destination == null) {
            statusText.text = "GPS und Ziel für die Ladestoppplanung nötig"
            return
        }
        statusText.text = "Ladestationen und Route werden berechnet …"
        uiScope.launch {
            try {
                val plan = chargingPlanner.findChargingPlan(
                    GeoPoint(location.latitude, location.longitude),
                    destination,
                    socPercent,
                    correctionFactor
                )
                if (plan == null) {
                    plannedStops = emptyList()
                    openStopRouteButton.isEnabled = false
                    stopText.text = "Keine ausreichende Ladestoppplanung gefunden"
                    statusText.text = "Stressfreie Planung nicht möglich"
                } else if (plan.stops.isEmpty()) {
                    plannedStops = emptyList()
                    openStopRouteButton.isEnabled = false
                    stopText.text = "Kein Ladestopp erforderlich"
                    statusText.text = "Stressfrei ohne Ladestopp erreichbar (${plan.routeDistanceKm.toInt()} km geschätzt)"
                } else {
                    plannedStops = plan.stops
                    openStopRouteButton.isEnabled = true
                    val stopLines = plan.stops.mapIndexed { index, stop ->
                        "${index + 1}. ${stop.name} – ${stop.routePositionKm.toInt()} km, ${stop.detourFromRouteKm.toInt()} km Umweg"
                    }.joinToString("\n")
                    stopText.text = "Geplante Ladestopps:\n$stopLines\nRoutedistanz (geschätzt): ${plan.routeDistanceKm.toInt()} km"
                    val stopWord = if (plan.stops.size == 1) "Ladestopp" else "Ladestopps"
                    statusText.text = "Stressfrei mit ${plan.stops.size} $stopWord geplant"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                statusText.text = "Ladestationssuche fehlgeschlagen"
                stopText.text = "Bitte später erneut versuchen"
            }
        }
    }

    private fun openRouteWithChargingStops() {
        if (plannedStops.isEmpty()) {
            statusText.text = "Bitte zuerst Ladestopps planen"
            return
        }
        val origin = currentLocation
        val destination = destinationLocation
        if (origin == null || destination == null) {
            statusText.text = "GPS und Ziel für die Route nötig"
            return
        }
        val waypoints = plannedStops.joinToString("|") {
            "${it.location.latitude},${it.location.longitude}"
        }
        val uri = Uri.parse("google.maps:dir").buildUpon()
            .appendQueryParameter("origin", "${origin.latitude},${origin.longitude}")
            .appendQueryParameter("destination", "${destination.latitude},${destination.longitude}")
            .appendQueryParameter("waypoints", waypoints)
            .appendQueryParameter("mode", "driving")
            .build()
        val opened = startMapsIntent(uri)
        if (!opened) {
            val firstStop = plannedStops.first()
            val fallback = Uri.parse(
                "google.navigation:q=${firstStop.location.latitude},${firstStop.location.longitude}&mode=d"
            )
            startMapsIntent(fallback)
        }
    }

    private fun startMapsIntent(uri: Uri): Boolean {
        val intents = listOf(
            Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage("com.google.android.apps.maps")
            },
            Intent(Intent.ACTION_VIEW, uri)
        )
        for (intent in intents) {
            try {
                startActivity(intent)
                return true
            } catch (e: ActivityNotFoundException) {
                continue
            } catch (e: SecurityException) {
                continue
            }
        }
        statusText.text = "Google Maps konnte nicht geöffnet werden"
        return false
    }

    private fun hasLocationPermission(): Boolean {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    private fun startLocationUpdates() {
        if (!hasLocationPermission()) return
        try {
            locationManager.removeUpdates(locationListener)
            val useGps = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) &&
                checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val provider = if (useGps) LocationManager.GPS_PROVIDER else LocationManager.NETWORK_PROVIDER
            locationManager.getLastKnownLocation(provider)?.let { locationListener.onLocationChanged(it) }
            locationManager.requestLocationUpdates(provider, 5000L, 10f, locationListener)
        } catch (e: SecurityException) {
            gpsText.text = "Standortzugriff nicht verfügbar"
        }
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
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_LOCATION_PERMISSION = 1001
    }
}
