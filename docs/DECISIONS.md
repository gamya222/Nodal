# Decisions

## Confirmed by project brief

| Decision | Rationale | Alternatives / note |
|---|---|---|
| Kotlin + Compose + Material 3 | Native, maintainable Android UI | XML Views not selected |
| Minimum SDK 31 | Android 12 baseline | Older Android versions out of scope |
| Native BLE + Wi-Fi Direct | Internet-independent communication | Nearby Connections and Bluetooth Classic are excluded |
| Single app module initially | Avoid premature modularization | Logical package boundaries retained |
| UUID device identity | Stable across transport changes | MAC/IP/hardware identifiers prohibited |
| Explicit peer approval | Discovery is not trust | Approval is not cryptographic verification |

## Phase 0 engineering recommendations

| Decision | Rationale | Trade-off |
|---|---|---|
| AGP 9.5.3, Gradle 9.6, Kotlin 2.4.10, API 37 | Officially compatible current stable toolchain | Requires current Android Studio/SDK setup |
| Compose BOM | Keeps Compose artifacts mutually aligned | Individual Compose versions are not listed |
| Hilt with KSP | Compatible with AGP 9 built-in Kotlin; avoids unsupported kapt | Adds a symbol-processing plugin |
| Future dependencies documented, not installed | Avoid unused Phase 0 surface | Room/DataStore/serialization arrive when used |

## Phase 1 implementation decisions

| Decision | Rationale | Trade-off |
|---|---|---|
| Preferences DataStore for local identity and request history | Small, transactional local state with no database dependency | Not suitable for future message storage |
| Exclude `nodal_identity.preferences_pb` from backup and device transfer | Prevent one local identity from being copied to another installation/device | Identity does not migrate through Android backup |
| UUID generated only when no identity exists | Stable application identity; username remains a display attribute | Existing initialization retains the original username until an explicit edit |
| API-aware permissions | Android 12 uses Bluetooth runtime permissions; API 31–32 Wi-Fi Direct uses location; API 33+ uses Nearby Wi-Fi Devices | Permission requirements still need device verification |
| Request history distinguishes first request from later denial | `shouldShowRequestPermissionRationale` alone cannot establish permanent denial | No state is labeled permanently denied |
| Capability inspection is informational only | Shows support and enabled state without enabling radios or starting communication | It is not evidence that peer communication works |
| `ConnectivityInspector` capability method is overridable | Enables controlled JVM tests without changing production DI or runtime behavior | Class is open solely as a narrow test seam |

## Unresolved

- Wire format and protocol version negotiation.
- Database schema and retention limits.
- Identity-verification UX and security protocol.
- Final adaptive scoring weights and relay-owner controls.
- Final physical-device results for Android instrumentation and permission/radio behavior.


## Phase 2 BLE discovery protocol

Nodal uses service UUID `97e22b87-1f8d-4cb2-bdf8-810ceba17743`. The advertiser uses non-connectable, scannable legacy advertising with balanced settings. Each structure below includes the BLE AD length and type bytes.

| Packet | AD structure bytes in wire order | Size |
|---|---|---|
| Primary advertisement | `11 07` followed by the service UUID in BLE byte order | 18 bytes |
| Scan response | `1A 21` followed by the same UUID in BLE byte order, version `01` and an eight-byte big-endian temporary discovery token | 27 bytes |

The UUID bytes in both structures are `43 77 A1 EB 0C 81 F8 BD B2 4C 8D 1F 87 2B E2 97`. Android constructs the AD structures. The primary packet also has room for a three-byte flags structure if the platform adds one. Both packets fit the 31-byte legacy limits. The app requests neither the adapter name nor a TX power AD field.

The scanner filters by service UUID. It skips missing service data and accepts only a nine-byte version-1 payload. The process keeps the 64-bit random token in memory and reuses it when discovery restarts less than 30 seconds after the previous session ends. A restart at or after that monotonic inactivity threshold generates a new token. The token can survive destination ViewModel recreation within the process. Each run has its own internal object identity for callback isolation. NOD-009 fixed duplicate rows created when a restart changed the advertised token while the receiving device still held the preceding observation. Two-device acceptance confirmed that rapid restarts keep one row and that observations still expire after 15 seconds. The token identifies observations for deduplication and self-filtering, with no continuity guarantee across process death. The payload contains no username, persistent UUID, device name, or address, and offers no authentication or contact approval.

The destination ViewModel owns a single coordinator with independent scan and advertising states. The Android adapter owns native callback registration and reports platform failures. Scanner registration and stop commands are serialized off the UI thread because Android can wait for registration. The coordinator uses a monotonic clock, expires unrefreshed observations after 15 seconds and clears peers on stop. Pause ends the session, including navigation, foreground loss and configuration change. Returning requires an explicit start. Android 12+ Bluetooth permissions gate the feature. The scan permission declares `neverForLocation` because Nodal uses these advertisements solely for discovery and reports RSSI without estimating distance or location. Android can filter some beacon types under this declaration. The Nodal payload passed discovery on the two acceptance devices. Device and OEM differences remain possible.

Connections, approval, handshakes, messaging, routing and background discovery are outside the Phase 2 protocol.
