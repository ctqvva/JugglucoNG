// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata.drivers.caresens

internal object CareSensAirFactoryConfig {
    const val PACKED_BYTES = 446
    private const val HEADER_BYTES = 72
    private const val CONFIG_BYTES = 434
    private const val STABILIZATION_OFFSET = 53
    const val START_OFFSET = 442
    const val RECORD_INTERVAL_SECONDS = 300L
    const val MAX_SEQUENCE = 4608L // Legacy allocates 16 days of five-minute readings.

    /**
     * Apply the v2+ continuation copy limits from air/java.cpp. The checksum
     * covers transport data including bytes that do not belong to DeviceInfo.
     * The three trailing fields are supplied independently by the C0 start reply.
     */
    fun pack(
        transfer: CareSensAirInfoAssembler.Result.Verified,
        startInfo: CareSensAirProtocol.StartInfo,
        startSeconds: Long,
    ): ByteArray {
        require(transfer.header.libraryVersion >= 2) { "Unsupported factory library version" }
        require(transfer.header.cgmDataInterval.toLong() == RECORD_INTERVAL_SECONDS) { "Unexpected record interval" }
        require(transfer.header.slope100 > 0f && transfer.header.minGlucose < transfer.header.maxGlucose) {
            "Invalid factory calibration scale"
        }
        require(startSeconds in 1..0xFFFFFFFFL && startInfo.eapp > 0f && startInfo.vref > 0f) {
            "Invalid CareSens Air start information"
        }

        val payload = transfer.payloadWithChecksum()
        val packed = payload.copyOf(HEADER_BYTES).copyOf(PACKED_BYTES)
        var source = transfer.headerPayloadSize
        var destination = HEADER_BYTES
        for (size in transfer.continuationDataSizes()) {
            val legacyLimit = if (destination == HEADER_BYTES) 157 else 205
            val count = minOf(size, legacyLimit, CONFIG_BYTES - destination)
            payload.copyInto(packed, destination, source, source + count)
            source += size
            destination += count
        }
        require(destination == CONFIG_BYTES) { "Incomplete factory calibration parameters" }
        packed.littleEndian()
            .putShort(STABILIZATION_OFFSET, 1800)
            .putFloat(CONFIG_BYTES, startInfo.vref)
            .putFloat(CONFIG_BYTES + Float.SIZE_BYTES, startInfo.eapp)
            .putInt(START_OFFSET, startSeconds.toInt())
        return packed
    }
}
