package com.meta.wearable.dat.externalsampleapps.cameraaccess.diagnostics

/*
 * Pure Kotlin vehicle-network decoding for Phase 14 (no android.* imports; JVM-checked in
 * jvm-checks/DiagnosticsChecks.kt). Adapter-independent: an adapter driver supplies frames/messages.
 * Implemented from the public structure of SAE J1939-21/-73, SAE J1587/J1708, ISO 15765-2 and
 * ISO 14229; NOT validated against a real vehicle or adapter.
 */

private fun u8(b: Byte): Int = b.toInt() and 0xFF

/** A 29-bit J1939 CAN identifier split into its fields (J1939-21). */
data class J1939Id(val priority: Int, val pgn: Int, val sourceAddress: Int, val destinationAddress: Int) {
    val raw: Int
        get() {
            val pf = (pgn shr 8) and 0xFF
            val ps = if (pf < 240) destinationAddress else pgn and 0xFF
            return (priority shl 26) or ((pgn and 0x30000) shl 8) or (pf shl 16) or (ps shl 8) or sourceAddress
        }

    companion object {
        const val GLOBAL = 0xFF

        fun parse(id: Int): J1939Id {
            require(id in 0..0x1FFFFFFF) { "not a 29-bit identifier" }
            val priority = (id shr 26) and 0x7
            val dpBits = (id shr 24) and 0x3 // EDP, DP
            val pf = (id shr 16) and 0xFF
            val ps = (id shr 8) and 0xFF
            val sa = id and 0xFF
            return if (pf < 240) {
                J1939Id(priority, (dpBits shl 16) or (pf shl 8), sa, ps)
            } else {
                J1939Id(priority, (dpBits shl 16) or (pf shl 8) or ps, sa, GLOBAL)
            }
        }
    }
}

object J1939Pgn {
    const val REQUEST = 59904 // 0xEA00
    const val TP_CM = 60416 // 0xEC00
    const val TP_DT = 60160 // 0xEB00
    const val DM1 = 65226 // active DTCs
    const val DM2 = 65227 // previously active DTCs
    const val DM3 = 65228 // clear previously active DTCs
    const val DM11 = 65235 // clear active DTCs

    fun isPdu1(pgn: Int): Boolean = ((pgn shr 8) and 0xFF) < 240
}

enum class LampState { OFF, ON, ERROR, NOT_AVAILABLE }

data class J1939Lamps(val malfunction: LampState, val redStop: LampState, val amberWarning: LampState, val protect: LampState)

/** [conversionMethod] 1 means a pre-version-4 SPN encoding; the SPN may then be wrong and must be flagged. */
data class J1939Dtc(val spn: Int, val fmi: Int, val occurrenceCount: Int?, val conversionMethod: Int)

data class J1939DmMessage(val lamps: J1939Lamps, val dtcs: List<J1939Dtc>)

object J1939Dm {
    private fun lamp(bits: Int) = when (bits and 0x3) {
        0 -> LampState.OFF
        1 -> LampState.ON
        2 -> LampState.ERROR
        else -> LampState.NOT_AVAILABLE
    }

    /** Decodes DM1/DM2 data (J1939-73). Returns null for malformed payloads. */
    fun decode(data: ByteArray): J1939DmMessage? {
        if (data.size < 6 || data.size > 1785) return null
        val b0 = u8(data[0])
        val lamps = J1939Lamps(lamp(b0 shr 6), lamp(b0 shr 4), lamp(b0 shr 2), lamp(b0))
        val dtcs = mutableListOf<J1939Dtc>()
        var i = 2
        while (i + 4 <= data.size) {
            val b2 = u8(data[i]); val b3 = u8(data[i + 1]); val b4 = u8(data[i + 2]); val b5 = u8(data[i + 3])
            i += 4
            if (b2 == 0xFF && b3 == 0xFF && b4 == 0xFF && b5 == 0xFF) continue // padding
            val spn = b2 or (b3 shl 8) or ((b4 shr 5) shl 16)
            val fmi = b4 and 0x1F
            if (spn == 0 && fmi == 0) continue // "no active DTCs" placeholder
            val oc = b5 and 0x7F
            dtcs += J1939Dtc(spn, fmi, if (oc == 0x7F) null else oc, b5 shr 7)
        }
        return J1939DmMessage(lamps, dtcs)
    }

