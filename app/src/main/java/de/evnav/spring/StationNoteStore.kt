package de.evnav.spring

import android.content.Context
import org.json.JSONObject

data class StationNote(
    val stationId: String,
    val text: String,
    val rating: Float
)

class StationNoteStore(context: Context) {
    private val preferences = context.getSharedPreferences("station_notes", Context.MODE_PRIVATE)

    fun load(stationId: String): StationNote? {
        val serialized = preferences.getString(stationId, null) ?: return null
        return runCatching {
            val json = JSONObject(serialized)
            StationNote(
                stationId = stationId,
                text = json.optString("text"),
                rating = json.optDouble("rating", 0.0).toFloat().coerceIn(0.0f, 5.0f)
            )
        }.getOrNull()
    }

    fun save(note: StationNote) {
        if (note.text.isBlank() && note.rating <= 0.0f) {
            preferences.edit().remove(note.stationId).apply()
            return
        }
        val json = JSONObject()
            .put("text", note.text)
            .put("rating", note.rating.toDouble())
        preferences.edit().putString(note.stationId, json.toString()).apply()
    }
}
