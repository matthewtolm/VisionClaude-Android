// Plain-JVM checks for DiagnosticsProtocol.kt and DiagnosticsSafety.kt. Not part of the Android build.
package com.meta.wearable.dat.externalsampleapps.cameraaccess.diagnostics

private var failures = 0
private var checks = 0

private fun expect(condition: Boolean, label: String) {
    checks += 1
    if (!condition) {
        failures += 1
        println("FAIL: $label")
    }
}

private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

private fun j1708(vararg body: Int): ByteArray {
    val b = bytes(*body)
    val sum = b.fold(0) { a, x -> a + (x.toInt() and 0xFF) }
    return b + ((256 - (sum and 0xFF)) and 0xFF).toByte()
}

private fun j1939Checks() {
    // DM1 broadcast from engine (SA 0x00), priority 6: 0x18FECA00
    val dm1 = J1939Id.parse(0x18FECA00)
    expect(dm1.pgn == J1939Pgn.DM1 && dm1.sourceAddress == 0 && dm1.priority == 6 && dm1.destinationAddress == 0xFF, "DM1 id parse")
    expect(dm1.raw == 0x18FECA00, "DM1 id roundtrip")
    // Request (PDU1) from SA 0xF9 to DA 0x00: 0x18EA00F9
    val req = J1939Id.parse(0x18EA00F9)
    expect(req.pgn == J1939Pgn.REQUEST && req.destinationAddress == 0 && req.sourceAddress == 0xF9, "request id parse")
    expect(req.raw == 0x18EA00F9, "request id roundtrip")
    expect(J1939Pgn.isPdu1(J1939Pgn.REQUEST) && !J1939Pgn.isPdu1(J1939Pgn.DM1), "PDU1/PDU2")
    expect(runCatching { J1939Id.parse(0x20000000) }.isFailure, "reject >29-bit id")

    // SPN 100 (oil pressure) FMI 1, OC 3, MIL on, amber on
    val m = J1939Dm.decode(bytes(0x44, 0xFF, 100, 0, 0x01, 0x03, 0xFF, 0xFF))!!
    expect(m.lamps.malfunction == LampState.ON && m.lamps.amberWarning == LampState.ON && m.lamps.redStop == LampState.OFF, "DM1 lamps")
    expect(m.dtcs == listOf(J1939Dtc(100, 1, 3, 0)), "DM1 single DTC")
    // SPN 0x7F000 = 520192 (uses the top 3 bits) FMI 31
    val hi = J1939Dm.decode(bytes(0, 0, 0x00, 0xF0, 0xFF, 0x01))!!
    expect(hi.dtcs.single().spn == 0x7F000 && hi.dtcs.single().fmi == 31, "DM1 19-bit SPN")
    expect(J1939Dm.decode(bytes(0, 0xFF, 0, 0, 0, 0, 0xFF, 0xFF))!!.dtcs.isEmpty(), "DM1 no-DTC placeholder")
    expect(J1939Dm.decode(bytes(0, 0, 1, 0, 0x01, 0x7F))!!.dtcs.single().occurrenceCount == null, "OC 0x7F = not available")
    expect(J1939Dm.decode(bytes(0, 0, 1, 0, 0x01, 0x81))!!.dtcs.single().conversionMethod == 1, "legacy CM flagged")
    expect(J1939Dm.decode(bytes(0, 0, 1)) == null, "DM1 too short")
    expect(J1939Dm.requestedPgn(J1939Dm.requestPayload(J1939Pgn.DM11)) == J1939Pgn.DM11, "request payload roundtrip")

    // BAM: 2 DTCs = 10 bytes, 2 packets
    val bam = J1939BamAssembler()
    val cm = J1939Id(7, J1939Pgn.TP_CM, 0x00, 0xFF)
    val dt = J1939Id(7, J1939Pgn.TP_DT, 0x00, 0xFF)
    expect(bam.accept(cm, bytes(32, 10, 0, 2, 0xFF, 0xCA, 0xFE, 0x00), 0) == null, "BAM announce")
    expect(bam.accept(dt, bytes(1, 0x40, 0xFF, 100, 0, 0x01, 0x03, 110), 50) == null, "BAM packet 1")
    val done = bam.accept(dt, bytes(2, 0, 0x03, 0x02, 0xFF, 0xFF, 0xFF, 0xFF), 100)
    expect(done != null && done.first == J1939Pgn.DM1 && done.second.size == 10, "BAM complete")
    val two = J1939Dm.decode(done!!.second)!!
    expect(two.dtcs == listOf(J1939Dtc(100, 1, 3, 0), J1939Dtc(110, 3, 2, 0)), "BAM DM1 two DTCs")
    bam.accept(cm, bytes(32, 10, 0, 2, 0xFF, 0xCA, 0xFE, 0x00), 0)
    expect(bam.accept(dt, bytes(2, 0, 0, 0, 0, 0, 0, 0), 10) == null, "BAM out of order dropped")
    expect(bam.accept(dt, bytes(1, 0, 0, 0, 0, 0, 0, 0), 20) == null, "BAM session gone after error")
    bam.accept(cm, bytes(32, 10, 0, 2, 0xFF, 0xCA, 0xFE, 0x00), 0)
    bam.accept(dt, bytes(1, 0, 0, 0, 0, 0, 0, 0), 10)
    expect(bam.accept(dt, bytes(2, 0, 0, 0, 0, 0, 0, 0), 5000) == null, "BAM timeout")
    expect(bam.accept(cm, bytes(32, 10, 0, 3, 0xFF, 0xCA, 0xFE, 0x00), 0) == null && bam.accept(dt, bytes(1, 0, 0, 0, 0, 0, 0, 0), 1) == null, "BAM inconsistent packet count")
}

