package de.evnav.spring

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot

private val BUDGET_OPERATOR_REGEX = Regex("\\b(lidl|jet)\\b", RegexOption.IGNORE_CASE)
private val JET_REGEX = Regex("\\bjet\\b", RegexOption.IGNORE_CASE)

enum class PaymentProvider {
    ARAL_PULSE,
    TOTAL_ENERGIES,
    EON_DRIVE,
    SHELL_RECHARGE,
    ELECTRA,
    ENBW,
    IONITY,
    ALLEGO,
    OTHER
}

private fun detectPaymentProvider(vararg values: String?): PaymentProvider {
    val text = values.filterNotNull().joinToString(" ").lowercase()
    return when {
        text.contains("aral") -> PaymentProvider.ARAL_PULSE
        text.contains("totalenergies") || text.contains("total energies") -> PaymentProvider.TOTAL_ENERGIES
        text.contains("e.on") || text.contains("eon drive") || text.contains("edri") -> PaymentProvider.EON_DRIVE
        text.contains("shell") -> PaymentProvider.SHELL_RECHARGE
        text.contains("electra") -> PaymentProvider.ELECTRA
        text.contains("enbw") -> PaymentProvider.ENBW
        text.contains("ionity") -> PaymentProvider.IONITY
        text.contains("allego") -> PaymentProvider.ALLEGO
        else -> PaymentProvider.OTHER
    }
}

data class PlannedChargingStop(
    val id: String,
    val name: String,
    val location: GeoPoint,
    val routePositionKm: Double,
    val detourFromRouteKm: Double,
    val legDistanceKm: Double = 0.0,
    val rangeAtLegStartKm: Double = 0.0,
    val rangeAfterLegKm: Double = 0.0,
    val capacity: Int? = null,
    val isCCS: Boolean = false,
    val dcPowerKW: Double? = null,
    val acPowerKW: Double? = null,
    val isPublic: Boolean = true,
    val hasChaDeMo: Boolean = false,
    val hasType2: Boolean = false,
    val isLidl: Boolean = false,
    val isJet: Boolean = false,
    val paymentProvider: PaymentProvider = PaymentProvider.OTHER,
    val pricePriority: Boolean = false,
    val paymentEC: Boolean = false,
    val paymentCreditCard: Boolean = false,
    val paymentContactless: Boolean = false,
    val alternative: PlannedChargingStop? = null,
    val isDestinationStop: Boolean = false,
    val operator: String = "",
    val brand: String = "",
    val access: String? = null,
    val paymentDebitCard: Boolean = false,
    val paymentQR: Boolean = false,
    val paymentApplePay: Boolean = false,
    val paymentGooglePay: Boolean = false,
    val paymentPayPal: Boolean = false,
    val paymentCash: Boolean = false,
    val paymentSMS: Boolean = false,
    val paymentRFID: Boolean = false
) {
    val hasCardTerminal: Boolean
        get() = paymentEC || paymentCreditCard || paymentDebitCard || paymentContactless

    val isGuaranteedCardPaymentProvider: Boolean
        get() = when (paymentProvider) {
            PaymentProvider.ARAL_PULSE,
            PaymentProvider.TOTAL_ENERGIES,
            PaymentProvider.ELECTRA -> true
            PaymentProvider.EON_DRIVE -> isCCS && dcPowerKW != null && dcPowerKW >= 50.0
            else -> false
        }

    val isCardPaymentProviderWithHint: Boolean
        get() = when (paymentProvider) {
            PaymentProvider.EON_DRIVE,
            PaymentProvider.SHELL_RECHARGE,
            PaymentProvider.ENBW,
            PaymentProvider.IONITY,
            PaymentProvider.ALLEGO -> true
            else -> false
        }
}

data class ChargingPlan(
    val stops: List<PlannedChargingStop>,
    val routeDistanceKm: Double,
    val isFallback: Boolean = false
)

data class RouteBrandStationResult(
    val stations: List<PlannedChargingStop>,
    val routeCoordinates: List<GeoPoint>,
    val routeDistanceKm: Double
)

class ChargingPlanningException(message: String) : Exception(message)

private data class RouteGeometry(
    val distanceKm: Double,
    val coordinates: List<GeoPoint>
)

class ChargingPlanner(private val vehicleConfig: VehicleConfig = VehicleConfig()) {
    private val rangeCalculator = RangeCalculator(vehicleConfig)
    private var requestCount = 0
    private val stationCache = mutableMapOf<String, List<PlannedChargingStop>>()
    private var routeCacheKey: String? = null
    private var routeCache: RouteGeometry? = null

    suspend fun findChargingPlan(
        start: GeoPoint,
        destination: GeoPoint,
        socPercent: Double,
        correctionFactor: Double,
        includeDestinationStop: Boolean = false
    ): ChargingPlan? {
        val plan = findChargingPlanBase(start, destination, socPercent, correctionFactor) ?: return null
        return if (includeDestinationStop) {
            addDestinationProximateStop(plan, start, destination, socPercent, correctionFactor)
        } else {
            plan
        }
    }

