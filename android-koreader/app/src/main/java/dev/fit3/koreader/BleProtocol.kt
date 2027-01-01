package dev.fit3.koreader

import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Samsung Galaxy Fit3 BLE accessory frame parser (docs/ble.md).
 *
 * Frame layout:
 * - prefix:
 *   - bodyLen <= 255: [L, L]
 *   - bodyLen > 255:  [Lhi, Llo, crc16Hi(Lhi,Llo), crc16Lo(Lhi,Llo)]
 * - body:
 *   - byte 0: flags (bits 7..6 != 0 => control frame; bits 2..1 => kind: 0 single, 1 first, 2 cont, 3 last)
 *   - byte 1: (stream << 5) | number
 *   - for kind 0 or 1: byte 2 = service, byte 3 = service, bytes 4.. = message
 * - trailer:
 *   - crc16-ARC(body), 2 bytes big-endian
 *
 * Service 7 reply message (from send_reply_frame(seq_id, text, len)):
 *   8A 02 01 <seqId u32 LE> 0A <len u8> <text bytes>
 */
object BleProtocol {
    val SERVICE_UUID: UUID = UUID.fromString("00001a1a-0000-1000-8000-00805f9b34fb")
    val NOTIFY_CHAR_UUID: UUID = UUID.fromString("797ae4e9-2e58-4fe8-b48d-b5c79599fb9b")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val SERVICE_NOTICE = 7
    const val KR_SEQ_ID: Int = 0xFFFFFFFC.toInt()

    const val CMD_NEXT = "KR:NEXT"
    const val CMD_PREV = "KR:PREV"
    const val CMD_LIGHT = "KR:FL"

    private const val MAX_BODY_LEN = 2048
    private const val MAX_BUFFER_LEN = 4096
    private const val DIRECT_BUF_CAP = 512
    private const val IDLE_RESET_MS = 1500L

    private val SIGNATURE_PREFIX = byteArrayOf(
        0x8A.toByte(), 0x02, 0x01,
        (KR_SEQ_ID and 0xFF).toByte(),
        ((KR_SEQ_ID ushr 8) and 0xFF).toByte(),
        ((KR_SEQ_ID ushr 16) and 0xFF).toByte(),
        ((KR_SEQ_ID ushr 24) and 0xFF).toByte(),
        0x0A,
    )

    private val DIRECT_NEXT = SIGNATURE_PREFIX + byteArrayOf(CMD_NEXT.length.toByte()) + CMD_NEXT.toByteArray(StandardCharsets.UTF_8)
    private val DIRECT_PREV = SIGNATURE_PREFIX + byteArrayOf(CMD_PREV.length.toByte()) + CMD_PREV.toByteArray(StandardCharsets.UTF_8)
    private val DIRECT_LIGHT = SIGNATURE_PREFIX + byteArrayOf(CMD_LIGHT.length.toByte()) + CMD_LIGHT.toByteArray(StandardCharsets.UTF_8)
    private val DIRECT_PATTERNS = listOf(
        CMD_NEXT to DIRECT_NEXT,
        CMD_PREV to DIRECT_PREV,
        CMD_LIGHT to DIRECT_LIGHT,
    )
    private val MIN_DIRECT_LEN = DIRECT_PATTERNS.minOf { it.second.size }
    private val MAX_DIRECT_LEN = DIRECT_PATTERNS.maxOf { it.second.size }

    fun toHex(data: ByteArray, maxBytes: Int = 40): String {
        if (data.isEmpty()) return ""
        val n = data.size.coerceAtMost(maxBytes)
        val sb = StringBuilder(n * 3)
        for (i in 0 until n) {
            if (i > 0) sb.append(' ')
            val v = data[i].toInt() and 0xFF
            sb.append("0123456789ABCDEF"[v ushr 4])
            sb.append("0123456789ABCDEF"[v and 0x0F])
        }
        if (data.size > maxBytes) sb.append(" ...")
        return sb.toString()
    }

    /** Short diagnostic summary of a parsed frame body. */
    fun describeBody(body: ByteArray): String {
        if (body.isEmpty()) return "empty"
        val flags = body[0].toInt() and 0xFF
        val isCtrl = (flags and 0xC0) != 0
        val kind = (flags ushr 1) and 0x03
        val svc = if (!isCtrl && (kind == 0 || kind == 1) && body.size >= 4) {
            "${body[2].toInt() and 0xFF}/${body[3].toInt() and 0xFF}"
        } else {
            "-"
        }
        return "len=${body.size} f=0x${flags.toString(16)} k=$kind svc=$svc hex=${toHex(body, 20)}"
    }

