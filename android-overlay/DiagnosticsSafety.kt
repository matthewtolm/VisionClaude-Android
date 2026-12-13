package com.meta.wearable.dat.externalsampleapps.cameraaccess.diagnostics

import java.security.MessageDigest

/*
 * Phase 14 write gate (owner decision 2026-12-13, docs/mechanical-service-assistant.md).
 * Pure Kotlin, JVM-checked in jvm-checks/DiagnosticsChecks.kt. Every vehicle transmission goes
 * through here; the operation kind is derived from the request bytes, never from a caller's label.
 * Implemented, NOT validated on a vehicle or adapter.
 */

enum class OperationKind { READ, CLEAR_CODES, RESET, ACTUATOR_TEST, PARAMETER_WRITE, FORBIDDEN }

/** A request the app may transmit. Arbitrary raw frames are deliberately not representable. */
sealed class DiagnosticRequest {
    abstract val bytes: ByteArray

    /** SAE J1979 / ISO 15031-5 request: mode byte followed by PIDs. */
    class Obd(override val bytes: ByteArray) : DiagnosticRequest()

    /** ISO 14229 request to one ECU over ISO-TP. */
    class Uds(override val bytes: ByteArray) : DiagnosticRequest()

    /** J1939 Request PGN (59904) asking [destination] (0xFF = all) for [requestedPgn]. */
    class J1939Request(val requestedPgn: Int, val destination: Int) : DiagnosticRequest() {
        override val bytes: ByteArray get() = J1939Dm.requestPayload(requestedPgn)
    }
}

data class Classification(val kind: OperationKind, val reason: String)

object DiagnosticPolicy {
    /** Identity DIDs (VIN and ECU identification): writing them is identity tampering. */
    private val PROTECTED_DIDS = (0xF180..0xF19F).toSet()

    fun classify(request: DiagnosticRequest): Classification {
        val b = request.bytes
        if (b.isEmpty() && request !is DiagnosticRequest.J1939Request) {
            return Classification(OperationKind.FORBIDDEN, "empty request")
        }
        return when (request) {
            is DiagnosticRequest.Obd -> when (b[0].toInt() and 0xFF) {
                0x01, 0x02, 0x03, 0x06, 0x07, 0x09, 0x0A -> Classification(OperationKind.READ, "OBD read mode")
                0x04 -> Classification(OperationKind.CLEAR_CODES, "OBD mode 04 clears codes and readiness monitors")
                0x08 -> Classification(OperationKind.ACTUATOR_TEST, "OBD mode 08 controls an on-board system")
                else -> Classification(OperationKind.FORBIDDEN, "unsupported OBD mode")
            }
            is DiagnosticRequest.Uds -> classifyUds(b)
            is DiagnosticRequest.J1939Request -> when (request.requestedPgn) {
                J1939Pgn.DM3, J1939Pgn.DM11 -> Classification(OperationKind.CLEAR_CODES, "J1939 DM3/DM11 clear")
                J1939Pgn.REQUEST, J1939Pgn.TP_CM, J1939Pgn.TP_DT -> Classification(OperationKind.FORBIDDEN, "network-management PGN")
                else -> Classification(OperationKind.READ, "J1939 parameter request")
            }
        }
    }

    private fun classifyUds(b: ByteArray): Classification {
        val sid = b[0].toInt() and 0xFF
        val sub = if (b.size > 1) b[1].toInt() and 0x7F else -1
        return when (sid) {
            0x19, 0x22, 0x3E -> Classification(OperationKind.READ, "UDS read service")
            0x10 -> when (sub) {
                0x01 -> Classification(OperationKind.READ, "default session")
                0x03 -> Classification(OperationKind.PARAMETER_WRITE, "extended session enables writes")
                else -> Classification(OperationKind.FORBIDDEN, "programming or OEM session")
            }
            0x14 -> Classification(OperationKind.CLEAR_CODES, "UDS ClearDiagnosticInformation")
            0x11 -> if (sub in 0x01..0x03) Classification(OperationKind.RESET, "UDS ECUReset")
            else Classification(OperationKind.FORBIDDEN, "unsupported reset type")
            0x2F -> Classification(OperationKind.ACTUATOR_TEST, "UDS InputOutputControlByIdentifier")
            0x31 -> Classification(OperationKind.ACTUATOR_TEST, "UDS RoutineControl")
            0x2E -> {
                if (b.size < 4) return Classification(OperationKind.FORBIDDEN, "malformed WriteDataByIdentifier")
                val did = ((b[1].toInt() and 0xFF) shl 8) or (b[2].toInt() and 0xFF)
                if (did in PROTECTED_DIDS) Classification(OperationKind.FORBIDDEN, "identity DID 0x%04X".format(did))
                else Classification(OperationKind.PARAMETER_WRITE, "UDS WriteDataByIdentifier 0x%04X".format(did))
            }
            0x27 -> Classification(OperationKind.FORBIDDEN, "SecurityAccess is out of scope")
            0x23, 0x3D -> Classification(OperationKind.FORBIDDEN, "memory access by address")
            in 0x34..0x37 -> Classification(OperationKind.FORBIDDEN, "ECU reflash is deferred")
            0x28, 0x85 -> Classification(OperationKind.FORBIDDEN, "disables communication or fault recording")
            else -> Classification(OperationKind.FORBIDDEN, "unknown service")
        }
    }
}

