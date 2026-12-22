package de.evnav.spring

import kotlinx.coroutines.Dispatchers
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
    val routeDistanceKm: Double
)

class ChargingPlanner {
    private val rangeCalculator = RangeCalculator(VehicleConfig())

    suspend fun findChargingPlan(
        start: GeoPoint,
        destination: GeoPoint,
        socPercent: Double,
        correctionFactor: Double
    ): ChargingPlan? = withContext(Dispatchers.IO) {
        val straightDistanceKm = distanceKm(start, destination)
        if (straightDistanceKm <= 0.0) return@withContext null
        val routeDistanceKm = straightDistanceKm * ROUTE_FACTOR
        val requiredDistanceKm = routeDistanceKm + ARRIVAL_RESERVE_KM
        val currentRangeKm = rangeCalculator.calculateUsableRangeKm(socPercent, correctionFactor)
        val fullChargeRangeKm = rangeCalculator.calculateUsableRangeKm(100.0, correctionFactor)
        if (currentRangeKm >= requiredDistanceKm) {
            return@withContext ChargingPlan(emptyList(), routeDistanceKm)
        }
        if (currentRangeKm <= LEG_RESERVE_KM || fullChargeRangeKm <= LEG_RESERVE_KM + MIN_LEG_KM) {
            return@withContext null
        }
        val candidates = searchChargingStations(start, destination)
            .map { station ->
                val projection = projectOnRoute(station.location, start, destination)
                station.copy(
                    routePositionKm = projection.first * routeDistanceKm,
                    detourFromRouteKm = projection.second
                )
            }
            .filter { it.detourFromRouteKm <= MAX_DETOUR_KM && it.routePositionKm in 0.0..routeDistanceKm }
            .sortedBy { it.routePositionKm }
        if (candidates.isEmpty()) return@withContext null
        val selected = mutableListOf<PlannedChargingStop>()
        val usedIds = mutableSetOf<String>()
        var legStartKm = 0.0
        var rangeAtLegStartKm = currentRangeKm
        var remainingKm = requiredDistanceKm
        while (remainingKm > rangeAtLegStartKm && selected.size < MAX_STOPS) {
            val maxLegKm = rangeAtLegStartKm - LEG_RESERVE_KM
            val targetKm = legStartKm + maxLegKm.coerceAtLeast(MIN_LEG_KM)
            val candidate = candidates
                .filter {
                    it.id !in usedIds &&
                    it.routePositionKm > legStartKm + MIN_STOP_DISTANCE_KM &&
                    it.routePositionKm - legStartKm <= maxLegKm
                }
                .minByOrNull {
                    abs(it.routePositionKm - targetKm) + it.detourFromRouteKm * 2.0
                } ?: break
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
        if (remainingKm > rangeAtLegStartKm) return@withContext null
        ChargingPlan(selected, routeDistanceKm)
    }

    private fun searchChargingStations(start: GeoPoint, destination: GeoPoint): List<PlannedChargingStop> {
        val margin = 0.5
        val minLat = minOf(start.latitude, destination.latitude) - margin
        val maxLat = maxOf(start.latitude, destination.latitude) + margin
        val minLon = minOf(start.longitude, destination.longitude) - margin
        val maxLon = maxOf(start.longitude, destination.longitude) + margin
        val viewbox = listOf(minLon, maxLat, maxLon, minLat).joinToString(",")
        val parameters = listOf(
            "q" to "charging station",
            "format" to "jsonv2",
            "viewbox" to viewbox,
            "bounded" to "1",
            "limit" to "50"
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
        const val MAX_DETOUR_KM = 10.0
        const val MAX_STOPS = 6
    }
}
