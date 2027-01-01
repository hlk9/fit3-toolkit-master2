package dev.fit3.koreader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.charset.StandardCharsets

class BleProtocolTest {

    private fun buildReplyFrame(seqId: Int, text: String, service: Int = BleProtocol.SERVICE_NOTICE): ByteArray {
        val textBytes = text.toByteArray(StandardCharsets.UTF_8)
        val body = ByteArray(4 + 9 + textBytes.size)
        body[0] = 0x00 // single data frame
        body[1] = 0x01 // stream 0, number 1
        body[2] = service.toByte()
        body[3] = service.toByte()
        body[4] = 0x8A.toByte()
        body[5] = 0x02
        body[6] = 0x01
        body[7] = (seqId and 0xFF).toByte()
        body[8] = ((seqId ushr 8) and 0xFF).toByte()
        body[9] = ((seqId ushr 16) and 0xFF).toByte()
        body[10] = ((seqId ushr 24) and 0xFF).toByte()
        body[11] = 0x0A
        body[12] = textBytes.size.toByte()
        System.arraycopy(textBytes, 0, body, 13, textBytes.size)

        val crc = BleProtocol.crc16Arc(body)
        val frame = ByteArray(2 + body.size + 2)
        frame[0] = body.size.toByte()
        frame[1] = body.size.toByte()
        System.arraycopy(body, 0, frame, 2, body.size)
        frame[frame.size - 2] = ((crc ushr 8) and 0xFF).toByte()
        frame[frame.size - 1] = (crc and 0xFF).toByte()
        return frame
    }

    @Test
    fun parsesNextAndPrev() {
        val parser = BleProtocol.FrameParser()
        val f1 = buildReplyFrame(BleProtocol.KR_SEQ_ID, BleProtocol.CMD_NEXT)
        val f2 = buildReplyFrame(BleProtocol.KR_SEQ_ID, BleProtocol.CMD_PREV)
        val bodies = parser.feed(f1 + f2)
        assertEquals(2, bodies.size)
        assertEquals(BleProtocol.CMD_NEXT, BleProtocol.extractReplyCommand(bodies[0]))
        assertEquals(BleProtocol.CMD_PREV, BleProtocol.extractReplyCommand(bodies[1]))
    }

    @Test
    fun handlesFragmentationAndGarbagePrefix() {
        val parser = BleProtocol.FrameParser()
        val garbage = byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0x01, 0x02)
        val frame = buildReplyFrame(BleProtocol.KR_SEQ_ID, BleProtocol.CMD_NEXT)
        val stream = garbage + frame

        val part1 = stream.copyOfRange(0, 10)
        val part2 = stream.copyOfRange(10, stream.size)
        assertEquals(0, parser.feed(part1, nowMs = 1000L).size)
        val out = parser.feed(part2, nowMs = 1050L)
        assertEquals(1, out.size)
        assertEquals(BleProtocol.CMD_NEXT, BleProtocol.extractReplyCommand(out[0]))
    }

    @Test
    fun ignoresOtherSeqIdAndOtherService() {
        val parser = BleProtocol.FrameParser()
        val wrongSeq = buildReplyFrame(0xFFFFFFFE.toInt(), BleProtocol.CMD_NEXT)
        val wrongSvc = buildReplyFrame(BleProtocol.KR_SEQ_ID, BleProtocol.CMD_NEXT, service = 9)
        val bodies = parser.feed(wrongSeq + wrongSvc)
        assertEquals(2, bodies.size)
        assertNull(BleProtocol.extractReplyCommand(bodies[0]))
        assertNull(BleProtocol.extractReplyCommand(bodies[1]))
    }

    @Test
    fun directScannerMatchesSplitAndWrappedCommand() {
        val scanner = BleProtocol.DirectCommandScanner()
        val raw = byteArrayOf(0x99.toByte(), 0x88.toByte()) +
            buildReplyFrame(BleProtocol.KR_SEQ_ID, BleProtocol.CMD_PREV) +
            byteArrayOf(0x77)
        val first = raw.copyOfRange(0, 12)
        val second = raw.copyOfRange(12, raw.size)
        assertEquals(emptyList<String>(), scanner.feed(first, nowMs = 1000L))
        assertEquals(listOf(BleProtocol.CMD_PREV), scanner.feed(second, nowMs = 1050L))
    }

    @Test
    fun parsesAndScansFrontlightToggle() {
        val frame = buildReplyFrame(BleProtocol.KR_SEQ_ID, BleProtocol.CMD_LIGHT)
        val bodies = BleProtocol.FrameParser().feed(frame)
        assertEquals(1, bodies.size)
        assertEquals(BleProtocol.CMD_LIGHT, BleProtocol.extractReplyCommand(bodies[0]))

        val scanner = BleProtocol.DirectCommandScanner()
        assertEquals(listOf(BleProtocol.CMD_LIGHT), scanner.feed(frame, nowMs = 2000L))
    }
}