    /** CRC-16/ARC: reflected polynomial 0xA001, initial value 0x0000. */
    fun crc16Arc(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        var crc = 0
        val end = offset + length
        for (i in offset until end) {
            crc = crc xor (data[i].toInt() and 0xFF)
            repeat(8) {
                crc = if ((crc and 1) != 0) (crc ushr 1) xor 0xA001 else crc ushr 1
            }
        }
        return crc and 0xFFFF
    }

    /**
     * Returns the UTF-8 payload string if [body] is a single/first service 7 reply message
     * carrying [expectedSeqId], or null otherwise.
     */
    fun extractReplyCommand(body: ByteArray, expectedSeqId: Int = KR_SEQ_ID): String? {
        if (body.size < 4) return null
        val flags = body[0].toInt() and 0xFF
        if ((flags and 0xC0) != 0) return null                   // control frame
        val kind = (flags ushr 1) and 0x03
        if (kind != 0 && kind != 1) return null                  // single or first only
        val service = body[2].toInt() and 0xFF
        val serviceRepeat = body[3].toInt() and 0xFF
        if (service != serviceRepeat || service != SERVICE_NOTICE) return null

        val msgOff = 4
        if (body.size < msgOff + 9) return null
        if ((body[msgOff].toInt() and 0xFF) != 0x8A ||
            (body[msgOff + 1].toInt() and 0xFF) != 0x02 ||
            (body[msgOff + 2].toInt() and 0xFF) != 0x01
        ) return null

        val seqId = (body[msgOff + 3].toInt() and 0xFF) or
            ((body[msgOff + 4].toInt() and 0xFF) shl 8) or
            ((body[msgOff + 5].toInt() and 0xFF) shl 16) or
            ((body[msgOff + 6].toInt() and 0xFF) shl 24)
        if (seqId != expectedSeqId) return null

        if ((body[msgOff + 7].toInt() and 0xFF) != 0x0A) return null
        val textLen = body[msgOff + 8].toInt() and 0xFF
        if (body.size < msgOff + 9 + textLen) return null
        return String(body, msgOff + 9, textLen, StandardCharsets.UTF_8)
    }

    /**
     * Low-allocation fallback scanner for the exact service-7 reply signature in a raw BLE stream.
     * Uses a reusable buffer and only retains enough trailing bytes to catch split notifications.
     */
    class DirectCommandScanner {
        private val buf = ByteArray(DIRECT_BUF_CAP)
        private var bufLen = 0
        private var lastFeedMs = 0L

        @Synchronized
        fun reset() {
            bufLen = 0
            lastFeedMs = 0L
        }

        @Synchronized
        fun feed(chunk: ByteArray, nowMs: Long = System.currentTimeMillis()): List<String> {
            if (chunk.isEmpty()) return emptyList()
            if (bufLen > 0 && lastFeedMs > 0L && nowMs - lastFeedMs > IDLE_RESET_MS) {
                bufLen = 0
            }
            lastFeedMs = nowMs

            // Zero-copy fast path when no pending tail is buffered.
            val data: ByteArray
            val totalLen: Int
            if (bufLen == 0) {
                data = chunk
                totalLen = chunk.size
            } else {
                totalLen = appendToFixedBuffer(buf, bufLen, chunk)
                data = buf
            }

            if (totalLen < MIN_DIRECT_LEN) {
                if (data === chunk) {
                    bufLen = appendToFixedBuffer(buf, 0, chunk)
                } else {
                    bufLen = totalLen
                }
                return emptyList()
            }

            var found: ArrayList<String>? = null
            var pos = 0
            while (pos <= totalLen - MIN_DIRECT_LEN) {
                var matchedLen = 0
                for ((cmd, pattern) in DIRECT_PATTERNS) {
                    if (matchesAt(data, totalLen, pos, pattern)) {
                        if (found == null) found = ArrayList(2)
                        found.add(cmd)
                        matchedLen = pattern.size
                        break
                    }
                }
                pos += if (matchedLen > 0) matchedLen else 1
            }

            // Keep only tail bytes needed to detect a command split across two notifications.
            val keep = (MAX_DIRECT_LEN - 1).coerceAtMost(totalLen)
            val tailStart = pos.coerceAtLeast(totalLen - keep)
            val newLen = totalLen - tailStart
            if (newLen > 0) {
                System.arraycopy(data, tailStart, buf, 0, newLen)
            }
            bufLen = newLen
            return found ?: emptyList()
        }

