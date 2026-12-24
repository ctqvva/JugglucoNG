package tk.glucodata

import tk.glucodata.drivers.ManagedSensorUiFamily

/** Manufacturer identity used by sensor-list presentation. */
enum class SensorVendor(
    val labelRes: Int,
) {
    ABBOTT(R.string.sensor_vendor_abbott),
    SIBIONICS(R.string.sensor_vendor_sibionics),
    DEXCOM(R.string.sensor_vendor_dexcom),
    ROCHE(R.string.sensor_vendor_roche),
    MICROTECH(R.string.sensor_vendor_microtech),
    SINOCARE(R.string.sensor_vendor_sinocare),
    GLUTEC(R.string.sensor_vendor_glutec),
    YUWELL(R.string.sensor_vendor_yuwell),
    OTTAI(R.string.sensor_vendor_ottai),
    ISENS(R.string.sensor_vendor_isens),
    NIGHTSCOUT(R.string.sensor_type_nightscout),
    MEDTRUM(R.string.sensor_vendor_medtrum),
    BIOECARE(R.string.sensor_vendor_bioecare),
    UNKNOWN(R.string.unknown),
    ;

    companion object {
        private const val LEGACY_AIDEX_STREAM_KIND = 0x100

        fun fromManagedFamily(family: ManagedSensorUiFamily): SensorVendor = when (family) {
            ManagedSensorUiFamily.AIDEX -> MICROTECH
            ManagedSensorUiFamily.ICAN -> SINOCARE
            ManagedSensorUiFamily.MQ -> GLUTEC
            ManagedSensorUiFamily.ANYTIME -> YUWELL
            ManagedSensorUiFamily.OTTAI -> OTTAI
            ManagedSensorUiFamily.SIBIONICS -> SIBIONICS
            ManagedSensorUiFamily.NIGHTSCOUT -> NIGHTSCOUT
            ManagedSensorUiFamily.MEDTRUM -> MEDTRUM
            ManagedSensorUiFamily.LIBRE3 -> ABBOTT
            ManagedSensorUiFamily.BIOE -> BIOECARE
            ManagedSensorUiFamily.SCGM -> BIOECARE
            ManagedSensorUiFamily.NOVO -> BIOECARE
            ManagedSensorUiFamily.ZIKI -> BIOECARE
            ManagedSensorUiFamily.GENERIC -> UNKNOWN
        }

        fun fromNativeKind(kind: Int): SensorVendor = when (kind) {
            SensorSourceResolver.SENSOR_KIND_LIBRE2,
            SensorSourceResolver.SENSOR_KIND_LIBRE3 -> ABBOTT
            SensorSourceResolver.SENSOR_KIND_SIBIONICS -> SIBIONICS
            SensorSourceResolver.SENSOR_KIND_DEXCOM -> DEXCOM
            SensorSourceResolver.SENSOR_KIND_ACCUCHEK -> ROCHE
            SensorSourceResolver.SENSOR_KIND_CARESENS_AIR -> ISENS
            SensorSourceResolver.SENSOR_KIND_AIDEX,
            LEGACY_AIDEX_STREAM_KIND -> MICROTECH
            SensorSourceResolver.SENSOR_KIND_MQ -> GLUTEC
            SensorSourceResolver.SENSOR_KIND_ICAN -> SINOCARE
            SensorSourceResolver.SENSOR_KIND_ANYTIME -> YUWELL
            SensorSourceResolver.SENSOR_KIND_OTTAI -> OTTAI
            SensorSourceResolver.SENSOR_KIND_NIGHTSCOUT -> NIGHTSCOUT
            SensorSourceResolver.SENSOR_KIND_MEDTRUM -> MEDTRUM
            SensorSourceResolver.SENSOR_KIND_BIOE,
            SensorSourceResolver.SENSOR_KIND_SCGM,
            SensorSourceResolver.SENSOR_KIND_NOVO,
            SensorSourceResolver.SENSOR_KIND_ZIKI -> BIOECARE
            else -> UNKNOWN
        }
    }
}

/** The sensor card's badge. A blank [brand] means "draw a glyph instead". */
data class SensorBadge(val brand: String, val model: String) {
    /** Brand and model together, for the badges short enough to read on one line. */
    val inlineText: String get() = if (model.isEmpty()) brand else "$brand $model"

    /**
     * Whether the two parts have to stack. A one-character model like Sibionics' reads oddly
     * on a row of its own, so short pairs stay inline and only genuinely long ones split.
     */
    val stacked: Boolean get() = model.isNotEmpty() && inlineText.length > 7
}