private fun j1587Checks() {
    // MID 128 engine: PID 84 road speed (1 byte), PID 190 engine speed (2 bytes)
    val msg = J1587.parse(j1708(128, 84, 0x50, 190, 0x10, 0x27))!!
    expect(msg.mid == 128 && msg.parameters.map { it.pid } == listOf(84, 190), "J1587 parse")
    expect(msg.parameters[1].data.contentEquals(bytes(0x10, 0x27)), "J1587 2-byte data")
    expect(J1587.parse(bytes(128, 84, 0x50, 0x00)) == null, "bad checksum rejected")
    expect(J1587.parse(j1708(128, 190, 0x10)) == null, "truncated parameter rejected")
    expect(J1587.parse(j1708(*IntArray(21) { 1 })) == null, "over 21 bytes rejected")
    // page 2 PID
    expect(J1587.parse(j1708(128, 255, 10, 5))!!.parameters.single().pid == 266, "page 2 PID")
    // PID 194: PID 100 FMI 1 active with count 4; SID 20 FMI 2 inactive, no count
    val faults = J1587.parse(j1708(128, 194, 5, 100, 0x81, 4, 20, 0x62))!!
    val list = J1587.faults(faults.parameters.single())!!
    expect(list == listOf(J1587Fault(100, false, 1, true, 4), J1587Fault(20, true, 2, false, null)), "PID 194 faults")
    expect(J1587.faults(J1587Parameter(194, bytes(100, 0x81))) == null, "PID 194 missing count rejected")
    expect(J1587.parse(j1708(128, 254, 1)) == null, "proprietary escape not interpreted")
}