enum class SystemVoltage(val minVolts: Double, val maxVolts: Double) { V12(12.0, 15.5), V24(24.0, 31.0) }

/** Live vehicle state read from the bus; null means unknown, which blocks writes. */
data class VehicleState(
    val speedKmh: Double?,
    val parkingBrakeSet: Boolean?,
    val engineRunning: Boolean?,
    val supplyVolts: Double?,
    val observedAtMillis: Long,
)

data class PlannedOperation(
    val request: DiagnosticRequest,
    /** Human-readable target, e.g. "Engine ECU (J1939 SA 0x00)". */
    val target: String,
    val expectedEffect: String,
    /** Manual/procedure citation; required for anything but reads. */
    val sourceReference: String,
    val requiredEngineRunning: Boolean?,
    val systemVoltage: SystemVoltage,
    /** Bounded run time for actuator tests. */
    val maxDurationMillis: Long = 0,
    /** When the current fault codes were read and saved; required before clearing. */
    val codesSavedAtMillis: Long? = null,
)

enum class ConfirmationSource { SCREEN_TAP, VOICE, CLAUDE }

sealed class GateResult {
    data class Proposed(val id: Long, val kind: OperationKind, val digest: String) : GateResult()
    data class Confirmed(val ticket: Long) : GateResult()
    data class Authorized(val ticket: Long, val kind: OperationKind, val deadlineMillis: Long?) : GateResult()
    data class Refused(val reasons: List<String>) : GateResult()
}

sealed class AuditEntry {
    abstract val atMillis: Long
    data class Proposed(override val atMillis: Long, val id: Long, val kind: OperationKind, val target: String, val requestHex: String, val source: String) : AuditEntry()
    data class Confirmed(override val atMillis: Long, val id: Long, val via: ConfirmationSource) : AuditEntry()
    data class Authorized(override val atMillis: Long, val id: Long, val state: VehicleState) : AuditEntry()
    data class Refused(override val atMillis: Long, val id: Long?, val reasons: List<String>) : AuditEntry()
    data class Stopped(override val atMillis: Long, val id: Long, val reason: StopReason) : AuditEntry()
}

enum class StopReason { USER_STOP, DEADLINE, LINK_LOST, APP_BACKGROUNDED, PHONE_CALL, COMPLETED }

/**
 * Single-threaded gate (call from one coroutine/dispatcher). Flow: [setWriteMode] -> [propose] ->
 * user taps confirm on screen -> [confirm] -> fresh state read -> [authorize] -> transmit -> [stop].
 */