    /** Request PGN payload (three bytes, little-endian). */
    fun requestPayload(pgn: Int): ByteArray {
        require(pgn in 0..0x3FFFF) { "PGN out of range" }
        return byteArrayOf(pgn.toByte(), (pgn shr 8).toByte(), (pgn shr 16).toByte())
    }

    fun requestedPgn(payload: ByteArray): Int? =
        if (payload.size == 3) u8(payload[0]) or (u8(payload[1]) shl 8) or (u8(payload[2]) shl 16) else null
}

/**
 * Receive-only reassembly of J1939 broadcast (BAM) multi-packet messages, one per source address.
 * RTS/CTS sessions need an active responder and are left to the adapter driver.
 */
class J1939BamAssembler(private val timeoutMillis: Long = 750) {
    private class Session(val pgn: Int, val size: Int, val packets: Int, val buffer: ByteArray, var next: Int, var lastAt: Long)

    private val sessions = HashMap<Int, Session>()

    /** Returns (pgn, data) when a message completes. Malformed or out-of-order traffic drops the session. */
    fun accept(id: J1939Id, data: ByteArray, nowMillis: Long): Pair<Int, ByteArray>? {
        sessions.entries.removeAll { nowMillis - it.value.lastAt > timeoutMillis }
        if (data.size != 8) return null
        when (id.pgn) {
            J1939Pgn.TP_CM -> {
                if (u8(data[0]) == 32) { // BAM
                    val size = u8(data[1]) or (u8(data[2]) shl 8)
                    val packets = u8(data[3])
                    val pgn = u8(data[5]) or (u8(data[6]) shl 8) or (u8(data[7]) shl 16)
                    if (size !in 9..1785 || packets != (size + 6) / 7) {
                        sessions.remove(id.sourceAddress)
                        return null
                    }
                    sessions[id.sourceAddress] = Session(pgn, size, packets, ByteArray(packets * 7), 1, nowMillis)
                } else if (u8(data[0]) == 255) {
                    sessions.remove(id.sourceAddress)
                }
            }
            J1939Pgn.TP_DT -> {
                val s = sessions[id.sourceAddress] ?: return null
                val seq = u8(data[0])
                if (seq != s.next) {
                    sessions.remove(id.sourceAddress)
                    return null
                }
                data.copyInto(s.buffer, (seq - 1) * 7, 1, 8)
                s.next += 1
                s.lastAt = nowMillis
                if (seq == s.packets) {
                    sessions.remove(id.sourceAddress)
                    return s.pgn to s.buffer.copyOf(s.size)
                }
            }
        }
        return null
    }
}

/** One J1587 parameter; [pid] is 0..511 (page 2 PIDs are 256 + n). */
data class J1587Parameter(val pid: Int, val data: ByteArray) {
    override fun equals(other: Any?) = other is J1587Parameter && pid == other.pid && data.contentEquals(other.data)
    override fun hashCode() = 31 * pid + data.contentHashCode()
}

data class J1587Message(val mid: Int, val parameters: List<J1587Parameter>)

/** J1587 PID 194 entry. [isSid] means [code] is a subsystem identifier, otherwise a PID. */
data class J1587Fault(val code: Int, val isSid: Boolean, val fmi: Int, val active: Boolean, val occurrenceCount: Int?)

object J1587 {
    const val MAX_MESSAGE = 21
    const val PID_FAULTS = 194

