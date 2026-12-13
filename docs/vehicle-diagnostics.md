# Vehicle diagnostics core (Phase 14)

Status: adapter-independent core implemented and JVM-checked. No adapter driver, UI, Claude tool or vehicle test yet. Adapter choice is pending (docs/diagnostic-adapters.md).

## Files (android-overlay, package `...cameraaccess.diagnostics`, no android.* imports)
- `DiagnosticsProtocol.kt`: J1939 29-bit IDs (PDU1/PDU2), DM1/DM2 decoding (lamps, SPN/FMI/OC, legacy conversion-method flag), Request PGN payloads, receive-only BAM reassembly (RTS/CTS left to the driver); J1708/J1587 checksum, parameter parsing (page 2, variable length, 21-byte cap) and PID 194 fault tables; ISO 15765-2 single/first/consecutive/flow-control frames (classic CAN, 4095-byte cap); UDS response parsing with NRC names and response-pending.
- `DiagnosticsSafety.kt`: `DiagnosticPolicy` classifies each request from its bytes. `DiagnosticWriteGate` enforces the owner-approved safeguards in docs/mechanical-service-assistant.md.

## Policy
| Kind | Examples |
|---|---|
| READ | OBD modes 01/02/03/06/07/09/0A; UDS 0x19, 0x22, 0x3E, default session; J1939 parameter requests (DM1, DM2, ...) |
| CLEAR_CODES | OBD mode 04; UDS 0x14; J1939 request for DM3/DM11 |
| RESET | UDS 0x11 hard/key-off-on/soft reset |
| ACTUATOR_TEST | UDS 0x2F, 0x31; OBD mode 08 |
| PARAMETER_WRITE | UDS 0x2E (not identity DIDs 0xF180..0xF19F); extended session 0x10 03 |
| FORBIDDEN | SecurityAccess 0x27, reflash 0x34..0x37, memory by address 0x23/0x3D, programming session, CommunicationControl 0x28, ControlDTCSetting 0x85, J1708 transmit (no documented builder yet), any arbitrary raw frame, unknown services |

Gate rules: read-only by default, per-session write mode; a source citation is required for non-reads; confirmation only by a screen tap that echoes an 8-hex digest of the exact bytes, target, effect and duration, within 60 s; single-use tickets; one write at a time. Before transmission: fresh vehicle state (2 s or newer), speed 0, parking brake set, the engine state the procedure requires, supply voltage within the 12 V (12.0–15.5) or 24 V (24.0–31.0) range, and fault codes saved within 10 min before any clear. Unknown values block. Actuator tests are capped at 30 s with a deadline the driver must poll; every outcome goes to the audit sink with a stop reason.

Limits: OEM-specific odometer/immobilizer DIDs cannot be listed generically. They are blocked because SecurityAccess is forbidden and because writes require a cited OEM procedure, which leaves the decision to that procedure and the user. Many OEM routines need SecurityAccess and therefore cannot run under this policy until the owner decides otherwise.

## Check
```
cd android-overlay
kotlinc -jvm-target 17 DiagnosticsProtocol.kt DiagnosticsSafety.kt jvm-checks/DiagnosticsChecks.kt -d /tmp/diag
java -cp /tmp/diag:$KOTLIN_HOME/lib/kotlin-stdlib.jar com.meta.wearable.dat.externalsampleapps.cameraaccess.diagnostics.DiagnosticsChecksKt
```
Local result 2026-12-13: 93 checks, 0 failures (synthetic frames only).