        private fun matchesAt(hay: ByteArray, hayLen: Int, offset: Int, needle: ByteArray): Boolean {
            if (offset + needle.size > hayLen) return false
            for (i in needle.indices) {
                if (hay[offset + i] != needle[i]) return false
            }
            return true
        }
    }

    /**
     * Low-allocation streaming parser that handles fragmented or concatenated BLE notifications
     * and resynchronises on a valid CRC-16/ARC. Uses a reusable backing buffer plus a zero-copy
     * fast path when the buffer is empty.
     */
    class FrameParser {
        private val buf = ByteArray(MAX_BUFFER_LEN)
        private var bufLen = 0
        private var lastFeedMs = 0L

        @Synchronized
        fun reset() {
            bufLen = 0
            lastFeedMs = 0L
        }

        @Synchronized
        fun feed(chunk: ByteArray, nowMs: Long = System.currentTimeMillis()): List<ByteArray> {
            if (chunk.isEmpty()) return emptyList()
            if (bufLen > 0 && lastFeedMs > 0L && nowMs - lastFeedMs > IDLE_RESET_MS) {
                bufLen = 0
            }
            lastFeedMs = nowMs

            val data: ByteArray
            val totalLen: Int
            if (bufLen == 0) {
                data = chunk
                totalLen = chunk.size
            } else {
                totalLen = appendToFixedBuffer(buf, bufLen, chunk)
                data = buf
            }

            var frames: ArrayList<ByteArray>? = null
            var pos = 0
            while (pos + 2 <= totalLen) {
                val b0 = data[pos].toInt() and 0xFF
                val b1 = data[pos + 1].toInt() and 0xFF

                // Case 1: short frame prefix [L, L] (1..255 bytes)
                if (b0 == b1 && b0 > 0) {
                    val bodyLen = b0
                    val frameLen = 2 + bodyLen + 2
                    if (pos + frameLen > totalLen) break
                    val expected = be16(data, pos + 2 + bodyLen)
                    val actual = crc16Arc(data, pos + 2, bodyLen)
                    if (actual == expected) {
                        if (frames == null) frames = ArrayList(2)
                        frames.add(data.copyOfRange(pos + 2, pos + 2 + bodyLen))
                        pos += frameLen
                        continue
                    }
                    pos += 1
                    continue
                }

                // Case 2: extended frame prefix [Lhi, Llo, crcHi, crcLo] (256..MAX_BODY_LEN)
                if (pos + 4 <= totalLen) {
                    val extLen = (b0 shl 8) or b1
                    val headerCrc = be16(data, pos + 2)
                    if (extLen in 256..MAX_BODY_LEN && crc16Arc(data, pos, 2) == headerCrc) {
                        val frameLen = 4 + extLen + 2
                        if (pos + frameLen > totalLen) break
                        val expected = be16(data, pos + 4 + extLen)
                        val actual = crc16Arc(data, pos + 4, extLen)
                        if (actual == expected) {
                            if (frames == null) frames = ArrayList(2)
                            frames.add(data.copyOfRange(pos + 4, pos + 4 + extLen))
                            pos += frameLen
                            continue
                        }
                    }
                } else {
                    // Wait for 2 more bytes only if these 2 bytes could start an extended header.
                    val possibleExtLen = (b0 shl 8) or b1
                    if (possibleExtLen in 256..MAX_BODY_LEN) break
                }

                pos += 1
            }

            val remaining = totalLen - pos
            if (remaining > 0) {
                val copyLen = remaining.coerceAtMost(buf.size)
                val copyStart = totalLen - copyLen
                System.arraycopy(data, copyStart, buf, 0, copyLen)
                bufLen = copyLen
            } else {
                bufLen = 0
            }
            return frames ?: emptyList()
        }

        private fun be16(data: ByteArray, offset: Int): Int =
            ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
    }

    /** Appends [chunk] to fixed buffer [dst] (dropping oldest bytes on overflow) and returns new length. */
    private fun appendToFixedBuffer(dst: ByteArray, curLen: Int, chunk: ByteArray): Int {
        val cap = dst.size
        if (chunk.size >= cap) {
            System.arraycopy(chunk, chunk.size - cap, dst, 0, cap)
            return cap
        }
        val overflow = (curLen + chunk.size) - cap
        val writeAt = if (overflow > 0) {
            val keep = curLen - overflow
            System.arraycopy(dst, overflow, dst, 0, keep)
            keep
        } else {
            curLen
        }
        System.arraycopy(chunk, 0, dst, writeAt, chunk.size)
        return writeAt + chunk.size
    }
}
