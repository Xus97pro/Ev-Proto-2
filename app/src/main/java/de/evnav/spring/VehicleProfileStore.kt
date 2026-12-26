package de.evnav.spring

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class VehicleProfile(
    val id: String,
    val name: String,
    val batteryCapacityKWh: Double,
    val baseConsumptionKWh100: Double,
    val safetyBufferPercent: Double
) {
    fun toConfig(correctionFactor: Double = 1.0): VehicleConfig {
        return VehicleConfig(
            batteryCapacityKWh = batteryCapacityKWh,
            baseConsumptionKWh100 = baseConsumptionKWh100,
            safetyBufferPercent = safetyBufferPercent,
            manualCorrectionFactor = correctionFactor
        )
    }
}

class VehicleProfileStore(context: Context) {
    private val preferences = context.getSharedPreferences("vehicle_profiles", Context.MODE_PRIVATE)

    fun load(): List<VehicleProfile> {
        val serialized = preferences.getString(PROFILES_KEY, "[]") ?: return emptyList()
        return runCatching {
            val array = JSONArray(serialized)
            (0 until array.length()).mapNotNull { index ->
                val json = array.getJSONObject(index)
                val id = json.optString("id").ifEmpty { return@mapNotNull null }
                val battery = json.optDouble("batteryCapacityKWh", 0.0)
                val consumption = json.optDouble("baseConsumptionKWh100", 0.0)
                val buffer = json.optDouble("safetyBufferPercent", -1.0)
                if (battery <= 0.0 || consumption <= 0.0 || buffer !in 0.0..100.0) return@mapNotNull null
                VehicleProfile(
                    id = id,
                    name = json.optString("name").ifEmpty { "Fahrzeug" },
                    batteryCapacityKWh = battery,
                    baseConsumptionKWh100 = consumption,
                    safetyBufferPercent = buffer
                )
            }
        }.getOrDefault(emptyList())
    }

    fun save(profiles: List<VehicleProfile>) {
        val array = JSONArray()
        profiles.forEach { profile ->
            array.put(
                JSONObject()
                    .put("id", profile.id)
                    .put("name", profile.name)
                    .put("batteryCapacityKWh", profile.batteryCapacityKWh)
                    .put("baseConsumptionKWh100", profile.baseConsumptionKWh100)
                    .put("safetyBufferPercent", profile.safetyBufferPercent)
            )
        }
        preferences.edit().putString(PROFILES_KEY, array.toString()).apply()
    }

    fun loadActiveId(): String? = preferences.getString(ACTIVE_PROFILE_KEY, null)

    fun saveActiveId(id: String) {
        preferences.edit().putString(ACTIVE_PROFILE_KEY, id).apply()
    }

    private companion object {
        const val PROFILES_KEY = "profiles"
        const val ACTIVE_PROFILE_KEY = "active_profile"
    }
}
