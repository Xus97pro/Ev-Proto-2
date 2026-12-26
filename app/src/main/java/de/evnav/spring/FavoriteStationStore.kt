package de.evnav.spring

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class FavoriteStationStore(context: Context) {
    private val preferences = context.getSharedPreferences("favorite_stations", Context.MODE_PRIVATE)

    fun load(): List<PlannedChargingStop> {
        val serialized = preferences.getString(STATIONS_KEY, "[]") ?: return emptyList()
        return runCatching {
            val array = JSONArray(serialized)
            (0 until array.length()).mapNotNull { index ->
                stationFromJson(array.getJSONObject(index))
            }
        }.getOrDefault(emptyList())
    }

    fun save(stations: List<PlannedChargingStop>) {
        val array = JSONArray()
        stations.forEach { array.put(stationToJson(it)) }
        preferences.edit().putString(STATIONS_KEY, array.toString()).apply()
    }

    private fun stationToJson(station: PlannedChargingStop): JSONObject {
        return JSONObject()
            .put("id", station.id)
            .put("name", station.name)
            .put("latitude", station.location.latitude)
            .put("longitude", station.location.longitude)
            .put("routePositionKm", station.routePositionKm)
            .put("detourFromRouteKm", station.detourFromRouteKm)
            .put("legDistanceKm", station.legDistanceKm)
            .put("rangeAtLegStartKm", station.rangeAtLegStartKm)
            .put("rangeAfterLegKm", station.rangeAfterLegKm)
            .put("capacity", station.capacity ?: JSONObject.NULL)
            .put("isCCS", station.isCCS)
            .put("dcPowerKW", station.dcPowerKW ?: JSONObject.NULL)
            .put("acPowerKW", station.acPowerKW ?: JSONObject.NULL)
            .put("isPublic", station.isPublic)
            .put("hasChaDeMo", station.hasChaDeMo)
            .put("hasType2", station.hasType2)
            .put("isLidl", station.isLidl)
            .put("isJet", station.isJet)
            .put("paymentProvider", station.paymentProvider.name)
            .put("pricePriority", station.pricePriority)
            .put("paymentEC", station.paymentEC)
            .put("paymentCreditCard", station.paymentCreditCard)
            .put("paymentContactless", station.paymentContactless)
            .put("isDestinationStop", station.isDestinationStop)
            .put("operator", station.operator)
            .put("brand", station.brand)
            .put("access", station.access ?: JSONObject.NULL)
            .put("paymentDebitCard", station.paymentDebitCard)
            .put("paymentQR", station.paymentQR)
            .put("paymentApplePay", station.paymentApplePay)
            .put("paymentGooglePay", station.paymentGooglePay)
            .put("paymentPayPal", station.paymentPayPal)
            .put("paymentCash", station.paymentCash)
            .put("paymentSMS", station.paymentSMS)
            .put("paymentRFID", station.paymentRFID)
    }

    private fun stationFromJson(json: JSONObject): PlannedChargingStop? {
        val id = json.optString("id").ifEmpty { return null }
        val name = json.optString("name").ifEmpty { "Ladesäule" }
        val latitude = json.optDouble("latitude", Double.NaN)
        val longitude = json.optDouble("longitude", Double.NaN)
        if (latitude.isNaN() || longitude.isNaN()) return null
        val providerName = json.optString("paymentProvider", PaymentProvider.OTHER.name)
        val paymentProvider = runCatching { PaymentProvider.valueOf(providerName) }
            .getOrDefault(PaymentProvider.OTHER)
        return PlannedChargingStop(
            id = id,
            name = name,
            location = GeoPoint(latitude, longitude),
            routePositionKm = json.optDouble("routePositionKm", 0.0),
            detourFromRouteKm = json.optDouble("detourFromRouteKm", 0.0),
            legDistanceKm = json.optDouble("legDistanceKm", 0.0),
            rangeAtLegStartKm = json.optDouble("rangeAtLegStartKm", 0.0),
            rangeAfterLegKm = json.optDouble("rangeAfterLegKm", 0.0),
            capacity = if (json.isNull("capacity")) null else json.optInt("capacity"),
            isCCS = json.optBoolean("isCCS"),
            dcPowerKW = nullableDouble(json, "dcPowerKW"),
            acPowerKW = nullableDouble(json, "acPowerKW"),
            isPublic = json.optBoolean("isPublic", true),
            hasChaDeMo = json.optBoolean("hasChaDeMo"),
            hasType2 = json.optBoolean("hasType2"),
            isLidl = json.optBoolean("isLidl"),
            isJet = json.optBoolean("isJet"),
            paymentProvider = paymentProvider,
            pricePriority = json.optBoolean("pricePriority"),
            paymentEC = json.optBoolean("paymentEC"),
            paymentCreditCard = json.optBoolean("paymentCreditCard"),
            paymentContactless = json.optBoolean("paymentContactless"),
            isDestinationStop = json.optBoolean("isDestinationStop"),
            operator = json.optString("operator"),
            brand = json.optString("brand"),
            access = if (json.isNull("access")) null else json.optString("access"),
            paymentDebitCard = json.optBoolean("paymentDebitCard"),
            paymentQR = json.optBoolean("paymentQR"),
            paymentApplePay = json.optBoolean("paymentApplePay"),
            paymentGooglePay = json.optBoolean("paymentGooglePay"),
            paymentPayPal = json.optBoolean("paymentPayPal"),
            paymentCash = json.optBoolean("paymentCash"),
            paymentSMS = json.optBoolean("paymentSMS"),
            paymentRFID = json.optBoolean("paymentRFID")
        )
    }

    private fun nullableDouble(json: JSONObject, key: String): Double? {
        if (json.isNull(key)) return null
        return json.optDouble(key, Double.NaN).takeUnless { it.isNaN() }
    }

    private companion object {
        const val STATIONS_KEY = "stations"
    }
}