private fun isoTpChecks() {
    val sf = IsoTp.segment(bytes(0x22, 0xF1, 0x90))
    expect(sf.size == 1 && sf[0].contentEquals(bytes(3, 0x22, 0xF1, 0x90, 0xAA, 0xAA, 0xAA, 0xAA)), "single frame")
    val payload = ByteArray(20) { it.toByte() }
    val frames = IsoTp.segment(payload)
    expect(frames.size == 3 && frames[0][0] == 0x10.toByte() && frames[0][1] == 20.toByte(), "first frame")
    expect(frames[1][0] == 0x21.toByte() && frames[2][0] == 0x22.toByte(), "consecutive sequence")
    val rx = IsoTp.Receiver()
    expect(rx.accept(frames[0]) == null && rx.needsFlowControl, "receiver asks for flow control")
    rx.accept(frames[1])
    expect(rx.accept(frames[2])?.contentEquals(payload) == true, "reassembly")
    val big = ByteArray(4095) { (it * 7).toByte() }
    val bf = IsoTp.segment(big)
    val rx2 = IsoTp.Receiver()
    var out: ByteArray? = null
    for (f in bf) out = rx2.accept(f) ?: out
    expect(out?.contentEquals(big) == true && bf.size == 1 + 585, "4095-byte reassembly with sequence wrap")
    val rx3 = IsoTp.Receiver()
    rx3.accept(frames[0])
    expect(rx3.accept(frames[2]) == null && rx3.accept(frames[1]) == null, "sequence error drops message")
    expect(runCatching { IsoTp.segment(ByteArray(4096)) }.isFailure, "oversize refused")
    expect(IsoTp.Receiver(maxLength = 100).accept(bytes(0x11, 0x00, 0, 0, 0, 0, 0, 0)) == null, "receiver cap")
    expect(IsoTp.parseFlowControl(bytes(0x30, 8, 20)) == IsoTp.FlowControl.Continue(8, 20), "FC continue")
    expect(IsoTp.parseFlowControl(bytes(0x30, 0, 0xF5)) == IsoTp.FlowControl.Continue(0, 1), "FC microseconds")
    expect(IsoTp.parseFlowControl(bytes(0x32, 0, 0)) == IsoTp.FlowControl.Overflow, "FC overflow")
    expect(IsoTp.parseFlowControl(bytes(0x02, 0, 0)) == null, "not FC")

    val neg = Uds.parseResponse(bytes(0x7F, 0x31, 0x78)) as UdsResponse.Negative
    expect(neg.pending && neg.service == 0x31 && neg.name == "requestCorrectlyReceivedResponsePending", "UDS pending")
    val pos = Uds.parseResponse(bytes(0x62, 0xF1, 0x90, 0x31)) as UdsResponse.Positive
    expect(pos.service == 0x22 && pos.data.size == 3, "UDS positive")
    expect(Uds.parseResponse(bytes(0x7F, 0x22)) == null, "UDS short negative")
}

private fun op(request: DiagnosticRequest, source: String = "OEM manual rev C p.12", engine: Boolean? = false,
               duration: Long = 0, savedAt: Long? = null, volts: SystemVoltage = SystemVoltage.V12) =
    PlannedOperation(request, "Engine ECU", "test effect", source, engine, volts, duration, savedAt)

private val okState = { now: Long -> VehicleState(0.0, true, false, 12.6, now) }

private fun policyChecks() {
    fun kind(r: DiagnosticRequest) = DiagnosticPolicy.classify(r).kind
    expect(kind(DiagnosticRequest.Obd(bytes(0x01, 0x0C))) == OperationKind.READ, "OBD mode 01 read")
    expect(kind(DiagnosticRequest.Obd(bytes(0x04))) == OperationKind.CLEAR_CODES, "OBD mode 04 clear")
    expect(kind(DiagnosticRequest.Obd(bytes(0x08, 0x01))) == OperationKind.ACTUATOR_TEST, "OBD mode 08 actuation")
    expect(kind(DiagnosticRequest.Obd(bytes())) == OperationKind.FORBIDDEN, "empty OBD forbidden")
    expect(kind(DiagnosticRequest.Uds(bytes(0x22, 0xF1, 0x90))) == OperationKind.READ, "UDS read")
    expect(kind(DiagnosticRequest.Uds(bytes(0x14, 0xFF, 0xFF, 0xFF))) == OperationKind.CLEAR_CODES, "UDS clear")
    expect(kind(DiagnosticRequest.Uds(bytes(0x2F, 0x01, 0x23, 0x03, 0x01))) == OperationKind.ACTUATOR_TEST, "UDS IO control")
    expect(kind(DiagnosticRequest.Uds(bytes(0x2E, 0x01, 0x23, 0x05))) == OperationKind.PARAMETER_WRITE, "UDS write DID")
    expect(kind(DiagnosticRequest.Uds(bytes(0x2E, 0xF1, 0x90, 0x41))) == OperationKind.FORBIDDEN, "VIN write forbidden")
    expect(kind(DiagnosticRequest.Uds(bytes(0x27, 0x01))) == OperationKind.FORBIDDEN, "SecurityAccess forbidden")
    expect(kind(DiagnosticRequest.Uds(bytes(0x34, 0x00))) == OperationKind.FORBIDDEN, "reflash forbidden")
    expect(kind(DiagnosticRequest.Uds(bytes(0x10, 0x02))) == OperationKind.FORBIDDEN, "programming session forbidden")
    expect(kind(DiagnosticRequest.Uds(bytes(0x85, 0x02))) == OperationKind.FORBIDDEN, "DTC setting off forbidden")
    expect(kind(DiagnosticRequest.Uds(bytes(0x11, 0x04))) == OperationKind.FORBIDDEN, "rapid power shutdown forbidden")
    expect(kind(DiagnosticRequest.Uds(bytes(0x11, 0x01))) == OperationKind.RESET, "hard reset")
    expect(kind(DiagnosticRequest.J1939Request(J1939Pgn.DM1, 0xFF)) == OperationKind.READ, "J1939 DM1 request read")
    expect(kind(DiagnosticRequest.J1939Request(J1939Pgn.DM11, 0x00)) == OperationKind.CLEAR_CODES, "J1939 DM11 clear")
    expect(kind(DiagnosticRequest.J1939Request(J1939Pgn.TP_CM, 0x00)) == OperationKind.FORBIDDEN, "J1939 TP request forbidden")
}

