package de.evnav.spring

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.toRadians

data class PlannedChargingStop(
    val name: String,
    val location: GeoPoint,
    val detourFromRouteKm: Double
)

class ChargingPlanner {
    suspend fun findStopAlongRoute(start: GeoPoint, destination: GeoPoint): PlannedChargingStop? =
        withContext(Dispatchers.IO) {
            searchChargingStations(start, destination)
                .map { station ->
                    station.copy(
                        detourFromRouteKm = detourFromRouteKm(station.location, start, destination)
                    )
                }
                .filter { it.detourFromRouteKm <= MAX_DETOUR_KM }
                .minByOrNull { it.detourFromRouteKm }
        }

    private fun searchChargingStations(start: GeoPoint, destination: GeoPoint): List<PlannedChargingStop> {
        val margin = 0.25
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
                    name = name,
                    location = GeoPoint(latitude, longitude),
                    detourFromRouteKm = 0.0
                )
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun detourFromRouteKm(station: GeoPoint, start: GeoPoint, end: GeoPoint): Double {
        val latRad = start.latitude.toRadians()
        val dx = (end.longitude - start.longitude) * 111.32 * cos(latRad)
        val dy = (end.latitude - start.latitude) * 110.57
        val sx = (station.longitude - start.longitude) * 111.32 * cos(latRad)
        val sy = (station.latitude - start.latitude) * 110.57
        val lengthSq = dx * dx + dy * dy
        if (lengthSq == 0.0) return hypot(sx, sy)
        val t = ((sx * dx + sy * dy) / lengthSq).coerceIn(0.0, 1.0)
        return hypot(sx - t * dx, sy - t * dy)
    }

    private companion object {
        const val MAX_DETOUR_KM = 10.0
    }
}
