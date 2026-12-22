package de.evnav.spring

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot

data class PlannedChargingStop(
    val id: String,
    val name: String,
    val location: GeoPoint,
    val routePositionKm: Double,
    val detourFromRouteKm: Double,
    val legDistanceKm: Double = 0.0,
    val rangeAtLegStartKm: Double = 0.0,
    val rangeAfterLegKm: Double = 0.0
)

data class ChargingPlan(
    val stops: List<PlannedChargingStop>,
    val routeDistanceKm: Double,
    val isFallback: Boolean = false
)

class ChargingPlanningException(message: String) : Exception(message)

class ChargingPlanner {
    private val rangeCalculator = RangeCalculator(VehicleConfig())
    private var requestCount = 0

    suspend fun findChargingPlan(
        start: GeoPoint,
        destination: GeoPoint,
        socPercent: Double,
        correctionFactor: Double
    ): ChargingPlan? = withContext(Dispatchers.IO) {
        val straightDistanceKm = distanceKm(start, destination)
        if (straightDistanceKm <= 0.0) {
            throw ChargingPlanningException("Start und Ziel sind identisch oder ungültig.")
        }
        val routeDistanceKm = straightDistanceKm * ROUTE_FACTOR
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
            val targetKm = legStartKm + maxLegKm.coerceAtLeast(MIN_LEG_KM)
            val candidate = findCandidate(
                start = start,
                destination = destination,
                routeDistanceKm = routeDistanceKm,
                targetKm = targetKm,
                legStartKm = legStartKm,
                maxLegKm = maxLegKm,
                usedIds = usedIds
            ) ?: findCandidate(
                start = start,
                destination = destination,
                routeDistanceKm = routeDistanceKm,
                targetKm = targetKm,
                legStartKm = legStartKm,
                maxLegKm = maxLegKm,
                usedIds = usedIds,
                searchRadiusKm = LARGE_SEARCH_RADIUS_KM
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
            return@withContext findFallbackPlan(start, destination, routeDistanceKm)
        }
        ChargingPlan(selected, routeDistanceKm)
    }

    private suspend fun findFallbackPlan(
        start: GeoPoint,
        destination: GeoPoint,
        routeDistanceKm: Double
    ): ChargingPlan {
        val center = pointAtDistance(start, destination, routeDistanceKm / 2.0, routeDistanceKm)
        val stations = searchChargingStationsAround(center, LARGE_SEARCH_RADIUS_KM, "charging station")
        val fallbackStations = if (stations.isEmpty()) {
            searchChargingStationsAround(center, LARGE_SEARCH_RADIUS_KM, "Ladesäule")
        } else {
            stations
        }
        val best = fallbackStations.minByOrNull { distanceKm(it.location, center) }
            ?: throw ChargingPlanningException("Keine Ladesäulen in Routennähe gefunden.")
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
        start: GeoPoint,
        destination: GeoPoint,
        routeDistanceKm: Double,
        targetKm: Double,
        legStartKm: Double,
        maxLegKm: Double,
        usedIds: Set<String>,
        searchRadiusKm: Double = SEARCH_RADIUS_KM
    ): PlannedChargingStop? {
        val center = pointAtDistance(start, destination, targetKm, routeDistanceKm)
        val stations = searchChargingStationsAround(center, searchRadiusKm, "charging station")
        val fallbackStations = if (stations.isEmpty()) {
            searchChargingStationsAround(center, searchRadiusKm, "Ladesäule")
        } else {
            stations
        }
        return fallbackStations
            .map { station ->
                val projection = projectOnRoute(station.location, start, destination)
                station.copy(
                    routePositionKm = projection.first * routeDistanceKm,
                    detourFromRouteKm = projection.second
                )
            }
            .filter {
                it.id !in usedIds &&
                it.detourFromRouteKm <= MAX_DETOUR_KM &&
                it.routePositionKm > legStartKm + MIN_STOP_DISTANCE_KM &&
                it.routePositionKm - legStartKm <= maxLegKm &&
                it.routePositionKm <= routeDistanceKm
            }
            .minByOrNull {
                abs(it.routePositionKm - targetKm) + it.detourFromRouteKm * 2.0
            }
    }

    private suspend fun searchChargingStationsAround(
        center: GeoPoint,
        radiusKm: Double,
        query: String
    ): List<PlannedChargingStop> {
        if (requestCount > 0) delay(REQUEST_DELAY_MS)
        requestCount += 1
        val margin = (radiusKm / 111.0).coerceIn(0.05, 2.0)
        val viewbox = listOf(
            center.longitude - margin,
            center.latitude + margin,
            center.longitude + margin,
            center.latitude - margin
        ).joinToString(",")
        val parameters = listOf(
            "q" to query,
            "format" to "jsonv2",
            "viewbox" to viewbox,
            "bounded" to "1",
            "limit" to "20"
        ).joinToString("&") { (key, value) ->
            "${URLEncoder.encode(key, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}"
        }
        val connection = URL("https://nominatim.openstreetmap.org/search?$parameters").openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 15000
            connection.readTimeout = 15000
            connection.setRequestProperty("User-Agent", "EVNavPrototype/1.0")
            connection.setRequestProperty("Accept", "application/json")
            val response = connection.inputStream.bufferedReader().use { it.readText() }
            val array = JSONArray(response)
            (0 until array.length()).mapNotNull { index ->
                val element = array.getJSONObject(index)
                if (element.optString("type") != "charging_station") return@mapNotNull null
                val latitude = element.optString("lat").toDoubleOrNull() ?: return@mapNotNull null
                val longitude = element.optString("lon").toDoubleOrNull() ?: return@mapNotNull null
                val name = element.optString("name").ifEmpty {
                    element.optString("display_name").substringBefore(',').ifEmpty { "Ladesäule" }
                }
                PlannedChargingStop(
                    id = "$latitude,$longitude",
                    name = name,
                    location = GeoPoint(latitude, longitude),
                    routePositionKm = 0.0,
                    detourFromRouteKm = 0.0
                )
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun pointAtDistance(
        start: GeoPoint,
        destination: GeoPoint,
        distanceKm: Double,
        routeDistanceKm: Double
    ): GeoPoint {
        val fraction = (distanceKm / routeDistanceKm).coerceIn(0.0, 1.0)
        return GeoPoint(
            start.latitude + (destination.latitude - start.latitude) * fraction,
            start.longitude + (destination.longitude - start.longitude) * fraction
        )
    }

    private fun projectOnRoute(station: GeoPoint, start: GeoPoint, end: GeoPoint): Pair<Double, Double> {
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

    private companion object {
        const val ROUTE_FACTOR = 1.25
        const val ARRIVAL_RESERVE_KM = 20.0
        const val LEG_RESERVE_KM = 10.0
        const val MIN_LEG_KM = 20.0
        const val MIN_STOP_DISTANCE_KM = 5.0
        const val MAX_DETOUR_KM = 15.0
        const val MAX_STOPS = 6
        const val SEARCH_RADIUS_KM = 30.0
        const val LARGE_SEARCH_RADIUS_KM = 60.0
        const val REQUEST_DELAY_MS = 1100L
    }
}