private fun gateChecks() {
    var now = 1_000_000L
    val log = mutableListOf<AuditEntry>()
    val gate = DiagnosticWriteGate({ now }, { log += it })
    val clear = op(DiagnosticRequest.J1939Request(J1939Pgn.DM11, 0x00), savedAt = now - 1000)

    expect(gate.propose(clear) is GateResult.Refused, "write mode off by default")
    val read = gate.propose(op(DiagnosticRequest.J1939Request(J1939Pgn.DM1, 0xFF))) as GateResult.Proposed
    expect(gate.authorize(read.id, VehicleState(null, null, null, null, 0)) is GateResult.Authorized, "reads need no confirmation or state")
    expect(gate.authorize(read.id, okState(now)) is GateResult.Refused, "ticket single use")

    gate.setWriteMode(true)
    expect(gate.propose(op(DiagnosticRequest.Uds(bytes(0x27, 0x01)))) is GateResult.Refused, "forbidden refused even in write mode")
    expect(gate.propose(op(DiagnosticRequest.Uds(bytes(0x14, 0xFF, 0xFF, 0xFF)), source = " ")) is GateResult.Refused, "source citation required")
    expect(gate.propose(op(DiagnosticRequest.Uds(bytes(0x2F, 1, 2, 3)))) is GateResult.Refused, "actuator needs duration")
    expect(gate.propose(op(DiagnosticRequest.Uds(bytes(0x2F, 1, 2, 3)), duration = 60_000)) is GateResult.Refused, "actuator duration capped")

    val p = gate.propose(clear) as GateResult.Proposed
    expect(p.kind == OperationKind.CLEAR_CODES && p.digest.length == 8, "proposal")
    expect(gate.authorize(p.id, okState(now)) is GateResult.Refused, "unconfirmed refused")
    expect(gate.confirm(p.id, p.digest, ConfirmationSource.VOICE) is GateResult.Refused, "voice confirmation refused")
    expect(gate.confirm(p.id, p.digest, ConfirmationSource.CLAUDE) is GateResult.Refused, "Claude confirmation refused")
    expect(gate.confirm(p.id, "00000000", ConfirmationSource.SCREEN_TAP) is GateResult.Refused, "digest mismatch refused")
    expect(gate.confirm(p.id, p.digest, ConfirmationSource.SCREEN_TAP) is GateResult.Confirmed, "tap confirms")

    val moving = gate.authorize(p.id, VehicleState(5.0, true, false, 12.6, now))
    expect(moving is GateResult.Refused && "vehicle is moving" in moving.reasons, "moving refused")
    val unknown = gate.authorize(p.id, VehicleState(0.0, null, false, null, now)) as GateResult.Refused
    expect("parking brake state unknown" in unknown.reasons && "supply voltage unknown" in unknown.reasons, "unknown state refused")
    expect((gate.authorize(p.id, okState(now - 5000)) as GateResult.Refused).reasons.contains("vehicle state is stale"), "stale state")
    val running = gate.authorize(p.id, VehicleState(0.0, true, true, 13.8, now)) as GateResult.Refused
    expect("procedure requires the engine off" in running.reasons, "engine state mismatch")
    val a = gate.authorize(p.id, okState(now))
    expect(a is GateResult.Authorized && a.deadlineMillis == null, "authorized clear")

    // Only one write at a time; actuator deadline.
    val act = gate.propose(op(DiagnosticRequest.Uds(bytes(0x31, 0x01, 0x02, 0x03)), duration = 5_000, engine = null)) as GateResult.Proposed
    gate.confirm(act.id, act.digest, ConfirmationSource.SCREEN_TAP)
    expect((gate.authorize(act.id, okState(now)) as GateResult.Refused).reasons.contains("another operation is running"), "one write at a time")
    gate.stop(p.id, StopReason.COMPLETED)
    val aa = gate.authorize(act.id, okState(now)) as GateResult.Authorized
    expect(aa.deadlineMillis == now + 5_000 && !gate.mustStop(aa.deadlineMillis), "actuator deadline")
    now += 5_000
    expect(gate.mustStop(aa.deadlineMillis), "actuator must stop at deadline")
    gate.stop(act.id, StopReason.DEADLINE)

    // Clear needs freshly saved codes; 24 V systems.
    val noSave = gate.propose(op(DiagnosticRequest.Obd(bytes(0x04)))) as GateResult.Proposed
    gate.confirm(noSave.id, noSave.digest, ConfirmationSource.SCREEN_TAP)
    expect((gate.authorize(noSave.id, okState(now)) as GateResult.Refused).reasons.contains("fault codes must be read and saved before clearing"), "save codes before clear")
    val truck = gate.propose(op(DiagnosticRequest.Uds(bytes(0x11, 0x01)), volts = SystemVoltage.V24)) as GateResult.Proposed
    gate.confirm(truck.id, truck.digest, ConfirmationSource.SCREEN_TAP)
    expect(gate.authorize(truck.id, okState(now)) is GateResult.Refused, "12.6 V refused on 24 V system")
    expect(gate.authorize(truck.id, VehicleState(0.0, true, false, 25.4, now)) is GateResult.Authorized, "24 V ok")
    gate.stop(truck.id, StopReason.COMPLETED)

    // Confirmation window and write-mode reset.
    val late = gate.propose(op(DiagnosticRequest.Uds(bytes(0x11, 0x01)))) as GateResult.Proposed
    now += 61_000
    expect(gate.confirm(late.id, late.digest, ConfirmationSource.SCREEN_TAP) is GateResult.Refused, "confirmation window")
    val off = gate.propose(op(DiagnosticRequest.Uds(bytes(0x11, 0x01)))) as GateResult.Proposed
    gate.confirm(off.id, off.digest, ConfirmationSource.SCREEN_TAP)
    gate.setWriteMode(false)
    expect(gate.authorize(off.id, okState(now)) is GateResult.Refused, "write mode off cancels pending")

    // Digest binds bytes and target.
    val d1 = DiagnosticWriteGate.digest(op(DiagnosticRequest.Uds(bytes(0x2E, 1, 2, 3))))
    val d2 = DiagnosticWriteGate.digest(op(DiagnosticRequest.Uds(bytes(0x2E, 1, 2, 4))))
    val d3 = DiagnosticWriteGate.digest(op(DiagnosticRequest.J1939Request(J1939Pgn.DM11, 0x00)))
    val d4 = DiagnosticWriteGate.digest(op(DiagnosticRequest.J1939Request(J1939Pgn.DM11, 0xFF)))
    expect(d1 != d2 && d3 != d4, "digest binds bytes and destination")
    expect(log.any { it is AuditEntry.Refused } && log.count { it is AuditEntry.Stopped } == 3, "audit log")
}

fun main() {
    j1939Checks()
    j1587Checks()
    isoTpChecks()
    policyChecks()
    gateChecks()
    println("DiagnosticsChecks: $checks checks, $failures failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}
