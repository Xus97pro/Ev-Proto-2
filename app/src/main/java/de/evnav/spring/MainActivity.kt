package de.evnav.spring

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RatingBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

data class DestinationSuggestion(
    val title: String,
    val fullName: String,
    val location: GeoPoint
)

class MainActivity : Activity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var vehicleConfig = VehicleConfig()
    private var rangeCalculator = RangeCalculator(vehicleConfig)
    private var chargingPlanner = ChargingPlanner()
    private val favoriteStationStore by lazy { FavoriteStationStore(this) }
    private val stationNoteStore by lazy { StationNoteStore(this) }
    private val vehicleProfileStore by lazy { VehicleProfileStore(this) }
    private val savedRouteStore by lazy { SavedRouteStore(this) }
    private val locationManager by lazy { getSystemService(LocationManager::class.java) }

    private lateinit var destinationInput: EditText
    private lateinit var gpsText: TextView
    private lateinit var distanceText: TextView
    private lateinit var batteryText: TextView
    private lateinit var batterySeekBar: SeekBar
    private lateinit var rangeText: TextView
    private lateinit var correctionText: TextView
    private lateinit var statusText: TextView
    private lateinit var stopText: TextView
    private lateinit var routeBrandListContainer: LinearLayout
    private lateinit var routeMapView: RouteMapView
    private lateinit var alternativesContainer: LinearLayout
    private lateinit var suggestionsContainer: LinearLayout
    private lateinit var openStopRouteButton: Button
    private lateinit var destinationStopCheckBox: CheckBox

    private var suggestionSearchJob: Job? = null
    private var suppressSuggestionSearch = false

    private var plannedStops: List<PlannedChargingStop> = emptyList()
    private var routeBrandStationResult: RouteBrandStationResult? = null
    private var displayedRouteBrandStations: List<PlannedChargingStop> = emptyList()
    private var favoriteStations: List<PlannedChargingStop> = emptyList()
    private var stationFilters = StationFilters()
    private var vehicleProfiles: List<VehicleProfile> = emptyList()
    private var activeVehicleProfileId: String? = null
    private var savedRoutes: List<SavedRoute> = emptyList()
    private var plannedRouteDistanceKm: Double = 0.0
    private var currentLocation: Location? = null
    private var destinationLocation: GeoPoint? = null
    private var remainingDistanceKm: Double? = null
    private var socPercent = 85.0
    private var correctionFactor = 1.0
    private var includeDestinationStop = false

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
        favoriteStations = favoriteStationStore.load()
        vehicleProfiles = vehicleProfileStore.load()
        if (vehicleProfiles.isEmpty()) {
            val defaults = VehicleConfig()
            vehicleProfiles = listOf(
                VehicleProfile(
                    id = "default-dacia-spring",
                    name = "Dacia Spring",
                    batteryCapacityKWh = defaults.batteryCapacityKWh,
                    baseConsumptionKWh100 = defaults.baseConsumptionKWh100,
                    safetyBufferPercent = defaults.safetyBufferPercent
                )
            )
            vehicleProfileStore.save(vehicleProfiles)
        }
        activeVehicleProfileId = vehicleProfileStore.loadActiveId()
            ?.takeIf { id -> vehicleProfiles.any { it.id == id } }
            ?: vehicleProfiles.first().id
        val activeProfile = vehicleProfiles.first { it.id == activeVehicleProfileId }
        vehicleConfig = activeProfile.toConfig(correctionFactor)
        rangeCalculator = RangeCalculator(vehicleConfig)
        chargingPlanner = ChargingPlanner(vehicleConfig)
        vehicleProfileStore.saveActiveId(activeProfile.id)
        savedRoutes = savedRouteStore.load()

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
        destinationInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                scheduleDestinationSuggestions(s?.toString().orEmpty())
            }
        })
        content.addView(destinationInput)
        suggestionsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(suggestionsContainer)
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

        batteryText = textView("SoC für Planung: 85 %", 20f)
        batterySeekBar = SeekBar(this).apply {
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
        content.addView(button("Ladestand am Stopp korrigieren") {
            showSocCorrectionDialog()
        })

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
        content.addView(button("Fahrzeugprofile") {
            showVehicleProfilesDialog()
        })
        content.addView(button("Route speichern") {
            showSaveRouteDialog()
        })
        content.addView(button("Gespeicherte Routen") {
            showSavedRoutesDialog()
        })

        rangeText = textView("", 18f)
        statusText = textView("", 18f)
        content.addView(rangeText)
        content.addView(statusText)

        destinationStopCheckBox = CheckBox(this).apply {
            text = "Zusatz-Ladestopp möglichst nahe am Ziel"
            isChecked = includeDestinationStop
            setOnCheckedChangeListener { _, checked ->
                includeDestinationStop = checked
            }
        }

        stopText = textView("Noch keine Ladestopps geplant", 18f)
        content.addView(stopText)
        alternativesContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(alternativesContainer)
        content.addView(button("Ladestopps entlang Route planen") {
            planChargingStops()
        })
        openStopRouteButton = button("Route mit Ladestopps öffnen") {
            openRouteWithChargingStops()
        }
        openStopRouteButton.isEnabled = false
        content.addView(openStopRouteButton)
        content.addView(button("Jet-/Lidl-Lader entlang Route auflisten") {
            listRouteBrandStations()
        })
        content.addView(button("Stationsfilter") {
            showStationFilterDialog()
        })
        content.addView(button("Favoriten anzeigen") {
            showFavoritesDialog()
        })
        routeBrandListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(routeBrandListContainer)
        routeMapView = RouteMapView(this)
        content.addView(routeMapView)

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

    private fun scheduleDestinationSuggestions(query: String) {
        suggestionSearchJob?.cancel()
        suggestionsContainer.removeAllViews()
        if (suppressSuggestionSearch) {
            suppressSuggestionSearch = false
            return
        }
        val trimmed = query.trim()
        if (trimmed.length < 3) return
        suggestionSearchJob = uiScope.launch {
            delay(400)
            val suggestions = withContext(Dispatchers.IO) { searchDestinationSuggestions(trimmed) }
            showDestinationSuggestions(suggestions)
        }
    }

    private fun showDestinationSuggestions(suggestions: List<DestinationSuggestion>) {
        suggestionsContainer.removeAllViews()
        suggestions.forEach { suggestion ->
            suggestionsContainer.addView(button(suggestion.title) {
                selectDestinationSuggestion(suggestion)
            })
        }
    }

    private fun selectDestinationSuggestion(suggestion: DestinationSuggestion) {
        suggestionSearchJob?.cancel()
        suppressSuggestionSearch = true
        destinationInput.setText(suggestion.fullName)
        applyDestinationLocation(suggestion.location)
    }

    private fun applyDestinationLocation(point: GeoPoint) {
        destinationLocation = point
        plannedStops = emptyList()
        alternativesContainer.removeAllViews()
        openStopRouteButton.isEnabled = false
        suggestionsContainer.removeAllViews()
        stopText.text = "Noch keine Ladestopps geplant"
        routeBrandStationResult = null
        displayedRouteBrandStations = emptyList()
        stationFilters = StationFilters()
        routeBrandListContainer.removeAllViews()
        routeMapView.clear()
        updateDistanceAndRange()
        statusText.text = if (remainingDistanceKm == null) {
            "Ziel gesetzt. GPS wird für die Distanz gesucht …"
        } else {
            "Ziel gesetzt. Navigation kann gestartet werden."
        }
    }

    private fun searchDestinationSuggestions(query: String): List<DestinationSuggestion> {
        val parameters = listOf(
            "q" to query,
            "format" to "jsonv2",
            "limit" to "5",
            "addressdetails" to "1",
            "accept-language" to "de"
        ).joinToString("&") { (key, value) ->
            "${URLEncoder.encode(key, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}"
        }
        val connection = URL("https://nominatim.openstreetmap.org/search?$parameters").openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 10000
            connection.readTimeout = 10000
            connection.setRequestProperty("User-Agent", "EVNavPrototype/1.0")
            connection.setRequestProperty("Accept", "application/json")
            val response = connection.inputStream.bufferedReader().use { it.readText() }
            val array = JSONArray(response)
            (0 until array.length()).mapNotNull { index ->
                val element = array.getJSONObject(index)
                val fullName = element.optString("display_name")
                if (fullName.isBlank()) return@mapNotNull null
                val latitude = element.optString("lat").toDoubleOrNull() ?: return@mapNotNull null
                val longitude = element.optString("lon").toDoubleOrNull() ?: return@mapNotNull null
                val title = fullName.substringBefore(',').ifEmpty { fullName }
                DestinationSuggestion(title, fullName, GeoPoint(latitude, longitude))
            }
        } catch (e: IOException) {
            emptyList()
        } catch (e: JSONException) {
            emptyList()
        } finally {
            connection.disconnect()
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
            val point = withContext(Dispatchers.IO) {
                searchDestinationSuggestions(query).firstOrNull()?.location ?: geocode(query)
            }
            if (point == null) {
                statusText.text = "Ziel konnte nicht gefunden werden"
            } else {
                applyDestinationLocation(point)
            }
        }
    }

    private fun startGoogleMapsNavigation() {
        val query = destinationInput.text.toString().trim()
        if (query.isEmpty()) {
            destinationInput.error = "Bitte ein Ziel eingeben"
            return
        }
        val origin = currentLocation?.let { "${it.latitude},${it.longitude}" }
        val destination = destinationLocation?.let { "${it.latitude},${it.longitude}" } ?: query
        val uri = buildDirectionsUri(origin, destination)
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

    private fun applyVehicleProfile(profile: VehicleProfile) {
        activeVehicleProfileId = profile.id
        vehicleConfig = profile.toConfig(correctionFactor)
        rangeCalculator = RangeCalculator(vehicleConfig)
        chargingPlanner = ChargingPlanner(vehicleConfig)
        vehicleProfileStore.saveActiveId(profile.id)
        updateEvStatus()
        statusText.text = "Fahrzeugprofil aktiv: ${profile.name}"
    }

    private fun showVehicleProfilesDialog() {
        val options = mutableListOf<CharSequence>()
        val actions = mutableListOf<() -> Unit>()
        options += "Neues Profil anlegen" as CharSequence
        actions += { showVehicleProfileEditor(null) }
        vehicleProfiles.forEach { profile ->
            val activeLabel = if (profile.id == activeVehicleProfileId) " (aktiv)" else ""
            options += "Aktivieren: ${profile.name}$activeLabel" as CharSequence
            actions += { applyVehicleProfile(profile) }
            options += "Bearbeiten: ${profile.name}" as CharSequence
            actions += { showVehicleProfileEditor(profile) }
            if (vehicleProfiles.size > 1) {
                options += "Löschen: ${profile.name}" as CharSequence
                actions += { deleteVehicleProfile(profile.id) }
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Fahrzeugprofile")
            .setItems(options.toTypedArray()) { _, which -> actions[which].invoke() }
            .setNegativeButton("Schließen", null)
            .show()
    }

    private fun showVehicleProfileEditor(profile: VehicleProfile?) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 16)
        }
        fun addInput(hint: String, value: String, numeric: Boolean = false): EditText {
            return EditText(this).apply {
                this.hint = hint
                setText(value)
                if (numeric) {
                    inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                }
                container.addView(this)
            }
        }
        val nameInput = addInput("Name", profile?.name.orEmpty())
        val batteryInput = addInput(
            "Batteriekapazität in kWh",
            profile?.batteryCapacityKWh?.let { String.format(Locale.GERMAN, "%.1f", it) }.orEmpty(),
            numeric = true
        )
        val consumptionInput = addInput(
            "Verbrauch in kWh/100 km",
            profile?.baseConsumptionKWh100?.let { String.format(Locale.GERMAN, "%.1f", it) }.orEmpty(),
            numeric = true
        )
        val bufferInput = addInput(
            "Sicherheitspuffer in %",
            profile?.safetyBufferPercent?.let { String.format(Locale.GERMAN, "%.1f", it) }.orEmpty(),
            numeric = true
        )
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (profile == null) "Neues Fahrzeugprofil" else "Fahrzeugprofil bearbeiten")
            .setView(container)
            .setPositiveButton("Speichern", null)
            .setNegativeButton("Abbrechen", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = nameInput.text.toString().trim()
                val battery = batteryInput.text.toString().replace(',', '.').toDoubleOrNull()
                val consumption = consumptionInput.text.toString().replace(',', '.').toDoubleOrNull()
                val buffer = bufferInput.text.toString().replace(',', '.').toDoubleOrNull()
                if (name.isEmpty() || battery == null || battery <= 0.0 ||
                    consumption == null || consumption <= 0.0 || buffer == null || buffer !in 0.0..100.0
                ) {
                    nameInput.error = "Bitte Name und gültige Werte eingeben"
                    return@setOnClickListener
                }
                val updated = VehicleProfile(
                    id = profile?.id ?: System.currentTimeMillis().toString(),
                    name = name,
                    batteryCapacityKWh = battery,
                    baseConsumptionKWh100 = consumption,
                    safetyBufferPercent = buffer
                )
                vehicleProfiles = if (profile == null) {
                    vehicleProfiles + updated
                } else {
                    vehicleProfiles.map { if (it.id == profile.id) updated else it }
                }
                vehicleProfileStore.save(vehicleProfiles)
                if (activeVehicleProfileId == updated.id) {
                    applyVehicleProfile(updated)
                } else {
                    statusText.text = "Fahrzeugprofil gespeichert: ${updated.name}"
                }
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun deleteVehicleProfile(id: String) {
        if (vehicleProfiles.size <= 1) {
            statusText.text = "Mindestens ein Fahrzeugprofil muss vorhanden bleiben"
            return
        }
        vehicleProfiles = vehicleProfiles.filterNot { it.id == id }
        vehicleProfileStore.save(vehicleProfiles)
        if (activeVehicleProfileId == id) {
            applyVehicleProfile(vehicleProfiles.first())
        } else {
            statusText.text = "Fahrzeugprofil gelöscht"
        }
    }

    private fun showSaveRouteDialog() {
        val location = currentLocation
        val destination = destinationLocation
        if (location == null || destination == null) {
            statusText.text = "GPS und Ziel für das Speichern der Route nötig"
            return
        }
        val startPoint = GeoPoint(location.latitude, location.longitude)
        val destinationPoint = destination
        val nameInput = EditText(this).apply {
            hint = "Name der Route"
            setText(destinationInput.text.toString().trim().ifEmpty { "Route" })
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Route speichern")
            .setView(nameInput)
            .setPositiveButton("Speichern", null)
            .setNegativeButton("Abbrechen", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = nameInput.text.toString().trim().ifEmpty { "Route" }
                val route = SavedRoute(
                    id = System.currentTimeMillis().toString(),
                    name = name,
                    start = startPoint,
                    destination = destinationPoint,
                    destinationName = destinationInput.text.toString().trim().ifEmpty { "Ziel" },
                    socPercent = socPercent,
                    correctionFactor = correctionFactor,
                    includeDestinationStop = includeDestinationStop,
                    vehicleProfileId = activeVehicleProfileId,
                    createdAt = System.currentTimeMillis()
                )
                savedRoutes = savedRoutes + route
                savedRouteStore.save(savedRoutes)
                dialog.dismiss()
                statusText.text = "Route gespeichert: $name"
            }
        }
        dialog.show()
    }

    private fun showSavedRoutesDialog() {
        if (savedRoutes.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Gespeicherte Routen")
                .setMessage("Noch keine Routen gespeichert.")
                .setPositiveButton("Schließen", null)
                .show()
            return
        }
        val options = mutableListOf<CharSequence>()
        val actions = mutableListOf<() -> Unit>()
        savedRoutes.forEach { route ->
            options += "Laden: ${route.name}" as CharSequence
            actions += { loadSavedRoute(route) }
            options += "Löschen: ${route.name}" as CharSequence
            actions += { deleteSavedRoute(route.id) }
        }
        AlertDialog.Builder(this)
            .setTitle("Gespeicherte Routen")
            .setItems(options.toTypedArray()) { _, which -> actions[which].invoke() }
            .setNegativeButton("Schließen", null)
            .show()
    }

    private fun loadSavedRoute(route: SavedRoute) {
        val profile = route.vehicleProfileId?.let { id -> vehicleProfiles.firstOrNull { it.id == id } }
        suppressSuggestionSearch = true
        destinationInput.setText(route.destinationName)
        applyDestinationLocation(route.destination)
        socPercent = route.socPercent.coerceIn(0.0, 100.0)
        correctionFactor = route.correctionFactor.coerceIn(0.5, 1.5)
        includeDestinationStop = route.includeDestinationStop
        batterySeekBar.progress = socPercent.toInt()
        destinationStopCheckBox.isChecked = includeDestinationStop
        if (profile != null) {
            activeVehicleProfileId = profile.id
            vehicleConfig = profile.toConfig(correctionFactor)
            vehicleProfileStore.saveActiveId(profile.id)
        } else {
            vehicleConfig = vehicleConfig.copy(manualCorrectionFactor = correctionFactor)
        }
        rangeCalculator = RangeCalculator(vehicleConfig)
        chargingPlanner = ChargingPlanner(vehicleConfig)
        updateEvStatus()
        statusText.text = "Route geladen: ${route.name}. GPS für den Start wird verwendet."
    }

    private fun deleteSavedRoute(id: String) {
        savedRoutes = savedRoutes.filterNot { it.id == id }
        savedRouteStore.save(savedRoutes)
        statusText.text = "Route gelöscht"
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
        batteryText.text = String.format(Locale.GERMAN, "SoC für Planung: %.0f %%", socPercent)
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
        alternativesContainer.removeAllViews()
        uiScope.launch {
            try {
                val plan = chargingPlanner.findChargingPlan(
                    GeoPoint(location.latitude, location.longitude),
                    destination,
                    socPercent,
                    correctionFactor,
                    includeDestinationStop = includeDestinationStop
                )
                if (plan == null) {
                    plannedStops = emptyList()
                    openStopRouteButton.isEnabled = false
                    stopText.text = "Keine ausreichende Ladestoppplanung gefunden"
                    statusText.text = "Stressfreie Planung nicht möglich"
                } else if (plan.isFallback) {
                    plannedStops = plan.stops
                    plannedRouteDistanceKm = plan.routeDistanceKm
                    openStopRouteButton.isEnabled = true
                    val stop = plan.stops.first()
                    val nextDistanceKm = plan.routeDistanceKm - stop.routePositionKm
                    val requiredSoc = requiredSocForDistance(nextDistanceKm)
                    stopText.text = "Fallback – alternative Station:\n${stop.name}\n${stop.detourFromRouteKm.toInt()} km vom Routenmittelpunkt\nNächste Etappe: ${nextDistanceKm.toInt()} km | mind. SoC: ${requiredSoc.toInt()} %\n${paymentInfo(stop)}\nKeine reservebasierte Etappenplanung möglich."
                    statusText.text = "Stressfreie Planung nicht möglich – alternative Station angezeigt"
                } else if (plan.stops.isEmpty()) {
                    plannedStops = emptyList()
                    openStopRouteButton.isEnabled = false
                    stopText.text = "Kein Ladestopp erforderlich"
                    statusText.text = "Stressfrei ohne Ladestopp erreichbar (${plan.routeDistanceKm.toInt()} km geschätzt)"
                } else {
                    plannedStops = plan.stops
                    plannedRouteDistanceKm = plan.routeDistanceKm
                    openStopRouteButton.isEnabled = true
                    renderPlannedStops()
                    val stopWord = if (plan.stops.size == 1) "Ladestopp" else "Ladestopps"
                    statusText.text = "Stressfrei mit ${plan.stops.size} $stopWord geplant"
                }
            } catch (e: ChargingPlanningException) {
                plannedStops = emptyList()
                openStopRouteButton.isEnabled = false
                stopText.text = e.message ?: "Planung nicht möglich"
                statusText.text = "Planung nicht möglich"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                plannedStops = emptyList()
                openStopRouteButton.isEnabled = false
                statusText.text = "Planung nicht möglich"
                stopText.text = e.message ?: "Bitte Netzwerk, GPS und Ziel prüfen"
            }
        }
    }

    private fun listRouteBrandStations() {
        val location = currentLocation
        val destination = destinationLocation
        if (location == null || destination == null) {
            statusText.text = "GPS und Ziel für die Routenliste nötig"
            return
        }
        statusText.text = "Jet-/Lidl-Lader entlang der Route werden gesucht …"
        routeBrandStationResult = null
        displayedRouteBrandStations = emptyList()
        showRouteBrandListMessage("Suche läuft …")
        routeMapView.clear()
        uiScope.launch {
            try {
                val result = chargingPlanner.findBrandStationsAlongRoute(
                    GeoPoint(location.latitude, location.longitude),
                    destination
                )
                routeBrandStationResult = result
                renderRouteBrandStationList(result)
                routeMapView.updateRoute(result.routeCoordinates, displayedRouteBrandStations)
                statusText.text = if (displayedRouteBrandStations.isEmpty()) {
                    "Keine Jet-/Lidl-Lader entsprechen der aktuellen Auswahl"
                } else {
                    "${displayedRouteBrandStations.size} von ${result.stations.size} Stationen angezeigt – Tippen für Details"
                }
            } catch (e: ChargingPlanningException) {
                showRouteBrandListMessage(e.message ?: "Routenliste nicht möglich")
                statusText.text = "Routenliste nicht möglich"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showRouteBrandListMessage(e.message ?: "Bitte Netzwerk, GPS und Ziel prüfen")
                statusText.text = "Routenliste nicht möglich"
            }
        }
    }

    private fun showRouteBrandListMessage(message: String) {
        routeBrandListContainer.removeAllViews()
        routeBrandListContainer.addView(textView(message, 16f))
    }

    private fun renderPlannedStops() {
        val stopLines = buildStopLines(plannedStops, plannedRouteDistanceKm)
        val styledText = SpannableString(
            "Geplante Ladestopps (✓ = ausgewählt):\n$stopLines\nRoutedistanz (geschätzt): ${plannedRouteDistanceKm.toInt()} km"
        )
        styleBrandBadge(styledText, "[JET]", Color.rgb(0, 91, 171), Color.WHITE)
        styleBrandBadge(styledText, "[LIDL]", Color.rgb(255, 221, 0), Color.rgb(0, 70, 140))
        stopText.text = styledText
        renderAlternativeButtons()
    }

    private fun buildStopLines(stops: List<PlannedChargingStop>, routeDistanceKm: Double): String {
        return stops.mapIndexed { index, stop ->
            val techText = when {
                stop.isCCS -> stop.dcPowerKW?.let { "CCS/DC ${it.toInt()} kW" } ?: "CCS/DC, Leistung vor Ort prüfen"
                stop.hasType2 -> "AC/public"
                else -> "Stecker unbekannt, bitte prüfen"
            }
            val capacityText = stop.capacity?.let { " | ${it} Ladepunkte" } ?: ""
            val priceText = if (stop.pricePriority) " | Preisvorteil" else ""
            val paymentText = paymentInfo(stop)
            val brandText = brandBadges(stop)
            val nextStop = stops.getOrNull(index + 1)
            val nextDistanceKm = if (nextStop != null) {
                nextStop.routePositionKm - stop.routePositionKm
            } else {
                routeDistanceKm - stop.routePositionKm
            }
            val requiredSoc = requiredSocForDistance(nextDistanceKm)
            val alternativeText = stop.alternative?.let { alternative ->
                "\n○ Alternative (nicht ausgewählt): ${alternative.name}${brandBadges(alternative)} | ${alternative.detourFromRouteKm.toInt()} km Umweg | ${paymentInfo(alternative)}"
            } ?: "\n○ Alternative: keine gefunden"
            val stopLabel = if (stop.isDestinationStop) {
                "${index + 1}. Zusatzstopp am Ziel"
            } else {
                "${index + 1}."
            }
            "$stopLabel ✓ Ausgewählt: ${stop.name}$brandText ($techText$capacityText$priceText | $paymentText)\n" +
                "Etappe: ${stop.legDistanceKm.toInt()} km | Restreichweite: ${stop.rangeAfterLegKm.toInt()} km | Umweg: ${stop.detourFromRouteKm.toInt()} km\n" +
                "Nächste Etappe: ${nextDistanceKm.toInt()} km | mind. SoC: ${requiredSoc.toInt()} % (inkl. Puffer)$alternativeText"
        }.joinToString("\n")
    }

    private fun renderRouteBrandStationList(result: RouteBrandStationResult) {
        routeBrandListContainer.removeAllViews()
        val stations = result.stations.filter { stationFilters.matches(it, favoriteStationIds) }
        displayedRouteBrandStations = stations
        if (stations.isEmpty()) {
            routeBrandListContainer.addView(
                textView("Keine Jet-/Lidl-Lader in der Suchumgebung der Route gefunden.", 16f)
            )
            return
        }
        routeBrandListContainer.addView(
            textView(
                "Jet-/Lidl-Lader entlang der Route (max. 100; Tippen für Details und Alternativenauswahl):",
                16f
            )
        )
        stations.forEachIndexed { index, station ->
            val techText = when {
                station.isCCS -> station.dcPowerKW?.let { "CCS/DC ${it.toInt()} kW" } ?: "CCS/DC, Leistung vor Ort prüfen"
                station.hasType2 -> "AC/public"
                else -> "Stecker unbekannt, bitte prüfen"
            }
            val stationText = SpannableString(
                "${index + 1}. ${station.name}${brandBadges(station)} | $techText\n" +
                    "Route-km: ${station.routePositionKm.toInt()} | Umweg: ${station.detourFromRouteKm.toInt()} km | ${paymentInfo(station)}\n" +
                    "Details und Alternativenauswahl öffnen"
            )
            styleBrandBadge(stationText, "[JET]", Color.rgb(0, 91, 171), Color.WHITE)
            styleBrandBadge(stationText, "[LIDL]", Color.rgb(255, 221, 0), Color.rgb(0, 70, 140))
            val stationButton = button(stationText) {
                showStationDetails(station, allowAlternative = true)
            }
            stationButton.isAllCaps = false
            routeBrandListContainer.addView(stationButton)
            routeBrandListContainer.addView(button("Notiz / Bewertung zu Eintrag ${index + 1}") {
                showStationNoteEditor(station)
            })
        }
    }

    private val favoriteStationIds: Set<String>
        get() = favoriteStations.mapTo(mutableSetOf()) { it.id }

    private fun isFavorite(station: PlannedChargingStop): Boolean {
        return favoriteStations.any { it.id == station.id }
    }

    private fun showStationDetails(station: PlannedChargingStop, allowAlternative: Boolean) {
        val details = buildString {
            append("Stecker: ${station.connectorDescription()}\n")
            append("Leistung: ${station.powerDescription()}\n")
            append("${station.accessDescription()}\n")
            append("${station.operatorDescription()}\n")
            append("Zahlung:\n${station.paymentDetails()}\n")
            if (station.routePositionKm > 0.0) {
                append("Route-km: ${station.routePositionKm.toInt()} | Umweg: ${station.detourFromRouteKm.toInt()} km\n")
            }
            stationNoteStore.load(station.id)?.let { note ->
                append("\nLokale Notiz / Bewertung:\n")
                if (note.text.isNotBlank()) append("${note.text}\n")
                if (note.rating > 0.0f) {
                    append("Bewertung: ${String.format(Locale.GERMAN, "%.1f", note.rating)} / 5")
                }
            }
            append(station.dataQualityNote())
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(station.name)
            .setMessage(details)
            .setNegativeButton("Schließen", null)
            .setNeutralButton(if (isFavorite(station)) "Aus Favoriten entfernen" else "Zu Favoriten hinzufügen") { _, _ ->
                toggleFavorite(station)
            }
        if (allowAlternative) {
            builder.setPositiveButton("Als Alternative wählen") { _, _ ->
                showRouteBrandAlternativeDialog(station)
            }
        }
        builder.show()
    }

    private fun toggleFavorite(station: PlannedChargingStop) {
        val wasFavorite = isFavorite(station)
        favoriteStations = if (wasFavorite) {
            favoriteStations.filterNot { it.id == station.id }
        } else {
            favoriteStations + station.copy(
                alternative = null,
                routePositionKm = 0.0,
                detourFromRouteKm = 0.0,
                legDistanceKm = 0.0,
                rangeAtLegStartKm = 0.0,
                rangeAfterLegKm = 0.0,
                isDestinationStop = false
            )
        }
        favoriteStationStore.save(favoriteStations)
        statusText.text = if (wasFavorite) {
            "Favorit entfernt: ${station.name}"
        } else {
            "Favorit gespeichert: ${station.name}"
        }
        if (stationFilters.favoritesOnly) applyStationFilters()
    }

    private fun showFavoritesDialog() {
        if (favoriteStations.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Favoriten")
                .setMessage("Noch keine Ladestationen als Favoriten gespeichert.")
                .setPositiveButton("Schließen", null)
                .show()
            return
        }
        val options = favoriteStations.map { station ->
            "${station.name}${brandBadges(station)}" as CharSequence
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Favoriten (${favoriteStations.size})")
            .setItems(options) { _, which ->
                showStationDetails(favoriteStations[which], allowAlternative = false)
            }
            .setNegativeButton("Schließen", null)
            .show()
    }

    private fun showStationFilterDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 16)
        }
        val paymentChecks = mutableMapOf<String, CheckBox>()
        val connectorChecks = mutableMapOf<String, CheckBox>()

        fun addCheckBox(
            label: String,
            value: String,
            selectedValues: Set<String>,
            target: MutableMap<String, CheckBox>
        ) {
            val checkBox = CheckBox(this).apply {
                text = label
                isChecked = value in selectedValues
            }
            target[value] = checkBox
            container.addView(checkBox)
        }

        container.addView(textView("Zahlungsarten (mehrfach möglich)", 18f))
        STATION_PAYMENT_OPTIONS.forEach { (label, value) ->
            addCheckBox(label, value, stationFilters.paymentMethods, paymentChecks)
        }
        container.addView(textView("Stecker (mehrfach möglich)", 18f))
        STATION_CONNECTOR_OPTIONS.forEach { (label, value) ->
            addCheckBox(label, value, stationFilters.connectors, connectorChecks)
        }
        val minPowerInput = EditText(this).apply {
            hint = "Mindestleistung in kW"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(stationFilters.minPowerKW?.let { String.format(Locale.GERMAN, "%.1f", it) }.orEmpty())
        }
        container.addView(minPowerInput)
        val operatorInput = EditText(this).apply {
            hint = "Betreiber oder Stationsname"
            setText(stationFilters.operatorQuery)
        }
        container.addView(operatorInput)
        val favoritesCheck = CheckBox(this).apply {
            text = "Nur Favoriten"
            isChecked = stationFilters.favoritesOnly
        }
        container.addView(favoritesCheck)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Stationsfilter")
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton("Filtern", null)
            .setNegativeButton("Abbrechen", null)
            .setNeutralButton("Zurücksetzen", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val rawMinPower = minPowerInput.text.toString().trim()
                val minPower = rawMinPower.replace(',', '.').toDoubleOrNull()
                if (rawMinPower.isNotEmpty() && (minPower == null || minPower < 0.0)) {
                    minPowerInput.error = "Bitte eine gültige nicht negative Zahl eingeben"
                    return@setOnClickListener
                }
                stationFilters = StationFilters(
                    paymentMethods = paymentChecks.filterValues { it.isChecked }.keys,
                    connectors = connectorChecks.filterValues { it.isChecked }.keys,
                    minPowerKW = minPower,
                    operatorQuery = operatorInput.text.toString().trim(),
                    favoritesOnly = favoritesCheck.isChecked
                )
                dialog.dismiss()
                applyStationFilters()
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                stationFilters = StationFilters()
                dialog.dismiss()
                applyStationFilters()
            }
        }
        dialog.show()
    }

    private fun applyStationFilters() {
        val result = routeBrandStationResult
        if (result == null) {
            statusText.text = "Filter für die nächste Stationssuche gespeichert"
            return
        }
        renderRouteBrandStationList(result)
        routeMapView.updateRoute(result.routeCoordinates, displayedRouteBrandStations)
        statusText.text = "${displayedRouteBrandStations.size} von ${result.stations.size} Stationen angezeigt"
    }

    private fun showStationNoteEditor(station: PlannedChargingStop) {
        val existing = stationNoteStore.load(station.id)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 16)
        }
        val noteInput = EditText(this).apply {
            hint = "Eigene Notiz zur Station"
            setText(existing?.text.orEmpty())
            minLines = 3
        }
        container.addView(noteInput)
        container.addView(textView("Eigene Bewertung (nur lokal, nicht geteilt)", 16f))
        val ratingBar = RatingBar(this).apply {
            numStars = 5
            stepSize = 0.5f
            rating = existing?.rating ?: 0.0f
        }
        container.addView(ratingBar)
        val dialog = AlertDialog.Builder(this)
            .setTitle(station.name)
            .setView(container)
            .setPositiveButton("Speichern", null)
            .setNegativeButton("Abbrechen", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                stationNoteStore.save(
                    StationNote(
                        stationId = station.id,
                        text = noteInput.text.toString().trim(),
                        rating = ratingBar.rating
                    )
                )
                dialog.dismiss()
                statusText.text = "Lokale Notiz und Bewertung gespeichert"
            }
        }
        dialog.show()
    }

    private fun showRouteBrandAlternativeDialog(station: PlannedChargingStop) {
        if (plannedStops.isEmpty()) {
            statusText.text = "Bitte zuerst Ladestopps planen"
            return
        }
        val applicableIndices = chargingPlanner.suitableAlternativeStopIndices(
            station,
            plannedStops,
            plannedRouteDistanceKm,
            socPercent,
            correctionFactor
        )
        if (applicableIndices.isEmpty()) {
            statusText.text = "Diese Station ist für keinen geplanten Stopp geeignet"
            return
        }
        val options = applicableIndices.map { index ->
            val stop = plannedStops[index]
            "${index + 1}. ${stop.name} (Route-km ${stop.routePositionKm.toInt()})" as CharSequence
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Alternative für welchen Stopp?")
            .setItems(options) { _, which ->
                selectRouteBrandAlternative(station, applicableIndices[which])
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun selectRouteBrandAlternative(station: PlannedChargingStop, stopIndex: Int) {
        if (replacePlannedStop(stopIndex, station)) {
            statusText.text = "Alternative übernommen: ${station.name} (Stopp ${stopIndex + 1})"
        }
    }

    private fun brandBadges(stop: PlannedChargingStop): String = buildString {
        if (stop.isJet) append(" [JET]")
        if (stop.isLidl) append(" [LIDL]")
    }

    private fun styleBrandBadge(
        text: SpannableString,
        badge: String,
        backgroundColor: Int,
        foregroundColor: Int
    ) {
        val value = text.toString()
        var searchFrom = 0
        while (searchFrom < value.length) {
            val start = value.indexOf(badge, searchFrom)
            if (start < 0) return
            val end = start + badge.length
            text.setSpan(
                BackgroundColorSpan(backgroundColor),
                start,
                end,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            text.setSpan(
                ForegroundColorSpan(foregroundColor),
                start,
                end,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            searchFrom = end
        }
    }

    private fun renderAlternativeButtons() {
        alternativesContainer.removeAllViews()
        plannedStops.forEachIndexed { index, stop ->
            alternativesContainer.addView(button("Details zu Stopp ${index + 1}") {
                showStationDetails(stop, allowAlternative = false)
            })
            alternativesContainer.addView(button("Notiz / Bewertung zu Stopp ${index + 1}") {
                showStationNoteEditor(stop)
            })
            if (stop.alternative != null) {
                alternativesContainer.addView(button("Alternative zu Stopp ${index + 1} wechseln") {
                    selectAlternative(index)
                })
            }
        }
    }

    private fun selectAlternative(index: Int) {
        val alternative = plannedStops.getOrNull(index)?.alternative ?: return
        if (replacePlannedStop(index, alternative)) {
            statusText.text = "Ausgewählt: ${alternative.name} (Stopp ${index + 1})"
        }
    }

    private fun replacePlannedStop(index: Int, replacement: PlannedChargingStop): Boolean {
        val current = plannedStops.getOrNull(index) ?: return false
        val previousSelected = current.copy(alternative = null)
        plannedStops = plannedStops.toMutableList().also {
            it[index] = replacement.copy(
                alternative = previousSelected,
                isDestinationStop = current.isDestinationStop
            )
        }
        recalculatePlannedStopMetrics()
        renderPlannedStops()
        return true
    }

    private fun recalculatePlannedStopMetrics() {
        val currentRangeKm = rangeCalculator.calculateUsableRangeKm(socPercent, correctionFactor)
        val fullChargeRangeKm = rangeCalculator.calculateUsableRangeKm(100.0, correctionFactor)
        var legStartKm = 0.0
        var rangeAtLegStartKm = currentRangeKm
        plannedStops = plannedStops.map { stop ->
            val legDistanceKm = stop.routePositionKm - legStartKm
            val updated = stop.copy(
                legDistanceKm = legDistanceKm,
                rangeAtLegStartKm = rangeAtLegStartKm,
                rangeAfterLegKm = rangeAtLegStartKm - legDistanceKm
            )
            legStartKm = stop.routePositionKm
            rangeAtLegStartKm = fullChargeRangeKm
            updated
        }
    }

    private fun openRouteWithChargingStops() {
        if (plannedStops.isEmpty()) {
            statusText.text = "Bitte zuerst Ladestopps planen"
            return
        }
        val destination = destinationLocation
        if (destination == null) {
            statusText.text = "Ziel für die Route nötig"
            return
        }
        val origin = currentLocation?.let { "${it.latitude},${it.longitude}" }
        val waypoints = plannedStops.map { "${it.location.latitude},${it.location.longitude}" }
        val uri = buildDirectionsUri(
            origin,
            "${destination.latitude},${destination.longitude}",
            waypoints
        )
        val opened = startMapsIntent(uri)
        if (!opened) {
            val firstStop = plannedStops.first()
            val fallback = Uri.parse(
                "geo:${firstStop.location.latitude},${firstStop.location.longitude}?q=${firstStop.location.latitude},${firstStop.location.longitude}(${Uri.encode(firstStop.name)})"
            )
            startMapsIntent(fallback)
        }
    }

    private fun buildDirectionsUri(
        origin: String?,
        destination: String,
        waypoints: List<String> = emptyList()
    ): Uri {
        val builder = Uri.parse("https://www.google.com/maps/dir/").buildUpon()
            .appendQueryParameter("api", "1")
            .appendQueryParameter("destination", destination)
            .appendQueryParameter("travelmode", "driving")
            .appendQueryParameter("dir_action", "navigate")
        if (origin != null) {
            builder.appendQueryParameter("origin", origin)
        }
        if (waypoints.isNotEmpty()) {
            builder.appendQueryParameter("waypoints", waypoints.joinToString("|"))
        }
        return builder.build()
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

    private fun showSocCorrectionDialog() {
        val seekBar = SeekBar(this).apply {
            max = 100
            progress = socPercent.toInt()
        }
        AlertDialog.Builder(this)
            .setTitle("Ladestand am Stopp korrigieren")
            .setView(seekBar)
            .setPositiveButton("Speichern und neu planen") { _, _ ->
                socPercent = seekBar.progress.toDouble()
                updateEvStatus()
                planChargingStops()
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun requiredSocForDistance(distanceKm: Double): Double {
        val consumptionPerKm = vehicleConfig.baseConsumptionKWh100 * correctionFactor / 100.0
        val requiredEnergyKWh = distanceKm.coerceAtLeast(0.0) * consumptionPerKm
        val requiredSoc = vehicleConfig.safetyBufferPercent +
            requiredEnergyKWh / vehicleConfig.batteryCapacityKWh * 100.0
        return requiredSoc.coerceIn(0.0, 100.0)
    }

    private fun paymentInfo(stop: PlannedChargingStop): String {
        val parts = mutableListOf<String>()
        if (stop.paymentEC) parts += "EC"
        if (stop.paymentCreditCard) parts += "Kreditkarte"
        if (stop.paymentDebitCard) parts += "Debitkarte"
        if (stop.paymentContactless) parts += "kontaktlos"
        if (stop.paymentQR) parts += "QR-Code"
        if (stop.paymentApplePay) parts += "Apple Pay"
        if (stop.paymentGooglePay) parts += "Google Pay"
        if (stop.paymentPayPal) parts += "PayPal"
        if (stop.paymentCash) parts += "Bar"
        if (stop.paymentSMS) parts += "SMS"
        if (stop.paymentRFID) parts += "RFID"
        if (stop.isLidl && parts.isEmpty()) return "Lidl: App oder Kartenterminal vor Ort prüfen"
        if (stop.isJet && parts.isEmpty()) return "Jet: Kartenterminal vorausgesetzt"
        if (parts.isEmpty()) {
            return when {
                stop.isGuaranteedCardPaymentProvider -> "Kartenterminal laut Anbieterinfo"
                stop.isCardPaymentProviderWithHint -> "Kartenterminal vor Ort prüfen (Anbieterinfo)"
                else -> "Zahlung: unbekannt"
            }
        }
        return "Zahlung: ${parts.joinToString(", ")}"
    }

    private fun hasLocationPermission(): Boolean {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    private fun startLocationUpdates() {
        if (!hasLocationPermission()) return
        try {
            locationManager.removeUpdates(locationListener)
            for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                runCatching { locationManager.getLastKnownLocation(provider) }
                    .getOrNull()
                    ?.let { locationListener.onLocationChanged(it) }
            }
            var requested = false
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) &&
                checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            ) {
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 5000L, 10f, locationListener)
                requested = true
            }
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000L, 10f, locationListener)
                requested = true
            }
            if (!requested) {
                gpsText.text = "Kein Standortprovider verfügbar – GPS und Netzwerk prüfen"
            }
        } catch (e: SecurityException) {
            gpsText.text = "Standortzugriff nicht verfügbar"
        } catch (e: IllegalArgumentException) {
            gpsText.text = "Standortprovider nicht verfügbar"
        }
    }

    private fun textView(text: String, size: Float): TextView = TextView(this).apply {
        this.text = text
        textSize = size
        setPadding(0, 12, 0, 12)
    }

    private fun button(text: CharSequence, onClick: () -> Unit): Button = Button(this).apply {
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