    suspend fun findBrandStationsAlongRoute(
        start: GeoPoint,
        destination: GeoPoint
    ): RouteBrandStationResult = withContext(Dispatchers.IO) {
        val route = fetchRouteCached(start, destination)
            ?: throw ChargingPlanningException("Route konnte nicht berechnet werden. Bitte später erneut versuchen.")
        if (route.distanceKm <= 0.0 || route.coordinates.size < 2) {
            throw ChargingPlanningException("Route ist ungültig.")
        }
        val searchDistances = mutableListOf<Double>()
        var searchDistance = 0.0
        while (searchDistance < route.distanceKm) {
            searchDistances += searchDistance
            searchDistance += ROUTE_LIST_STEP_KM
        }
        searchDistances += route.distanceKm
        val distinctSearchDistances = searchDistances.distinct()
        val stationsById = mutableMapOf<String, PlannedChargingStop>()
        var failedSearches = 0
        for (distance in distinctSearchDistances) {
            val center = pointAtDistance(route.coordinates, distance)
            val stations = try {
                searchChargingStationsAround(center, ROUTE_LIST_RADIUS_KM)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failedSearches += 1
                emptyList()
            }
            stations.forEach { station -> stationsById[station.id] = station }
        }
        if (failedSearches == distinctSearchDistances.size) {
            throw ChargingPlanningException("Ladestationssuche derzeit nicht erreichbar. Bitte später erneut versuchen.")
        }
        val brandStations = stationsById.values
            .filter { it.isJet || it.isLidl }
            .map { station ->
                val projection = projectOnRoute(station.location, route.coordinates)
                station.copy(
                    routePositionKm = projection.first,
                    detourFromRouteKm = projection.second
                )
            }
            .filter {
                it.detourFromRouteKm <= ROUTE_LIST_MAX_DETOUR_KM &&
                    it.routePositionKm in 0.0..route.distanceKm
            }
            .sortedBy { it.routePositionKm }
            .take(ROUTE_LIST_MAX_RESULTS)
        RouteBrandStationResult(
            stations = brandStations,
            routeCoordinates = route.coordinates,
            routeDistanceKm = route.distanceKm
        )
    }

    fun suitableAlternativeStopIndices(
        station: PlannedChargingStop,
        plannedStops: List<PlannedChargingStop>,
        routeDistanceKm: Double,
        socPercent: Double,
        correctionFactor: Double
    ): List<Int> {
        val currentRangeKm = rangeCalculator.calculateUsableRangeKm(socPercent, correctionFactor)
        val fullChargeRangeKm = rangeCalculator.calculateUsableRangeKm(100.0, correctionFactor)
        val paymentCompatible = station.hasCardTerminal || station.isLidl || station.isJet ||
            station.isGuaranteedCardPaymentProvider || station.isCardPaymentProviderWithHint
        if (!paymentCompatible || selectPool(listOf(station)).isEmpty()) return emptyList()
        return plannedStops.indices.filter { index ->
            val previousStop = plannedStops.getOrNull(index - 1)
            val nextStop = plannedStops.getOrNull(index + 1)
            val currentStop = plannedStops[index]
            val legStartKm = previousStop?.routePositionKm ?: 0.0
            val rangeAtLegStartKm = previousStop?.rangeAtLegStartKm?.takeIf { it > 0.0 } ?: currentRangeKm
            val nextRoutePositionKm = nextStop?.routePositionKm ?: routeDistanceKm
            val requiredDistanceAfterStopKm = if (nextStop == null) {
                routeDistanceKm + ARRIVAL_RESERVE_KM
            } else {
                nextRoutePositionKm
            }
            val minimumDistanceToNextStop = if (nextStop == null && currentStop.isDestinationStop) {
                0.0
            } else {
                MIN_STOP_DISTANCE_KM
            }
            station.id !in plannedStops.map { it.id } &&
                station.routePositionKm > legStartKm + MIN_STOP_DISTANCE_KM &&
                station.routePositionKm <= nextRoutePositionKm - minimumDistanceToNextStop &&
                station.routePositionKm - legStartKm <= rangeAtLegStartKm - LEG_RESERVE_KM &&
                requiredDistanceAfterStopKm - station.routePositionKm <= fullChargeRangeKm - LEG_RESERVE_KM &&
                station.detourFromRouteKm <= FALLBACK_MAX_DETOUR_KM
        }
    }

    private suspend fun findChargingPlanBase(
        start: GeoPoint,
        destination: GeoPoint,
        socPercent: Double,
        correctionFactor: Double
    ): ChargingPlan? {
        val initialPlan = findChargingPlanInternal(start, destination, socPercent, correctionFactor, 0.0)
        if (initialPlan != null && !initialPlan.isFallback && !isDistributionPoor(initialPlan)) return initialPlan
        val lookaheadPlans = mutableListOf<ChargingPlan>()
        for (offset in listOf(10.0, 20.0, 30.0, 40.0)) {
            val plan = findChargingPlanInternal(start, destination, socPercent, correctionFactor, offset)
            if (plan != null && !plan.isFallback) lookaheadPlans += plan
        }
        val candidates = lookaheadPlans + listOfNotNull(initialPlan?.takeIf { !it.isFallback })
        val best = candidates.minByOrNull { planQuality(it) }
        if (best != null) return best
        if (initialPlan != null) return initialPlan
        throw ChargingPlanningException("Keine geeignete Ladestoppplanung mit Kartenterminal oder zugelassenen Anbietern gefunden.")
    }

