package de.evnav.spring

import java.util.Locale

fun PlannedChargingStop.connectorDescription(): String {
    val connectors = buildList {
        if (isCCS) add("CCS / DC")
        if (hasType2) add("Type 2 / AC")
        if (hasChaDeMo) add("CHAdeMO")
    }
    return connectors.ifEmpty { listOf("Stecker unbekannt") }.joinToString(", ")
}

fun PlannedChargingStop.powerDescription(): String {
    val values = buildList {
        dcPowerKW?.let { add("DC ${formatPower(it)} kW") }
        acPowerKW?.let { add("AC ${formatPower(it)} kW") }
    }
    return values.ifEmpty { listOf("Leistung nicht erfasst") }.joinToString(", ")
}

fun PlannedChargingStop.accessDescription(): String {
    val rawAccess = access?.takeIf { it.isNotBlank() }
    return when {
        rawAccess != null -> "Zugang: $rawAccess${if (isPublic) "" else " (eingeschränkt)"}"
        isPublic -> "Zugang: öffentlich laut OSM, Art nicht näher angegeben"
        else -> "Zugang: eingeschränkt oder privat laut OSM"
    }
}

fun PlannedChargingStop.operatorDescription(): String {
    return listOf(operator, brand).filter { it.isNotBlank() }.joinToString(" / ").ifEmpty {
        "Betreiber nicht erfasst"
    }
}

fun PlannedChargingStop.paymentDetails(): String {
    val methods = buildList {
        if (paymentEC) add("EC / Girocard")
        if (paymentCreditCard) add("Kreditkarte")
        if (paymentDebitCard) add("Debitkarte")
        if (paymentContactless) add("Kontaktlos")
        if (paymentQR) add("QR-Code")
        if (paymentApplePay) add("Apple Pay")
        if (paymentGooglePay) add("Google Pay")
        if (paymentPayPal) add("PayPal")
        if (paymentCash) add("Bar")
        if (paymentSMS) add("SMS")
        if (paymentRFID) add("RFID")
        if (isLidl) add("Lidl: Terminal oder App vor Ort prüfen")
        if (isJet) add("Jet: Kartenterminal vorausgesetzt")
        if (isGuaranteedCardPaymentProvider) add("Kartenterminal laut Anbieterinfo")
        if (isCardPaymentProviderWithHint) add("Anbieterhinweis, vor Ort prüfen")
    }
    val paymentText = methods.ifEmpty { listOf("Keine Zahlungsart erfasst") }.joinToString(", ")
    return "$paymentText\nAngaben aus OSM/Anbieterinfo; Terminal vor Ort prüfen"
}

fun PlannedChargingStop.dataQualityNote(): String {
    return when {
        !hasKnownPaymentInformation() -> "Zahlungsinformationen fehlen oder sind unvollständig."
        access == null -> "Die Zugangsart ist nicht näher erfasst."
        maxPowerKW() == 0.0 -> "Die Ladeleistung ist nicht erfasst."
        else -> "Daten aus OpenStreetMap; vor Ort prüfen."
    }
}

private fun formatPower(value: Double): String = String.format(Locale.GERMAN, "%.1f", value)
