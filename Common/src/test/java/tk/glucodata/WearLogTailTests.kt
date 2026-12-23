package tk.glucodata

import java.io.File
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The codec and the tail reader of [WearLogTail]. The transport around them is
 * the data layer's own awaited sends, so what is left to pin without a device
 * is the wire shape and the cut.
 */
class WearLogTailTests {

    @Test
    fun requestRoundTrips() {
        for (maxKb in listOf(1, WearLogTail.DEFAULT_MAX_KB, WearLogTail.MAX_MAX_KB)) {
            assertEquals(maxKb, WearLogTail.decodeRequest(WearLogTail.encodeRequest(maxKb)))
        }
    }

    @Test
    fun unusableRequestsAreRejected() {
        assertNull(WearLogTail.decodeRequest(null))
        assertNull(WearLogTail.decodeRequest(ByteArray(0)))
        assertNull(WearLogTail.decodeRequest(ByteArray(4)))
        // A future version must not be misread as today's.
        assertNull(WearLogTail.decodeRequest(byteArrayOf(2, 0, 50)))
        // Outside the declared clamp: the phone clamps before encoding, so the
        // watch never seeing these is what keeps the two ends in step.
        assertNull(WearLogTail.decodeRequest(byteArrayOf(1, 0, 0)))
        assertNull(WearLogTail.decodeRequest(byteArrayOf(1, 0x7F, 0xFF.toByte())))
    }

    @Test
    fun partRoundTrips() {
        val text = "12-23 01:02:03.456 I/Uploader posted\n"
        val part = WearLogTail.encodePart(
            text.toByteArray(StandardCharsets.UTF_8), 0, text.toByteArray(StandardCharsets.UTF_8).size,
            final = true, truncated = false,
        )
        val decoded = WearLogTail.decodePart(part)!!
        assertTrue(decoded.final)
        assertFalse(decoded.truncated)
        assertEquals(text, decoded.text)
    }

    @Test
    fun aPartThatIsNotFinalCarriesNoTruncatedNote() {
        val part = WearLogTail.encodePart("abc".toByteArray(), 0, 3, final = false, truncated = true)
        val decoded = WearLogTail.decodePart(part)!!
        assertFalse(decoded.final)
        assertTrue(decoded.truncated)
        assertEquals("abc", decoded.text)
    }

    @Test
    fun emptyContentIsOneEmptyFinalPart() {
        val part = WearLogTail.encodePart(ByteArray(0), 0, 0, final = true, truncated = false)
        val decoded = WearLogTail.decodePart(part)!!
        assertTrue(decoded.final)
        assertEquals("", decoded.text)
    }

    @Test
    fun unusablePartsAreRejected() {
        assertNull(WearLogTail.decodePart(null))
        assertNull(WearLogTail.decodePart(ByteArray(0)))
        assertNull(WearLogTail.decodePart(ByteArray(1)))
        assertNull(WearLogTail.decodePart(byteArrayOf(2, 1)))
    }

    @Test
    fun multiPartSplitsReassembleToTheWhole() {
        val content = buildString { repeat(2000) { append("line $it of the watch trace\n") } }
            .toByteArray(StandardCharsets.UTF_8)
        var offset = 0
        var finalSeen = false
        val assembled = StringBuilder()
        while (offset < content.size) {
            val length = minOf(WearLogTail.PART_BYTES, content.size - offset)
            val final = offset + length >= content.size
            val part = WearLogTail.encodePart(content, offset, length, final, false)
            val decoded = WearLogTail.decodePart(part)!!
            assertFalse("only the last part is final", finalSeen && !final)
            finalSeen = final
            assembled.append(decoded.text)
            offset += length
        }
        assertTrue("a 60 KB tail needs several parts", offset > WearLogTail.PART_BYTES)
        assertTrue(finalSeen)
        assertEquals(String(content, StandardCharsets.UTF_8), assembled.toString())
    }

    @Test
    fun readTailReturnsExactlyTheRequestedEnd() {
        val file = File.createTempFile("trace", ".log")
        try {
            val lines = (1..200).joinToString("") { "line $it\n" }
            file.writeText(lines)
            val tail = WearLogTail.readTail(file, 64)
            assertEquals(64, tail.size)
            assertEquals(lines.takeLast(64), String(tail, StandardCharsets.UTF_8))
        } finally {
            file.delete()
        }
    }

    @Test
    fun readTailOfASmallFileIsTheWholeFile() {
        val file = File.createTempFile("trace", ".log")
        try {
            file.writeText("short\n")
            assertArrayEquals("short\n".toByteArray(), WearLogTail.readTail(file, 64))
        } finally {
            file.delete()
        }
    }

    @Test
    fun readTailOfAnEmptyFileIsEmpty() {
        val file = File.createTempFile("trace", ".log")
        try {
            assertArrayEquals(ByteArray(0), WearLogTail.readTail(file, 64))
        } finally {
            file.delete()
        }
    }
}
