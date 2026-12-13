// SPDX-License-Identifier: GPL-3.0-or-later
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import tk.glucodata.drivers.caresens.CareSensAirEngine
import tk.glucodata.drivers.caresens.CareSensAirJournal
import tk.glucodata.drivers.caresens.CareSensAirOutput
import tk.glucodata.drivers.caresens.CareSensAirSession
import tk.glucodata.drivers.caresens.legacyAirConfig
import tk.glucodata.drivers.caresens.openCareSensAirEngine

/** Host wire replay. Runs the same parser, journal, engine factory and session as the GATT callback. */
fun main() {
    val input = ByteBuffer.wrap(System.`in`.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
    val count = input.int
    val restart = input.int
    val historyEdge = input.int
    val start = input.long
    val packed = ByteArray(446).also { input.get(it) }
    val checkpoint = ByteArray(input.int).also { input.get(it) }
    val config = if (checkpoint.isEmpty()) {
        CareSensAirJournal.Config(packed, ByteArray(0), IntArray(0), historyEdge)
    } else {
        checkNotNull(legacyAirConfig(packed + checkpoint, start, historyEdge))
    }
    val directory = Files.createTempDirectory("managed-air-wire").toFile()
    try {
        val journal = CareSensAirJournal(directory, "kotlin-calibration-v1", "synthetic")
        journal.saveConfig(config)
        var observed: CareSensAirOutput? = null
        fun restore(): CareSensAirSession {
            val stored = checkNotNull(journal.loadConfig())
            val engine = openCareSensAirEngine(stored)
            val startNanos = System.nanoTime()
            return CareSensAirSession(journal, stored, CareSensAirEngine { seq, time, adc, temp ->
                engine.process(seq, time, adc, temp).also { observed = it }
            }).also {
                it.recover()
                System.err.println("replay ${it.cursor - stored.initialCursor} raw sequence span in ${(System.nanoTime() - startNanos) / 1_000_000} ms")
            }
        }

        var session = restore()
        var batchCount = 0
        var batchIndex = 0
        DataOutputStream(System.out.buffered()).use { out ->
            repeat(count) { i ->
                if (i == restart) {
                    session = restore()
                    batchCount = 0
                    batchIndex = 0
                }
                val received = input.long
                val announced = input.int
                if (announced >= 0) {
                    batchCount = announced
                    batchIndex = 0
                }
                val frame = ByteArray(84).also { input.get(it) }
                observed = null
                val arrival = session.receive(frame, received, batchCount, ++batchIndex, allowGap = true) as CareSensAirSession.Arrival.Accepted
                val value = observed
                out.writeInt(session.cursor)
                out.writeBoolean(value != null)
                out.writeBoolean(arrival.computed != null)
                out.writeInt(value?.sequence ?: 0)
                out.writeLong(value?.timestampSeconds ?: 0)
                out.writeInt(value?.stage ?: 0)
                out.writeInt(value?.error ?: 0)
                out.writeDouble(value?.glucoseMgdl ?: Double.NaN)
                out.writeDouble(value?.rate ?: Double.NaN)
                repeat(6) { out.writeInt(value?.historySequences?.get(it) ?: 0) }
                repeat(6) { out.writeDouble(value?.historyMgdl?.get(it) ?: Double.NaN) }
            }
        }
        check(!input.hasRemaining())
    } finally {
        directory.deleteRecursively()
    }
}