/**
 * Badge lines for a sensor: the product line on top, the concrete model underneath.
 *
 * [vendorBrand] replaces the family word when a driver knows the sensor is sold under another
 * name, such as an AiDex advertising itself as "Lumi-…". Blank keeps the family's own word.
 *
 * The model line is whatever the driver reported for this specific device — "Sibionics 2",
 * "iCan i6", "CT5" — because that is the name the sensor wizard and the Model row already use.
 * Only when a driver reports nothing does it fall back to the family's own name, and when even
 * that is unknown the line is left blank rather than inventing a model.
 */
fun sensorBadge(
    vendor: SensorVendor,
    type: SensorTypeName,
    vendorModel: String = "",
    vendorBrand: String = "",
): SensorBadge {
    val reported = modelToken(vendorModel)
    val model = reported.ifEmpty { fallbackModelToken(type) }
    val badge = when (vendor) {
        // A Lingo is not sold as a Libre.
        SensorVendor.ABBOTT -> if (type == SensorTypeName.LINGO) SensorBadge("LINGO", "") else SensorBadge("LIBRE", model)
        SensorVendor.SIBIONICS -> SensorBadge("SIBI", model)
        SensorVendor.DEXCOM -> SensorBadge("DEX", model)
        SensorVendor.ROCHE -> SensorBadge("ACCU", model)
        SensorVendor.MICROTECH -> SensorBadge("AIDEX", model)
        SensorVendor.SINOCARE -> SensorBadge("ICAN", model)
        SensorVendor.GLUTEC -> SensorBadge("GLUTEC", model)
        SensorVendor.YUWELL -> SensorBadge("ANYTIME", model)
        SensorVendor.OTTAI -> SensorBadge("OTTAI", model)
        SensorVendor.ISENS -> SensorBadge("CARE", model)
        SensorVendor.NIGHTSCOUT -> SensorBadge("NIGHT", "SCOUT")
        SensorVendor.MEDTRUM -> SensorBadge("MT", model)
        SensorVendor.BIOECARE -> SensorBadge("BIOE", model)
        SensorVendor.UNKNOWN -> SensorBadge("", "")
    }
    val brand = vendorBrand.trim().uppercase()
    return if (brand.isEmpty() || badge.brand.isEmpty()) badge else badge.copy(brand = brand)
}

/** Model name for sensors whose driver reports none, e.g. the natively-decoded Libre and Dexcom. */
private fun fallbackModelToken(type: SensorTypeName): String = when (type) {
    SensorTypeName.LIBRE_2 -> "2"
    SensorTypeName.LIBRE_3 -> "3"
    SensorTypeName.SIBIONICS_GS1 -> "GS1"
    SensorTypeName.SIBIONICS_2 -> "2"
    SensorTypeName.SIBIONICS_GS3 -> "GS3"
    SensorTypeName.DEXCOM_G7 -> "G7"
    SensorTypeName.ACCUCHEK_SMARTGUIDE -> "CHEK"
    SensorTypeName.CARESENS_AIR -> "AIR"
    SensorTypeName.MQ -> "MQ"
    else -> ""
}

/** Words that name no particular model, so the badge is better off with one line than two. */
private val genericModelWords = setOf("CGM", "SENSOR", "GLUCOSE", "UNKNOWN")

/**
 * Squeezes a driver's model string into something that fits a badge line: the last word of
 * "Sibionics 2" or "iCan i6", the family of "CT3-Ultrasonic". Anything still too long, or that
 * names nothing ("Ottai CGM"), is dropped rather than padding the badge with a second line.
 */
private fun modelToken(vendorModel: String): String {
    val trimmed = vendorModel.trim()
    if (trimmed.isEmpty()) return ""
    // "Libre 3 Plus": the number is the model, so the badge reads "3+" and not "PLUS".
    val lastWord = trimmed.removeSuffix(" Plus").substringAfterLast(' ').trim() +
        if (trimmed.endsWith(" Plus")) "+" else ""
    val shortened = if (lastWord.length > 6) lastWord.substringBefore('-') else lastWord
    if (shortened.length !in 1..6) return ""
    val upper = shortened.uppercase()
    return if (upper in genericModelWords) "" else upper
}

