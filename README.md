# Nodal

Nodal is a native Android offline messaging app for direct, device-to-device communication over Bluetooth Low Energy (BLE) and Wi-Fi Direct. Nearby users can discover peers, approve a connection, and exchange text without internet access or a central server. Multi-hop routing is planned for later.

## Current status

The foreground app supports local profiles, peer discovery, explicit connection approval, message history, persistent outgoing queues, and delivery acknowledgements after the receiver stores a message. Offline BLE messaging and queue recovery passed two-phone acceptance in Phase 4. Phase 5 adds an explicit Wi-Fi Direct option in Nearby Devices.

## Development milestones

| Phase | Functionality | Status |
| --- | --- | --- |
| Phase 0 | Android foundation, Kotlin, Compose, and Hilt | Complete |
| Phase 1 | Device identity, permissions, and connectivity | Complete |
| Phase 2 | BLE discovery and advertising | Complete |
| Phase 3 | BLE connections, identity exchange, and approval | Complete |
| Phase 4 | Offline text messaging, Room, queues, and acknowledgements | Complete |
| Phase 5 | Wi-Fi Direct discovery, TCP transport, and messaging integration | Complete |

**Phase 5 milestone recording time:** 2026-12-23 23:33:05 IST (UTC+05:30), recorded when this README was updated. The exact implementation completion time was not recorded.

**Phase 5 validation:** The 30 targeted JVM tests, incremental debug build, and lint passed. The two affected group tests, build, and lint also passed after the cleanup corrections. The developer confirmed successful physical acceptance.

## Technical overview

- Kotlin, Jetpack Compose, Material 3, and Navigation Compose for the Android app.
- Hilt for dependency injection, with coroutines and Flow for lifecycle-aware work and state.
- DataStore for the local identity and permission-request history. Room and SQLite store conversations, messages, and delivery state.
- Native Android BLE GATT and Wi-Fi Direct APIs. Wi-Fi Direct uses framed TCP sockets over the peer-to-peer group.
- Gradle Kotlin DSL and a version catalog. Minimum SDK 31, with compile and target SDK 37.

BLE GATT and Wi-Fi Direct TCP use the same application-level connection approval, identity exchange, and message delivery logic. This prototype sends unencrypted messages and uses unauthenticated peer identities. Cryptographic authentication and end-to-end encryption are planned.

## Prerequisites

- Android Studio Rabbit 3 or newer compatible stable release
- Android SDK Platform 37 and Build Tools 36.0.0
- JDK 17 or newer (the project compiles with Java 17 bytecode compatibility)

## Build

On Windows:

```powershell
.\gradlew.bat assembleDebug
.\gradlew.bat testDebugUnitTest
.\gradlew.bat lintDebug
.\gradlew.bat assembleDebugAndroidTest
```

## Roadmap

- **Phase 6** — Adaptive transport selection between BLE and Wi-Fi Direct.
- **Phase 7** — Multi-hop routing, message queuing, and store-and-forward delivery.
- **Phase 8** — Peer authentication and end-to-end encryption.
- **Phase 9** — Background operation and optimization.
- **Phase 10** — Final integration, comprehensive validation, and production readiness.

See [PROGRESS.md](PROGRESS.md) for implementation status, [docs/DECISIONS.md](docs/DECISIONS.md) for design decisions, and [docs/TESTING.md](docs/TESTING.md) for validation results and physical acceptance procedures.

## README maintenance

README milestone updates are consolidated. The README was updated for the Phase 5 milestone. Remaining phase summaries will be updated together after the remaining development phases are completed. Routine implementation progress and testing results are maintained in PROGRESS.md and docs/.

