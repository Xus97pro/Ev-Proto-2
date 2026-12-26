package de.evnav.spring

val STATION_PAYMENT_OPTIONS = listOf(
    "EC / Girocard" to "EC",
    "Kreditkarte" to "CREDIT_CARD",
    "Debitkarte" to "DEBIT_CARD",
    "Kontaktlos" to "CONTACTLESS",
    "QR-Code" to "QR",
    "Apple Pay" to "APPLE_PAY",
    "Google Pay" to "GOOGLE_PAY",
    "PayPal" to "PAYPAL",
    "Bar" to "CASH",
    "SMS" to "SMS",
    "RFID" to "RFID",
    "Anbieterinfo" to "PROVIDER_HINT",
    "Unbekannt" to "UNKNOWN"
)

val STATION_CONNECTOR_OPTIONS = listOf(
    "CCS / DC" to "CCS_DC",
    "Type 2 / AC" to "TYPE2_AC",
    "CHAdeMO" to "CHADEMO",
    "Unbekannt" to "UNKNOWN"
)

data class StationFilters(
    val paymentMethods: Set<String> = emptySet(),
    val connectors: Set<String> = emptySet(),
    val minPowerKW: Double? = null,
    val operatorQuery: String = "",
    val favoritesOnly: Boolean = false
) {
    fun matches(station: PlannedChargingStop, favoriteIds: Set<String>): Boolean {
        if (favoritesOnly && station.id !in favoriteIds) return false
        if (paymentMethods.isNotEmpty() && paymentMethods.none { station.hasPaymentMethod(it) }) return false
        if (connectors.isNotEmpty() && connectors.none { station.matchesConnector(it) }) return false
        val minimumPower = minPowerKW
        if (minimumPower != null && minimumPower > 0.0 && station.maxPowerKW() < minimumPower) return false
        val query = operatorQuery.trim()
        if (query.isNotEmpty() && listOf(station.operator, station.brand, station.name).none {
                it.contains(query, ignoreCase = true)
            }
        ) return false
        return true
    }
}

fun PlannedChargingStop.hasPaymentMethod(method: String): Boolean = when (method) {
    "EC" -> paymentEC
    "CREDIT_CARD" -> paymentCreditCard
    "DEBIT_CARD" -> paymentDebitCard
    "CONTACTLESS" -> paymentContactless
    "QR" -> paymentQR
    "APPLE_PAY" -> paymentApplePay
    "GOOGLE_PAY" -> paymentGooglePay
    "PAYPAL" -> paymentPayPal
    "CASH" -> paymentCash
    "SMS" -> paymentSMS
    "RFID" -> paymentRFID
    "PROVIDER_HINT" -> isGuaranteedCardPaymentProvider || isCardPaymentProviderWithHint || isLidl || isJet
    "UNKNOWN" -> !hasKnownPaymentInformation()
    else -> false
}

fun PlannedChargingStop.hasKnownPaymentInformation(): Boolean {
    return hasCardTerminal || paymentQR || paymentApplePay || paymentGooglePay || paymentPayPal ||
        paymentCash || paymentSMS || paymentRFID || isGuaranteedCardPaymentProvider ||
        isCardPaymentProviderWithHint || isLidl || isJet
}

fun PlannedChargingStop.matchesConnector(connector: String): Boolean = when (connector) {
    "CCS_DC" -> isCCS
    "TYPE2_AC" -> hasType2
    "CHADEMO" -> hasChaDeMo
    "UNKNOWN" -> !isCCS && !hasChaDeMo && !hasType2
    else -> false
}

fun PlannedChargingStop.maxPowerKW(): Double = maxOf(dcPowerKW ?: 0.0, acPowerKW ?: 0.0)