class DiagnosticWriteGate(
    private val clock: () -> Long,
    private val audit: (AuditEntry) -> Unit,
    private val confirmWindowMillis: Long = 60_000,
    private val stateMaxAgeMillis: Long = 2_000,
    private val codesMaxAgeMillis: Long = 600_000,
    private val maxActuatorMillis: Long = 30_000,
) {
    private class Pending(val op: PlannedOperation, val kind: OperationKind, val digest: String, val at: Long, var confirmed: Boolean = false)

    private val pending = HashMap<Long, Pending>()
    private var nextId = 1L
    private var active: Long? = null

    /** Read-only is the default; write mode is a per-session switch that resets when the session ends. */
    var writeMode: Boolean = false
        private set

    fun setWriteMode(enabled: Boolean) {
        writeMode = enabled
        if (!enabled) pending.clear()
    }

    private fun refuse(id: Long?, vararg reasons: String): GateResult.Refused {
        audit(AuditEntry.Refused(clock(), id, reasons.toList()))
        return GateResult.Refused(reasons.toList())
    }

    fun propose(op: PlannedOperation): GateResult {
        val c = DiagnosticPolicy.classify(op.request)
        if (c.kind == OperationKind.FORBIDDEN) return refuse(null, "forbidden: ${c.reason}")
        if (c.kind != OperationKind.READ) {
            if (!writeMode) return refuse(null, "write mode is off")
            if (op.sourceReference.isBlank()) return refuse(null, "no source procedure cited")
            if (c.kind == OperationKind.ACTUATOR_TEST && op.maxDurationMillis !in 1..maxActuatorMillis) {
                return refuse(null, "actuator test needs a duration of 1..$maxActuatorMillis ms")
            }
        }
        val id = nextId++
        val digest = digest(op)
        pending[id] = Pending(op, c.kind, digest, clock())
        audit(AuditEntry.Proposed(clock(), id, c.kind, op.target, op.request.bytes.toHex(), op.sourceReference))
        return GateResult.Proposed(id, c.kind, digest)
    }

    /** [digest] must be the value the confirmation screen displayed, binding the tap to the exact bytes. */
    fun confirm(id: Long, digest: String, via: ConfirmationSource): GateResult {
        val p = pending[id] ?: return refuse(id, "unknown or expired proposal")
        if (via != ConfirmationSource.SCREEN_TAP) return refuse(id, "confirmation must be a tap on the phone screen")
        if (clock() - p.at > confirmWindowMillis) {
            pending.remove(id)
            return refuse(id, "confirmation window expired")
        }
        if (digest != p.digest) return refuse(id, "confirmation does not match the proposed operation")
        p.confirmed = true
        audit(AuditEntry.Confirmed(clock(), id, via))
        return GateResult.Confirmed(id)
    }

    /** Call immediately before transmitting. Reads skip confirmation; anything else needs [confirm]. Single use. */
    fun authorize(id: Long, state: VehicleState): GateResult {
        val p = pending[id] ?: return refuse(id, "unknown or already used ticket")
        val now = clock()
        if (p.kind != OperationKind.READ) {
            if (!writeMode) return refuse(id, "write mode is off")
            if (!p.confirmed) return refuse(id, "not confirmed")
            if (active != null) return refuse(id, "another operation is running")
            val reasons = preconditionFailures(p, state, now)
            if (reasons.isNotEmpty()) return refuse(id, *reasons.toTypedArray())
        }
        pending.remove(id)
        val deadline = if (p.kind == OperationKind.ACTUATOR_TEST) now + p.op.maxDurationMillis else null
        if (p.kind != OperationKind.READ) active = id
        audit(AuditEntry.Authorized(now, id, state))
        return GateResult.Authorized(id, p.kind, deadline)
    }

    /** Must be called when the operation ends for any reason; actuator drivers poll [mustStop]. */
    fun stop(id: Long, reason: StopReason) {
        if (active == id) active = null
        audit(AuditEntry.Stopped(clock(), id, reason))
    }

    fun mustStop(deadlineMillis: Long?): Boolean = deadlineMillis != null && clock() >= deadlineMillis

    private fun preconditionFailures(p: Pending, s: VehicleState, now: Long): List<String> {
        val out = mutableListOf<String>()
        if (now - s.observedAtMillis !in 0..stateMaxAgeMillis) out += "vehicle state is stale"
        when {
            s.speedKmh == null -> out += "vehicle speed unknown"
            s.speedKmh > 0.0 -> out += "vehicle is moving"
        }
        when (s.parkingBrakeSet) {
            null -> out += "parking brake state unknown"
            false -> out += "parking brake not set"
            true -> Unit
        }
        val need = p.op.requiredEngineRunning
        if (need != null) {
            when (s.engineRunning) {
                null -> out += "engine state unknown"
                need -> Unit
                else -> out += if (need) "procedure requires the engine running" else "procedure requires the engine off"
            }
        }
        val v = s.supplyVolts
        val range = p.op.systemVoltage
        if (v == null) out += "supply voltage unknown"
        else if (v < range.minVolts || v > range.maxVolts) out += "supply voltage %.1f V outside %.1f..%.1f V".format(v, range.minVolts, range.maxVolts)
        if (p.kind == OperationKind.CLEAR_CODES) {
            val saved = p.op.codesSavedAtMillis
            if (saved == null || now - saved !in 0..codesMaxAgeMillis) out += "fault codes must be read and saved before clearing"
        }
        return out
    }

    companion object {
        fun digest(op: PlannedOperation): String {
            val md = MessageDigest.getInstance("SHA-256")
            val kindTag = when (op.request) {
                is DiagnosticRequest.Obd -> "obd"
                is DiagnosticRequest.Uds -> "uds"
                is DiagnosticRequest.J1939Request -> "j1939:${op.request.destination}"
            }
            for (part in listOf(kindTag, op.request.bytes.toHex(), op.target, op.expectedEffect, op.maxDurationMillis.toString())) {
                md.update(part.toByteArray(Charsets.UTF_8))
                md.update(0)
            }
            return md.digest().copyOf(4).toHex()
        }
    }
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }
