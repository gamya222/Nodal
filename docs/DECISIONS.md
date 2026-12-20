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