    fun checksumValid(message: ByteArray): Boolean =
        message.size >= 2 && (message.fold(0) { acc, b -> acc + u8(b) } and 0xFF) == 0

    /** Parses a J1708 message including its trailing checksum. Returns null if malformed. */
    fun parse(message: ByteArray): J1587Message? {
        if (message.size < 2 || message.size > MAX_MESSAGE || !checksumValid(message)) return null
        val end = message.size - 1
        val params = mutableListOf<J1587Parameter>()
        var i = 1
        var page = 0
        while (i < end) {
            val pid = u8(message[i++])
            if (pid == 255) { // next PID is on page 2
                page = 256
                continue
            }
            val len = when {
                pid < 128 -> 1
                pid < 192 -> 2
                pid == 254 -> return null // proprietary data-link escape: not interpreted
                else -> {
                    if (i >= end) return null
                    u8(message[i++])
                }
            }
            if (i + len > end) return null
            params += J1587Parameter(page + pid, message.copyOfRange(i, i + len))
            i += len
            page = 0
        }
        return J1587Message(u8(message[0]), params)
    }

    fun faults(parameter: J1587Parameter): List<J1587Fault>? {
        if (parameter.pid != PID_FAULTS) return null
        val d = parameter.data
        val out = mutableListOf<J1587Fault>()
        var i = 0
        while (i < d.size) {
            if (i + 2 > d.size) return null
            val code = u8(d[i]); val ch = u8(d[i + 1])
            i += 2
            val hasCount = (ch and 0x80) != 0
            val count = if (hasCount) {
                if (i >= d.size) return null
                u8(d[i++])
            } else null
            val page2 = (ch and 0x10) != 0
            out += J1587Fault(code + if (page2) 256 else 0, (ch and 0x20) != 0, ch and 0x0F, (ch and 0x40) == 0, count)
        }
        return out
    }
}

/** ISO 15765-2 transport over classic 8-byte CAN frames (no CAN FD, no extended addressing). */
object IsoTp {
    const val MAX_LENGTH = 4095

    /** Splits [payload] into SF or FF+CF frames padded with 0xAA. Flow-control pacing is the sender's job. */
    fun segment(payload: ByteArray): List<ByteArray> {
        require(payload.isNotEmpty() && payload.size <= MAX_LENGTH) { "ISO-TP payload size" }
        if (payload.size <= 7) {
            return listOf(ByteArray(8) { if (it == 0) payload.size.toByte() else payload.getOrElse(it - 1) { 0xAA.toByte() } })
        }
        val frames = mutableListOf<ByteArray>()
        val ff = ByteArray(8)
        ff[0] = (0x10 or (payload.size shr 8)).toByte()
        ff[1] = payload.size.toByte()
        payload.copyInto(ff, 2, 0, 6)
        frames += ff
        var offset = 6
        var seq = 1
        while (offset < payload.size) {
            val cf = ByteArray(8) { 0xAA.toByte() }
            cf[0] = (0x20 or (seq and 0xF)).toByte()
            val n = minOf(7, payload.size - offset)
            payload.copyInto(cf, 1, offset, offset + n)
            frames += cf
            offset += n
            seq += 1
        }
        return frames
    }

    sealed class FlowControl {
        data class Continue(val blockSize: Int, val separationMillis: Int) : FlowControl()
        object Wait : FlowControl()
        object Overflow : FlowControl()
    }

    fun parseFlowControl(frame: ByteArray): FlowControl? {
        if (frame.size < 3 || (u8(frame[0]) shr 4) != 3) return null
        return when (u8(frame[0]) and 0xF) {
            0 -> {
                val st = u8(frame[2])
                // 0xF1..0xF9 are 100..900 µs: round up to 1 ms; reserved values are treated as 127 ms.
                val ms = when (st) { in 0..0x7F -> st; in 0xF1..0xF9 -> 1; else -> 127 }
                FlowControl.Continue(u8(frame[1]), ms)
            }
            1 -> FlowControl.Wait
            2 -> FlowControl.Overflow
            else -> null
        }
    }