    private suspend fun findChargingPlanInternal(
        start: GeoPoint,
        destination: GeoPoint,
        socPercent: Double,
        correctionFactor: Double,
        firstStopOffsetKm: Double
    ): ChargingPlan? = withContext(Dispatchers.IO) {
        val straightDistanceKm = distanceKm(start, destination)
        if (straightDistanceKm <= 0.0) {
            throw ChargingPlanningException("Start und Ziel sind identisch oder ungültig.")
        }
        val route = fetchRouteCached(start, destination)
        val routeDistanceKm = route?.distanceKm ?: straightDistanceKm * ROUTE_FACTOR
        val routeCoordinates = route?.coordinates ?: listOf(start, destination)
        val requiredDistanceKm = routeDistanceKm + ARRIVAL_RESERVE_KM
        val currentRangeKm = rangeCalculator.calculateUsableRangeKm(socPercent, correctionFactor)
        val fullChargeRangeKm = rangeCalculator.calculateUsableRangeKm(100.0, correctionFactor)
        if (currentRangeKm >= requiredDistanceKm) {
            return@withContext ChargingPlan(emptyList(), routeDistanceKm)
        }
        if (currentRangeKm <= LEG_RESERVE_KM) {
            throw ChargingPlanningException("Die aktuelle Reichweite ist zu gering für die erste Etappe.")
        }
        if (fullChargeRangeKm <= LEG_RESERVE_KM + MIN_LEG_KM) {
            throw ChargingPlanningException("Die Reichweite nach dem Laden ist für die Etappenplanung zu gering.")
        }
        val selected = mutableListOf<PlannedChargingStop>()
        val usedIds = mutableSetOf<String>()
        var legStartKm = 0.0
        var rangeAtLegStartKm = currentRangeKm
        var remainingKm = requiredDistanceKm
        while (remainingKm > rangeAtLegStartKm && selected.size < MAX_STOPS) {
            val maxLegKm = rangeAtLegStartKm - LEG_RESERVE_KM
            val baseTargetKm = legStartKm + maxLegKm.coerceAtLeast(MIN_LEG_KM)
            val targetKm = if (selected.isEmpty()) {
                (baseTargetKm - firstStopOffsetKm).coerceAtLeast(legStartKm + MIN_STOP_DISTANCE_KM)
            } else {
                baseTargetKm
            }
            var candidate: PlannedChargingStop? = null
            for (offset in listOf(0.0, 10.0, 20.0, 30.0, 40.0)) {
                val adjustedTargetKm = (targetKm - offset).coerceAtLeast(legStartKm + MIN_STOP_DISTANCE_KM)
                candidate = findCandidate(
                    routeCoordinates = routeCoordinates,
                    routeDistanceKm = routeDistanceKm,
                    targetKm = adjustedTargetKm,
                    legStartKm = legStartKm,
                    maxLegKm = maxLegKm,
                    usedIds = usedIds
                )
                if (candidate != null) break
            }
            candidate = candidate ?: findCandidate(
                routeCoordinates = routeCoordinates,
                routeDistanceKm = routeDistanceKm,
                targetKm = targetKm,
                legStartKm = legStartKm,
                maxLegKm = maxLegKm,
                usedIds = usedIds,
                searchRadiusKm = LARGE_SEARCH_RADIUS_KM,
                maxDetourKm = FALLBACK_MAX_DETOUR_KM
            ) ?: break
            val legDistanceKm = candidate.routePositionKm - legStartKm
            selected += candidate.copy(
                legDistanceKm = legDistanceKm,
                rangeAtLegStartKm = rangeAtLegStartKm,
                rangeAfterLegKm = rangeAtLegStartKm - legDistanceKm
            )
            usedIds += candidate.id
            legStartKm = candidate.routePositionKm
            rangeAtLegStartKm = fullChargeRangeKm
            remainingKm = requiredDistanceKm - legStartKm
        }
        if (remainingKm > rangeAtLegStartKm) {
            return@withContext findFallbackPlan(start, destination, routeDistanceKm, routeCoordinates)
        }
        ChargingPlan(selected, routeDistanceKm)
    }

