package tk.glucodata.drivers.aidex

/** Only successfully stored, direct local BLE readings enter the optional Wear outbox. */
internal object AiDexWearUploadPolicy {
    fun shouldOffer(directBle: Boolean, origin: Int, nativeResult: Long?): Boolean =
        directBle && origin == AiDexSourceSample.LIVE &&
            nativeResult != null && nativeResult != 0L && nativeResult != 1L
}
