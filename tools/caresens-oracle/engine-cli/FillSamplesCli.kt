// Batch entry point for autonomous_fill_probe.py. The probe supplies waveform
// pairs and verifies the production synthesizer's integer ADCs and temperatures.
import java.nio.ByteBuffer
import java.nio.ByteOrder
import tk.glucodata.drivers.caresens.calibration.CareSensAirCalibration
import tk.glucodata.drivers.caresens.calibration.CareSensAirRecordFill

fun main() {
    val input = ByteBuffer.wrap(System.`in`.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
    val cases = input.int
    val output = ByteBuffer.allocate(cases * 3 * (8 + 60)).order(ByteOrder.LITTLE_ENDIAN)
    repeat(cases) {
        val gap = input.short.toLong()
        val previousTemperature = input.double
        val temperature = input.double
        val previous = IntArray(30) { input.short.toInt() and 0xffff }
        val adc = IntArray(30) { input.short.toInt() and 0xffff }
        val means = DoubleArray(3)
        CareSensAirRecordFill.blockMeans(previous, means)
        val record = CareSensAirCalibration.Record(2, gap, adc, temperature)
        val fills = CareSensAirRecordFill.synthesize(record, 0, previousTemperature, means, CareSensAirRecordFill.count(gap))
        for (fill in fills) {
            output.putDouble(fill.record.temperatureC)
            for (sample in fill.record.adc) output.putShort(sample.toShort())
        }
    }
    System.out.write(output.array(), 0, output.position())
}
