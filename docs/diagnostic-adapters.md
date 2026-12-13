# Phase 14 diagnostic adapter research (2026-12-13)

Requirement: Android, OBD-II/CAN (ISO 15765), heavy-duty J1939 and J1708/J1587, and transmit capability for owner-approved writes, resets and actuation (docs/mechanical-service-assistant.md). Desk research only: no adapter was bought or tested.

| Option | Price seen | Protocols (vendor page) | Android / developer access | Gaps |
|---|---|---|---|---|
| NEXIQ Blue-Link 2 (EESM608A) | $380 (nexiq.com) | CAN FD / J1939 / ISO 15765 FD, J1708, ISO 9141 / KWP2000 K-line, SWCAN, DoIP; integrated 16-pin and 9-pin Deutsch | Android min SDK 21, BT 5.0 + Wi-Fi, "RP1227 compliant"; product sheets for the earlier Blue-Link Mini say SDKs are on the NEXIQ site | SDK licence, availability and transmit permissions (J1939 requests/DM3/DM11, J1708 send, ISO-TP/UDS) not stated; must be asked before purchase |
| BlueFire 9-pin BLE adapter | $240 (bluefire-llc.com) | J1939 (250K/500K), J1708; 9-pin Deutsch, 6-pin converter sold separately | Historically an open-source Android API on GitHub (the repo URL now returns 404); changelog mentioned "Send PGN Data" | No OBD-II / passenger cars on the page; 12 V ports only (24 V damages it); DTC-clear and write support unconfirmed |
| OBDLink MX+ (STN2255) | not checked | OBD-II passenger cars; STN family supports raw CAN / ISO 15765 per older STN manuals | Serial command set over Bluetooth | No J1708; J1939 and the STN2255 command set unconfirmed; it would cover cars only |
| Noregon DLA+ 3.0 XBT | $1,045 (uniquetruck.com) | 3x CAN, J1939, J1708/J1587; RP1210C | RP1210 is a Windows API | No Android path found |
| Macchina M2 (open hardware) | not checked | CAN, SWCAN, LIN/K-line, J1850 | Open firmware, ELM327 emulation | J1708 not listed |

Recommendation: the NEXIQ Blue-Link 2 is the only option found that lists every required bus in one Android-capable device. Buy it only after NEXIQ confirms in writing that its Android SDK is available to us, under what licence, and that it permits transmitting (J1939 requests and DM3/DM11, J1708 transmit, ISO-TP/UDS). Fallback: BlueFire for trucks plus an OBD-II adapter for cars, which means two integrations and possibly no OBD-II writes. Prices are those seen on 2026-12-13.