    private suspend fun addDestinationProximateStop(
        plan: ChargingPlan,
        start: GeoPoint,
        destination: GeoPoint,
        socPercent: Double,
        correctionFactor: Double
    ): ChargingPlan = withContext(Dispatchers.IO) {
        if (plan.isFallback) return@withContext plan
        val route = fetchRouteCached(start, destination) ?: return@withContext plan
        val lastStop = plan.stops.lastOrNull()
        if (lastStop != null && distanceKm(lastStop.location, destination) <= DESTINATION_STOP_RADIUS_KM) {
            return@withContext plan
        }
        val routeDistanceKm = plan.routeDistanceKm
        val legStartKm = lastStop?.routePositionKm ?: 0.0
        val fullChargeRangeKm = rangeCalculator.calculateUsableRangeKm(100.0, correctionFactor)
        val rangeAtLegStartKm = if (lastStop == null) {
            rangeCalculator.calculateUsableRangeKm(socPercent, correctionFactor)
        } else {
            fullChargeRangeKm
        }
        val usedIds = plan.stops.mapTo(mutableSetOf()) { it.id }
        val stations = searchChargingStationsAround(destination, DESTINATION_STOP_RADIUS_KM)
        val candidates = stations.map { station ->
            val projection = projectOnRoute(station.location, route.coordinates)
            station.copy(
                routePositionKm = projection.first,
                detourFromRouteKm = projection.second
            )
        }.filter { candidate ->
            candidate.id !in usedIds &&
                distanceKm(candidate.location, destination) <= DESTINATION_STOP_RADIUS_KM &&
                candidate.detourFromRouteKm <= MAX_DETOUR_KM &&
                candidate.routePositionKm > legStartKm + MIN_STOP_DISTANCE_KM &&
                candidate.routePositionKm - legStartKm <= rangeAtLegStartKm - LEG_RESERVE_KM &&
                candidate.routePositionKm <= routeDistanceKm &&
                routeDistanceKm - candidate.routePositionKm <= fullChargeRangeKm - LEG_RESERVE_KM
        }
        val sorted = selectPool(candidates).sortedWith(
            compareBy<PlannedChargingStop> { distanceKm(it.location, destination) }
                .thenBy { candidateScore(it, routeDistanceKm) }
        )
        val recommended = sorted.firstOrNull() ?: return@withContext plan
        val alternative = sorted.getOrNull(1)?.copy(isDestinationStop = true)
        val legDistanceKm = recommended.routePositionKm - legStartKm
        val destinationStop = recommended.copy(
            legDistanceKm = legDistanceKm,
            rangeAtLegStartKm = rangeAtLegStartKm,
            rangeAfterLegKm = rangeAtLegStartKm - legDistanceKm,
            alternative = alternative,
            isDestinationStop = true
        )
        plan.copy(stops = plan.stops + destinationStop)
    }

    private suspend fun fetchRouteCached(start: GeoPoint, destination: GeoPoint): RouteGeometry? {
        val key = "$start,$destination"
        if (routeCacheKey == key) return routeCache
        val route = fetchRoute(start, destination)
        routeCacheKey = key
        routeCache = route
        return route
    }

    private fun planQuality(plan: ChargingPlan): Double {
        val totalDetourKm = plan.stops.sumOf { it.detourFromRouteKm }
        val legVariance = if (plan.stops.size > 1) {
            val legs = plan.stops.map { it.legDistanceKm }
            val mean = legs.average()
            legs.sumOf { (it - mean) * (it - mean) } / legs.size
        } else {
            0.0
        }
        return plan.stops.size * 100.0 + totalDetourKm * 5.0 + legVariance * 0.1
    }

    private fun isDistributionPoor(plan: ChargingPlan): Boolean {
        if (plan.stops.isEmpty()) return false
        if (plan.stops.size == 1 && plan.routeDistanceKm > 150.0) return true
        val legs = plan.stops.map { it.legDistanceKm } +
            (plan.routeDistanceKm - plan.stops.last().routePositionKm)
        val mean = legs.average()
        val variance = legs.sumOf { (it - mean) * (it - mean) } / legs.size
        return variance > 2500.0
    }