    /** Builds the receiver's flow-control frame (continue, no block limit, no separation time). */
    fun clearToSend(): ByteArray = byteArrayOf(0x30, 0, 0, 0xAA.toByte(), 0xAA.toByte(), 0xAA.toByte(), 0xAA.toByte(), 0xAA.toByte())

    /** Reassembles one inbound message; [accept] returns the payload when complete. */
    class Receiver(private val maxLength: Int = MAX_LENGTH) {
        private var buffer: ByteArray? = null
        private var filled = 0
        private var nextSeq = 1

        /** True after a first frame: the caller must send [clearToSend]. */
        var needsFlowControl = false
            private set

        fun accept(frame: ByteArray): ByteArray? {
            needsFlowControl = false
            if (frame.isEmpty()) return null
            val pci = u8(frame[0])
            when (pci shr 4) {
                0 -> {
                    buffer = null
                    val len = pci and 0xF
                    if (len == 0 || len > 7 || len > frame.size - 1) return null
                    return frame.copyOfRange(1, 1 + len)
                }
                1 -> {
                    if (frame.size < 8) return null
                    val len = ((pci and 0xF) shl 8) or u8(frame[1])
                    if (len < 8 || len > maxLength) {
                        buffer = null
                        return null
                    }
                    val b = ByteArray(len)
                    frame.copyInto(b, 0, 2, 8)
                    buffer = b
                    filled = 6
                    nextSeq = 1
                    needsFlowControl = true
                }
                2 -> {
                    val b = buffer ?: return null
                    if ((pci and 0xF) != (nextSeq and 0xF)) {
                        buffer = null
                        return null
                    }
                    val n = minOf(7, b.size - filled, frame.size - 1)
                    frame.copyInto(b, filled, 1, 1 + n)
                    filled += n
                    nextSeq += 1
                    if (filled == b.size) {
                        buffer = null
                        return b
                    }
                }
            }
            return null
        }
    }
}

sealed class UdsResponse {
    data class Positive(val service: Int, val data: ByteArray) : UdsResponse()
    data class Negative(val service: Int, val code: Int) : UdsResponse() {
        val name: String get() = Uds.nrcName(code)
        val pending: Boolean get() = code == 0x78
    }
}

object Uds {
    private val NRC = mapOf(
        0x10 to "generalReject", 0x11 to "serviceNotSupported", 0x12 to "subFunctionNotSupported",
        0x13 to "incorrectMessageLengthOrInvalidFormat", 0x14 to "responseTooLong", 0x21 to "busyRepeatRequest",
        0x22 to "conditionsNotCorrect", 0x24 to "requestSequenceError", 0x31 to "requestOutOfRange",
        0x33 to "securityAccessDenied", 0x35 to "invalidKey", 0x36 to "exceedNumberOfAttempts",
        0x37 to "requiredTimeDelayNotExpired", 0x72 to "generalProgrammingFailure",
        0x78 to "requestCorrectlyReceivedResponsePending", 0x7E to "subFunctionNotSupportedInActiveSession",
        0x7F to "serviceNotSupportedInActiveSession",
    )

    fun nrcName(code: Int): String = NRC[code] ?: "nrc0x%02X".format(code)

    fun parseResponse(bytes: ByteArray): UdsResponse? {
        if (bytes.isEmpty()) return null
        val sid = u8(bytes[0])
        if (sid == 0x7F) return if (bytes.size >= 3) UdsResponse.Negative(u8(bytes[1]), u8(bytes[2])) else null
        if (sid < 0x40) return null
        return UdsResponse.Positive(sid - 0x40, bytes.copyOfRange(1, bytes.size))
    }

    fun readDataByIdentifier(did: Int): ByteArray = byteArrayOf(0x22, (did shr 8).toByte(), did.toByte())
}
