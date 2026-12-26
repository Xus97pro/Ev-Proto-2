package de.evnav.spring

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class SavedRoute(
    val id: String,
    val name: String,
    val start: GeoPoint,
    val destination: GeoPoint,
    val destinationName: String,
    val socPercent: Double,
    val correctionFactor: Double,
    val includeDestinationStop: Boolean,
    val vehicleProfileId: String?,
    val createdAt: Long
)

class SavedRouteStore(context: Context) {
    private val preferences = context.getSharedPreferences("saved_routes", Context.MODE_PRIVATE)

    fun load(): List<SavedRoute> {
        val serialized = preferences.getString(ROUTES_KEY, "[]") ?: return emptyList()
        return runCatching {
            val array = JSONArray(serialized)
            (0 until array.length()).mapNotNull { index ->
                routeFromJson(array.getJSONObject(index))
            }
        }.getOrDefault(emptyList())
    }

    fun save(routes: List<SavedRoute>) {
        val array = JSONArray()
        routes.forEach { route -> array.put(routeToJson(route)) }
        preferences.edit().putString(ROUTES_KEY, array.toString()).apply()
    }

    fun loadLatest(): SavedRoute? = load().maxByOrNull { it.createdAt }

    private fun routeToJson(route: SavedRoute): JSONObject {
        return JSONObject()
            .put("id", route.id)
            .put("name", route.name)
            .put("startLatitude", route.start.latitude)
            .put("startLongitude", route.start.longitude)
            .put("destinationLatitude", route.destination.latitude)
            .put("destinationLongitude", route.destination.longitude)
            .put("destinationName", route.destinationName)
            .put("socPercent", route.socPercent)
            .put("correctionFactor", route.correctionFactor)
            .put("includeDestinationStop", route.includeDestinationStop)
            .put("vehicleProfileId", route.vehicleProfileId ?: JSONObject.NULL)
            .put("createdAt", route.createdAt)
    }

    private fun routeFromJson(json: JSONObject): SavedRoute? {
        val id = json.optString("id").ifEmpty { return null }
        val startLatitude = json.optDouble("startLatitude", Double.NaN)
        val startLongitude = json.optDouble("startLongitude", Double.NaN)
        val destinationLatitude = json.optDouble("destinationLatitude", Double.NaN)
        val destinationLongitude = json.optDouble("destinationLongitude", Double.NaN)
        if (startLatitude.isNaN() || startLongitude.isNaN() ||
            destinationLatitude.isNaN() || destinationLongitude.isNaN()
        ) return null
        return SavedRoute(
            id = id,
            name = json.optString("name").ifEmpty { "Route" },
            start = GeoPoint(startLatitude, startLongitude),
            destination = GeoPoint(destinationLatitude, destinationLongitude),
            destinationName = json.optString("destinationName").ifEmpty { "Ziel" },
            socPercent = json.optDouble("socPercent", 85.0),
            correctionFactor = json.optDouble("correctionFactor", 1.0),
            includeDestinationStop = json.optBoolean("includeDestinationStop"),
            vehicleProfileId = if (json.isNull("vehicleProfileId")) null else json.optString("vehicleProfileId"),
            createdAt = json.optLong("createdAt")
        )
    }

    private companion object {
        const val ROUTES_KEY = "routes"
    }
}