/** Concrete sensor family, shown as a badge beside the sensor name. */
enum class SensorTypeName(
    val labelRes: Int,
) {
    LIBRE_2(R.string.sensor_type_libre_2),
    LIBRE_3(R.string.sensor_type_libre_3),
    LINGO(R.string.sensor_type_lingo),
    SIBIONICS_GS1(R.string.sensor_type_sibionics_gs1),
    SIBIONICS_2(R.string.sensor_type_sibionics_2),
    SIBIONICS_GS3(R.string.sensor_type_sibionics_gs3),
    DEXCOM_G7(R.string.sensor_type_dexcom_g7),
    ACCUCHEK_SMARTGUIDE(R.string.sensor_type_accuchek_smartguide),
    CARESENS_AIR(R.string.caresens_air_sensor),
    AIDEX_LINX(R.string.sensor_type_aidex_linx),
    ICAN_I3(R.string.sensor_type_ican_i3),
    MQ(R.string.sensor_type_mq),
    ANYTIME(R.string.sensor_type_anytime),
    OTTAI_CGM(R.string.sensor_type_ottai),
    NIGHTSCOUT(R.string.sensor_type_nightscout),
    MEDTRUM_EASYSENSE(R.string.medtrum_sensor),
    BIOE_CGM(R.string.bioe_sensor),
    SCGM_CGM(R.string.scgm_sensor),
    NOVO_CGM(R.string.novo_sensor),
    ZIKI_CGM(R.string.ziki_sensor),
    UNKNOWN(R.string.unknown),
    ;

    companion object {
        private const val LEGACY_AIDEX_STREAM_KIND = 0x100

        fun fromManagedFamily(
            family: ManagedSensorUiFamily,
            vendorModel: String = "",
        ): SensorTypeName = when (family) {
            ManagedSensorUiFamily.AIDEX -> AIDEX_LINX
            ManagedSensorUiFamily.ICAN -> ICAN_I3
            ManagedSensorUiFamily.MQ -> MQ
            ManagedSensorUiFamily.ANYTIME -> ANYTIME
            ManagedSensorUiFamily.OTTAI -> OTTAI_CGM
            ManagedSensorUiFamily.SIBIONICS -> when {
                vendorModel.equals("Sibionics 2", ignoreCase = true) -> SIBIONICS_2
                vendorModel.equals("Sibionics GS3", ignoreCase = true) -> SIBIONICS_GS3
                else -> SIBIONICS_GS1
            }
            ManagedSensorUiFamily.NIGHTSCOUT -> NIGHTSCOUT
            ManagedSensorUiFamily.MEDTRUM -> MEDTRUM_EASYSENSE
            ManagedSensorUiFamily.LIBRE3 ->
                if (vendorModel.equals("Lingo", ignoreCase = true)) LINGO else LIBRE_3
            ManagedSensorUiFamily.BIOE -> BIOE_CGM
            ManagedSensorUiFamily.SCGM -> SCGM_CGM
            ManagedSensorUiFamily.NOVO -> NOVO_CGM
            ManagedSensorUiFamily.ZIKI -> ZIKI_CGM
            ManagedSensorUiFamily.GENERIC -> UNKNOWN
        }

        fun fromNativeKind(
            kind: Int,
            isSibionics2: Boolean = false,
        ): SensorTypeName = when (kind) {
            SensorSourceResolver.SENSOR_KIND_LIBRE2 -> LIBRE_2
            SensorSourceResolver.SENSOR_KIND_LIBRE3 -> LIBRE_3
            SensorSourceResolver.SENSOR_KIND_SIBIONICS ->
                if (isSibionics2) SIBIONICS_2 else SIBIONICS_GS1
            SensorSourceResolver.SENSOR_KIND_DEXCOM -> DEXCOM_G7
            SensorSourceResolver.SENSOR_KIND_ACCUCHEK -> ACCUCHEK_SMARTGUIDE
            SensorSourceResolver.SENSOR_KIND_CARESENS_AIR -> CARESENS_AIR
            SensorSourceResolver.SENSOR_KIND_AIDEX,
            LEGACY_AIDEX_STREAM_KIND -> AIDEX_LINX
            SensorSourceResolver.SENSOR_KIND_MQ -> MQ
            SensorSourceResolver.SENSOR_KIND_ICAN -> ICAN_I3
            SensorSourceResolver.SENSOR_KIND_ANYTIME -> ANYTIME
            SensorSourceResolver.SENSOR_KIND_OTTAI -> OTTAI_CGM
            SensorSourceResolver.SENSOR_KIND_NIGHTSCOUT -> NIGHTSCOUT
            SensorSourceResolver.SENSOR_KIND_MEDTRUM -> MEDTRUM_EASYSENSE
            SensorSourceResolver.SENSOR_KIND_BIOE -> BIOE_CGM
            SensorSourceResolver.SENSOR_KIND_SCGM -> SCGM_CGM
            SensorSourceResolver.SENSOR_KIND_NOVO -> NOVO_CGM
            SensorSourceResolver.SENSOR_KIND_ZIKI -> ZIKI_CGM
            else -> UNKNOWN
        }
    }
}
