// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata.drivers.caresens

import tk.glucodata.drivers.caresens.calibration.CareSensAirCalibration
import tk.glucodata.drivers.caresens.calibration.CareSensAirCalibrationState
import tk.glucodata.drivers.caresens.calibration.CareSensAirFactoryParameters
import tk.glucodata.drivers.caresens.calibration.CareSensAirVendorState

internal data class CareSensAirOutput(
    val sequence: Int,
    val timestampSeconds: Long,
    val glucoseMgdl: Double,
    val rate: Double,
    val error: Int,
    val stage: Int,
    val historySequences: List<Int> = emptyList(),
    val historyMgdl: List<Double> = emptyList(),
    val exact: Boolean = true,
) {
    val usable: Boolean
        get() = exact && stage != 2 && error == 0 && glucoseMgdl.isFinite() && glucoseMgdl > 35.0 && glucoseMgdl < 505.0
}

internal fun interface CareSensAirEngine {
    fun process(sequence: Int, timestampSeconds: Long, samples: IntArray, temperature: Double): CareSensAirOutput
}

internal fun openCareSensAirEngine(config: CareSensAirJournal.Config): CareSensAirEngine {
    val parameters = checkedAirParameters(config.packed)
    val state = config.checkpoint?.let { CareSensAirVendorState.read(it, parameters) }
        ?: CareSensAirCalibrationState()
    return openCareSensAirEngine(parameters, state)
}

/** The native reader checks the legacy clock, raw/final cursor and history edge before returning bytes. */
internal fun legacyAirConfig(
    bytes: ByteArray,
    expectedStart: Long,
    historyThrough: Int,
): CareSensAirJournal.Config? = runCatching {
    val packedSize = CareSensAirFactoryConfig.PACKED_BYTES
    require(bytes.size == packedSize + CareSensAirVendorState.SIZE)
    val packed = bytes.copyOfRange(0, packedSize)
    checkedAirParameters(packed)
    val config = CareSensAirJournal.Config(packed, ByteArray(0), IntArray(0), historyThrough,
        bytes.copyOfRange(packedSize, bytes.size))
    require(config.startSeconds == expectedStart && expectedStart > 0)
    config
}.getOrNull()

private fun checkedAirParameters(packed: ByteArray): CareSensAirFactoryParameters {
    val parameters = CareSensAirFactoryParameters.fromDeviceBlock(packed)
    require(parameters.valid && parameters.slope100.isFinite() && parameters.vref.isFinite() && parameters.eapp.isFinite()) {
        "Unsupported CareSens Air factory parameters"
    }
    return parameters
}

internal fun openCareSensAirEngine(
    parameters: CareSensAirFactoryParameters,
    state: CareSensAirCalibrationState = CareSensAirCalibrationState(),
): CareSensAirEngine {
    val engine = CareSensAirCalibration(parameters, state)
    return CareSensAirEngine { sequence, time, samples, temperature ->
        val output = engine.process(CareSensAirCalibration.Record(sequence, time, samples, temperature))
        CareSensAirOutput(output.sequenceFinal, output.timeSeconds, output.glucose, output.trend,
            output.errorCode, output.dataType, output.historySequence.toList(), output.history.toList(), output.exact)
    }
}