    private suspend fun fetchRoute(start: GeoPoint, destination: GeoPoint): RouteGeometry? =
        withContext(Dispatchers.IO) {
            val url = "https://router.project-osrm.org/route/v1/driving/" +
                "${start.longitude},${start.latitude};${destination.longitude},${destination.latitude}" +
                "?overview=simplified&geometries=geojson&steps=false"
            val connection = URL(url).openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "GET"
                connection.connectTimeout = 15000
                connection.readTimeout = 15000
                connection.setRequestProperty("User-Agent", "EVNavPrototype/1.0")
                connection.setRequestProperty("Accept", "application/json")
                val response = connection.inputStream.bufferedReader().use { it.readText() }
                val root = JSONObject(response)
                if (root.optString("code") != "Ok") return@withContext null
                val routes = root.getJSONArray("routes")
                if (routes.length() == 0) return@withContext null
                val route = routes.getJSONObject(0)
                val distanceKm = route.getDouble("distance") / 1000.0
                val coordinatesArray = route.getJSONObject("geometry").getJSONArray("coordinates")
                val coordinates = (0 until coordinatesArray.length()).mapNotNull { index ->
                    val point = coordinatesArray.getJSONArray(index)
                    val longitude = point.optDouble(0, Double.NaN)
                    val latitude = point.optDouble(1, Double.NaN)
                    if (latitude.isNaN() || longitude.isNaN()) {
                        null
                    } else {
                        GeoPoint(latitude, longitude)
                    }
                }
                if (coordinates.size < 2) null else RouteGeometry(distanceKm, coordinates)
            } catch (e: IOException) {
                null
            } catch (e: JSONException) {
                null
            } finally {
                connection.disconnect()
            }
        }

    private suspend fun findFallbackPlan(
        start: GeoPoint,
        destination: GeoPoint,
        routeDistanceKm: Double,
        routeCoordinates: List<GeoPoint>
    ): ChargingPlan? {
        val center = pointAtDistance(routeCoordinates, routeDistanceKm / 2.0)
        val fallbackStations = searchChargingStationsAround(center, LARGE_SEARCH_RADIUS_KM)
        val pool = selectPool(fallbackStations)
        val best = pool.minByOrNull {
            distanceKm(it.location, center) - capacityBonus(it) - priceBonus(it) - paymentBonus(it)
        } ?: return null
        return ChargingPlan(
            stops = listOf(
                best.copy(
                    routePositionKm = routeDistanceKm / 2.0,
                    detourFromRouteKm = distanceKm(best.location, center),
                    legDistanceKm = routeDistanceKm / 2.0,
                    rangeAtLegStartKm = 0.0,
                    rangeAfterLegKm = 0.0
                )
            ),
            routeDistanceKm = routeDistanceKm,
            isFallback = true
        )
    }

    private suspend fun findCandidate(
        routeCoordinates: List<GeoPoint>,
        routeDistanceKm: Double,
        targetKm: Double,
        legStartKm: Double,
        maxLegKm: Double,
        usedIds: Set<String>,
        searchRadiusKm: Double = SEARCH_RADIUS_KM,
        maxDetourKm: Double = MAX_DETOUR_KM
    ): PlannedChargingStop? {
        val center = pointAtDistance(routeCoordinates, targetKm)
        val fallbackStations = searchChargingStationsAround(center, searchRadiusKm)
        val candidates = fallbackStations
            .map { station ->
                val projection = projectOnRoute(station.location, routeCoordinates)
                station.copy(
                    routePositionKm = projection.first,
                    detourFromRouteKm = projection.second
                )
            }
            .filter {
                it.id !in usedIds &&
                it.detourFromRouteKm <= maxDetourKm &&
                it.routePositionKm > legStartKm + MIN_STOP_DISTANCE_KM &&
                it.routePositionKm - legStartKm <= maxLegKm &&
                it.routePositionKm <= routeDistanceKm
            }
        val pool = selectPool(candidates)
        val sorted = pool.sortedBy { candidateScore(it, targetKm) }
        val recommended = sorted.firstOrNull() ?: return null
        val alternative = sorted.getOrNull(1)
        return recommended.copy(alternative = alternative)
    }

    private suspend fun searchChargingStationsAround(
        center: GeoPoint,
        radiusKm: Double
    ): List<PlannedChargingStop> {
        val cacheKey = "$center,$radiusKm"
        stationCache[cacheKey]?.let { return it }
        if (requestCount > 0) delay(REQUEST_DELAY_MS)
        requestCount += 1
        val overpassStations = try {
            searchOverpass(center, radiusKm)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (overpassStations != null && overpassStations.isNotEmpty()) {
            stationCache[cacheKey] = overpassStations
            return overpassStations
        }
        return try {
            val nominatimStations = searchNominatim(center, radiusKm)
            stationCache[cacheKey] = nominatimStations
            nominatimStations
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ChargingPlanningException(
                "Ladestationssuche derzeit nicht erreichbar. Bitte später erneut versuchen."
            )
        }
    }

    private fun searchOverpass(center: GeoPoint, radiusKm: Double): List<PlannedChargingStop> {
        val endpoints = listOf(
            "https://overpass-api.de/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter"
        )
        var lastError: Exception? = null
        for (endpoint in endpoints) {
            try {
                return overpassRequest(endpoint, center, radiusKm)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IOException("Overpass nicht erreichbar")
    }

    private fun overpassRequest(
        endpoint: String,
        center: GeoPoint,
        radiusKm: Double
    ): List<PlannedChargingStop> {
        val margin = (radiusKm / 111.0).coerceIn(0.05, 2.0)
        val south = center.latitude - margin
        val west = center.longitude - margin
        val north = center.latitude + margin
        val east = center.longitude + margin
        val overpassQuery = """
            [out:json][timeout:25];
            (
              node["amenity"="charging_station"]($south,$west,$north,$east);
              way["amenity"="charging_station"]($south,$west,$north,$east);
              relation["amenity"="charging_station"]($south,$west,$north,$east);
            );
            out tags center;
        """.trimIndent()
        val connection = URL(endpoint).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = 10000
            connection.readTimeout = 20000
            connection.setRequestProperty("User-Agent", "EVNavPrototype/1.0")
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            val body = "data=${URLEncoder.encode(overpassQuery, "UTF-8")}"
            connection.outputStream.use { it.write(body.toByteArray()) }
            val response = connection.inputStream.bufferedReader().use { it.readText() }
            val root = JSONObject(response)
            val elements = root.getJSONArray("elements")
            val stations = (0 until elements.length()).mapNotNull { index ->
                val element = elements.getJSONObject(index)
                val tags = element.optJSONObject("tags") ?: return@mapNotNull null
                if (tags.optString("amenity") != "charging_station") return@mapNotNull null
                val centerObject = element.optJSONObject("center")
                val latitude = if (element.has("lat")) {
                    element.optDouble("lat", Double.NaN)
                } else {
                    centerObject?.optDouble("lat", Double.NaN) ?: Double.NaN
                }
                val longitude = if (element.has("lon")) {
                    element.optDouble("lon", Double.NaN)
                } else {
                    centerObject?.optDouble("lon", Double.NaN) ?: Double.NaN
                }
                if (latitude.isNaN() || longitude.isNaN()) return@mapNotNull null
                plannedChargingStopFromOsmTags(
                    latitude = latitude,
                    longitude = longitude,
                    tags = tags
                )
            }
            stations.sortedBy { distanceKm(it.location, center) }.take(200)
        } finally {
            connection.disconnect()
        }
    }

    private fun searchNominatim(center: GeoPoint, radiusKm: Double): List<PlannedChargingStop> {
        val margin = (radiusKm / 111.0).coerceIn(0.05, 2.0)
        val viewbox = listOf(
            center.longitude - margin,
            center.latitude + margin,
            center.longitude + margin,
            center.latitude - margin
        ).joinToString(",")
        val parameters = listOf(
            "q" to "charging station",
            "format" to "jsonv2",
            "extratags" to "1",
            "viewbox" to viewbox,
            "bounded" to "1",
            "limit" to "50"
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
            val stations = (0 until array.length()).mapNotNull { index ->
                val element = array.getJSONObject(index)
                if (element.optString("type") != "charging_station") return@mapNotNull null
                val latitude = element.optString("lat").toDoubleOrNull() ?: return@mapNotNull null
                val longitude = element.optString("lon").toDoubleOrNull() ?: return@mapNotNull null
                val displayName = element.optString("display_name")
                val name = element.optString("name").ifEmpty {
                    displayName.substringBefore(',').ifEmpty { "Ladesäule" }
                }
                val extras = element.optJSONObject("extratags")
                val capacity = extras?.optString("capacity")?.toIntOrNull()
                val isCCS = extras?.let {
                    it.has("socket:type2_combo") && it.optString("socket:type2_combo") != "0"
                } == true
                val dcPowerKW = parsePower(extras?.optString("socket:type2_combo:output"))
                val acPowerKW = parsePower(extras?.optString("socket:type2:output"))
                val access = extras?.optString("access")
                val isPublic = access == null || access !in listOf("customers", "private", "no")
                val hasChaDeMo = extras?.has("socket:chademo") == true
                val hasType2 = extras?.has("socket:type2") == true
                val operator = extras?.optString("operator").orEmpty()
                val brand = extras?.optString("brand").orEmpty()
                val isLidl = listOf(operator, brand, name, displayName).any { it.contains("lidl", ignoreCase = true) }
                val isJet = listOf(operator, brand, name, displayName).any { JET_REGEX.containsMatchIn(it) }
                val paymentProvider = detectPaymentProvider(operator, brand, name, displayName)
                val pricePriority = BUDGET_OPERATOR_REGEX.containsMatchIn(
                    listOf(operator, brand, name, displayName).joinToString(" ")
                )
                val paymentEC = parseYesAny(extras, "payment:ec", "payment:girocard")
                val paymentCreditCard = parseYesAny(extras, "payment:credit_card", "payment:credit_cards")
                val paymentDebitCard = parseYesAny(extras, "payment:debit_card", "payment:debit_cards")
                val paymentContactless = parseYesAny(extras, "payment:contactless")
                val paymentQR = parseYesAny(extras, "payment:qr", "payment:qr_code")
                val paymentApplePay = parseYesAny(extras, "payment:apple_pay", "payment:applepay")
                val paymentGooglePay = parseYesAny(extras, "payment:google_pay", "payment:googlepay")
                val paymentPayPal = parseYesAny(extras, "payment:paypal")
                val paymentCash = parseYesAny(extras, "payment:cash")
                val paymentSMS = parseYesAny(extras, "payment:sms")
                val paymentRFID = parseYesAny(extras, "payment:rfid")
                PlannedChargingStop(
                    id = "$latitude,$longitude",
                    name = name,
                    location = GeoPoint(latitude, longitude),
                    routePositionKm = 0.0,
                    detourFromRouteKm = 0.0,
                    capacity = capacity,
                    isCCS = isCCS,
                    dcPowerKW = dcPowerKW,
                    acPowerKW = acPowerKW,
                    isPublic = isPublic,
                    hasChaDeMo = hasChaDeMo,
                    hasType2 = hasType2,
                    isLidl = isLidl,
                    isJet = isJet,
                    paymentProvider = paymentProvider,
                    pricePriority = pricePriority,
                    paymentEC = paymentEC,
                    paymentCreditCard = paymentCreditCard,
                    paymentContactless = paymentContactless,
                    operator = operator,
                    brand = brand,
                    access = access,
                    paymentDebitCard = paymentDebitCard,
                    paymentQR = paymentQR,
                    paymentApplePay = paymentApplePay,
                    paymentGooglePay = paymentGooglePay,
                    paymentPayPal = paymentPayPal,
                    paymentCash = paymentCash,
                    paymentSMS = paymentSMS,
                    paymentRFID = paymentRFID
                )
            }
            stations.sortedBy { distanceKm(it.location, center) }.take(200)
        } finally {
            connection.disconnect()
        }
    }

    private fun plannedChargingStopFromOsmTags(
        latitude: Double,
        longitude: Double,
        tags: JSONObject
    ): PlannedChargingStop {
        val name = tags.optString("name").ifEmpty {
            tags.optString("operator").ifEmpty { "Ladesäule" }
        }
        val capacity = tags.optString("capacity").toIntOrNull()
        val isCCS = tags.has("socket:type2_combo") && tags.optString("socket:type2_combo") != "0"
        val dcPowerKW = parsePower(tags.optString("socket:type2_combo:output"))
        val acPowerKW = parsePower(tags.optString("socket:type2:output"))
        val access = tags.optString("access").takeIf { it.isNotBlank() }
        val isPublic = access == null || access !in listOf("customers", "private", "no")
        val hasChaDeMo = tags.has("socket:chademo")
        val hasType2 = tags.has("socket:type2")
        val operator = tags.optString("operator")
        val brand = tags.optString("brand")
        val isLidl = listOf(operator, brand, name).any { it.contains("lidl", ignoreCase = true) }
        val isJet = listOf(operator, brand, name).any { JET_REGEX.containsMatchIn(it) }
        val paymentProvider = detectPaymentProvider(operator, brand, name)
        val pricePriority = BUDGET_OPERATOR_REGEX.containsMatchIn(
            listOf(operator, brand, name).joinToString(" ")
        )
        val paymentEC = parseYesAny(tags, "payment:ec", "payment:girocard")
        val paymentCreditCard = parseYesAny(tags, "payment:credit_card", "payment:credit_cards")
        val paymentDebitCard = parseYesAny(tags, "payment:debit_card", "payment:debit_cards")
        val paymentContactless = parseYesAny(tags, "payment:contactless")
        val paymentQR = parseYesAny(tags, "payment:qr", "payment:qr_code")
        val paymentApplePay = parseYesAny(tags, "payment:apple_pay", "payment:applepay")
        val paymentGooglePay = parseYesAny(tags, "payment:google_pay", "payment:googlepay")
        val paymentPayPal = parseYesAny(tags, "payment:paypal")
        val paymentCash = parseYesAny(tags, "payment:cash")
        val paymentSMS = parseYesAny(tags, "payment:sms")
        val paymentRFID = parseYesAny(tags, "payment:rfid")
        return PlannedChargingStop(
            id = "$latitude,$longitude",
            name = name,
            location = GeoPoint(latitude, longitude),
            routePositionKm = 0.0,
            detourFromRouteKm = 0.0,
            capacity = capacity,
            isCCS = isCCS,
            dcPowerKW = dcPowerKW,
            acPowerKW = acPowerKW,
            isPublic = isPublic,
            hasChaDeMo = hasChaDeMo,
            hasType2 = hasType2,
            isLidl = isLidl,
            isJet = isJet,
            paymentProvider = paymentProvider,
            pricePriority = pricePriority,
            paymentEC = paymentEC,
            paymentCreditCard = paymentCreditCard,
            paymentContactless = paymentContactless,
            operator = operator,
            brand = brand,
            access = access,
            paymentDebitCard = paymentDebitCard,
            paymentQR = paymentQR,
            paymentApplePay = paymentApplePay,
            paymentGooglePay = paymentGooglePay,
            paymentPayPal = paymentPayPal,
            paymentCash = paymentCash,
            paymentSMS = paymentSMS,
            paymentRFID = paymentRFID
        )
    }

    private fun pointAtDistance(coordinates: List<GeoPoint>, distanceKm: Double): GeoPoint {
        if (coordinates.isEmpty()) return GeoPoint(0.0, 0.0)
        if (coordinates.size == 1) return coordinates.first()
        var remainingKm = distanceKm.coerceAtLeast(0.0)
        for (index in 0 until coordinates.size - 1) {
            val start = coordinates[index]
            val end = coordinates[index + 1]
            val segmentKm = distanceKm(start, end)
            if (segmentKm > 0.0 && remainingKm <= segmentKm) {
                val fraction = remainingKm / segmentKm
                return GeoPoint(
                    start.latitude + (end.latitude - start.latitude) * fraction,
                    start.longitude + (end.longitude - start.longitude) * fraction
                )
            }
            remainingKm -= segmentKm
        }
        return coordinates.last()
    }

    private fun projectOnRoute(station: GeoPoint, coordinates: List<GeoPoint>): Pair<Double, Double> {
        if (coordinates.size < 2) {
            val point = coordinates.firstOrNull() ?: station
            return 0.0 to distanceKm(station, point)
        }
        var bestDetourKm = Double.MAX_VALUE
        var bestRoutePositionKm = 0.0
        var cumulativeKm = 0.0
        for (index in 0 until coordinates.size - 1) {
            val start = coordinates[index]
            val end = coordinates[index + 1]
            val segmentKm = distanceKm(start, end)
            val projection = projectOnSegment(station, start, end)
            if (projection.second < bestDetourKm) {
                bestDetourKm = projection.second
                bestRoutePositionKm = cumulativeKm + projection.first * segmentKm
            }
            cumulativeKm += segmentKm
        }
        return bestRoutePositionKm to bestDetourKm
    }

    private fun projectOnSegment(station: GeoPoint, start: GeoPoint, end: GeoPoint): Pair<Double, Double> {
        val latRad = Math.toRadians(start.latitude)
        val dx = (end.longitude - start.longitude) * 111.32 * cos(latRad)
        val dy = (end.latitude - start.latitude) * 110.57
        val sx = (station.longitude - start.longitude) * 111.32 * cos(latRad)
        val sy = (station.latitude - start.latitude) * 110.57
        val lengthSq = dx * dx + dy * dy
        if (lengthSq == 0.0) return 0.0 to hypot(sx, sy)
        val t = ((sx * dx + sy * dy) / lengthSq).coerceIn(0.0, 1.0)
        return t to hypot(sx - t * dx, sy - t * dy)
    }

    private fun distanceKm(start: GeoPoint, end: GeoPoint): Double {
        val latRad = Math.toRadians(start.latitude)
        val dx = (end.longitude - start.longitude) * 111.32 * cos(latRad)
        val dy = (end.latitude - start.latitude) * 110.57
        return hypot(dx, dy)
    }

    private fun parseYes(value: String?): Boolean {
        return value != null && value.lowercase() in listOf("yes", "1", "true")
    }

    private fun parseYesAny(tags: JSONObject?, vararg keys: String): Boolean {
        return tags != null && keys.any { parseYes(tags.optString(it)) }
    }

    private fun parsePower(value: String?): Double? {
        if (value.isNullOrBlank()) return null
        val match = Regex("([0-9]+(?:[.,][0-9]+)?)").find(value) ?: return null
        return match.groupValues[1].replace(',', '.').toDoubleOrNull()
    }

    private fun selectPool(candidates: List<PlannedChargingStop>): List<PlannedChargingStop> {
        val paymentCompatible = candidates.filter {
            it.hasCardTerminal || it.isLidl || it.isJet ||
                it.isGuaranteedCardPaymentProvider || it.isCardPaymentProviderWithHint
        }
        if (paymentCompatible.isEmpty()) return emptyList()
        val fast = paymentCompatible.filter { isFastDC(it) }
        if (fast.isNotEmpty()) return fast
        val unknownDC = paymentCompatible.filter { it.isCCS && it.dcPowerKW == null }
        if (unknownDC.isNotEmpty()) return unknownDC
        val unknownConnector = paymentCompatible.filter { isConnectorUnknown(it) }
        if (unknownConnector.isNotEmpty()) return unknownConnector
        return paymentCompatible.filter { isExplicitAC(it) }
    }

    private fun candidateScore(station: PlannedChargingStop, targetKm: Double): Double {
        return station.detourFromRouteKm * DETOUR_WEIGHT +
            abs(station.routePositionKm - targetKm) -
            capacityBonus(station) -
            priceBonus(station) -
            paymentBonus(station)
    }

    private fun isFastDC(station: PlannedChargingStop): Boolean {
        return station.isCCS && station.dcPowerKW?.let { it >= MIN_FAST_DC_KW } == true
    }

    private fun isConnectorUnknown(station: PlannedChargingStop): Boolean {
        return !station.isCCS && !station.hasChaDeMo && !station.hasType2 && station.isPublic
    }

    private fun isExplicitAC(station: PlannedChargingStop): Boolean {
        return !station.isCCS && !station.hasChaDeMo && station.hasType2 && station.isPublic
    }

    private fun capacityBonus(station: PlannedChargingStop): Double {
        return (station.capacity ?: 0).coerceAtMost(8) * 2.0
    }

    private fun priceBonus(station: PlannedChargingStop): Double {
        return if (station.pricePriority) 25.0 else 0.0
    }

    private fun paymentBonus(station: PlannedChargingStop): Double {
        val cardCount = (if (station.paymentEC) 1 else 0) + (if (station.paymentCreditCard) 1 else 0)
        return when {
            cardCount == 2 && station.paymentContactless -> 25.0
            cardCount == 2 -> 20.0
            cardCount == 1 && station.paymentContactless -> 20.0
            cardCount == 1 -> 15.0
            station.paymentContactless -> 5.0
            else -> 0.0
        }
    }

    private companion object {
        const val ROUTE_FACTOR = 1.25
        const val ARRIVAL_RESERVE_KM = 20.0
        const val LEG_RESERVE_KM = 10.0
        const val MIN_LEG_KM = 20.0
        const val MIN_STOP_DISTANCE_KM = 3.0
        const val MAX_DETOUR_KM = 8.0
        const val FALLBACK_MAX_DETOUR_KM = 15.0
        const val MIN_FAST_DC_KW = 40.0
        const val MAX_STOPS = 6
        const val SEARCH_RADIUS_KM = 30.0
        const val LARGE_SEARCH_RADIUS_KM = 60.0
        const val DESTINATION_STOP_RADIUS_KM = 15.0
        const val ROUTE_LIST_STEP_KM = 50.0
        const val ROUTE_LIST_RADIUS_KM = 30.0
        const val ROUTE_LIST_MAX_DETOUR_KM = 15.0
        const val ROUTE_LIST_MAX_RESULTS = 100
        const val REQUEST_DELAY_MS = 1100L
        const val DETOUR_WEIGHT = 20.0
    }
}
