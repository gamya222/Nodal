# Nodal

Nodal is a native Android project for decentralized, internet-independent, device-to-device and multi-hop messaging. It will use native Bluetooth Low Energy and Wi-Fi Direct rather than centralized messaging infrastructure.

## Current status

Phase 1 implementation is complete pending final physical-device verification. The app creates a persistent local UUID and username, supports profile editing, and provides an optional connectivity settings screen for permission and capability information. It does **not** discover devices, connect peers, send messages, route packets, encrypt content, or run background communication.

## Confirmed stack

- Kotlin, Jetpack Compose, Material 3, and Navigation Compose
- Minimum SDK 31; compile and target SDK 37
- Gradle Kotlin DSL and Version Catalog
- Clean package boundaries with an MVVM-oriented presentation layer
- Hilt, DataStore-backed local identity, and Kotlin Coroutines lifecycle APIs
- API-aware Bluetooth, Wi-Fi Direct location, and Nearby Wi-Fi permission resolution
- Capability/radio-state inspection and explicit permission/settings actions

Later phases may add Room, Kotlinx Serialization, native BLE and Wi-Fi P2P operations, TCP sockets, and foreground services. They are not implemented today.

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

## Limitations

The app is deliberately non-functional as a communicator. Android instrumentation tests are implemented and compile, but have not yet run on a physical device or emulator. See `docs/TESTING.md` for the final-device checklist and current Windows JVM DataStore diagnostic limitations.

