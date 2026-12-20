# Architecture

## Status

This document distinguishes the implemented Phase 0–1 application from proposed future architecture. Phase 1 provides local identity, optional connectivity permission management, and capability inspection; it does not provide peer communication.

## Logical layers

`presentation` owns Compose screens, navigation, ViewModels, UI state, Activity Result permission requests, and settings intents. It must not call Bluetooth, Wi-Fi, sockets, or database implementations directly.

`domain` contains platform-independent identity/permission models, repository contracts, username validation, permission resolution, request filtering, and classification.

`data` owns the implemented Preferences DataStore repositories for local identity and permission-request history. Room is future work.

`network` will own discovery, connections, BLE, Wi-Fi Direct, transport selection, routing, packet handling, and reliability. It is not created in Phase 1.

`security` will later own device authentication, Keystore-backed keys, and vetted cryptographic operations. `service` will later own the foreground communication service and its notification.

```mermaid
flowchart TD
  Presentation[Presentation / Compose] --> Domain
  Presentation --> Domain
  Domain --> Data
  Domain --> Network
  Network --> Security
  Service --> Network
  Service --> Data
```

## Implemented identity and permissions

The `IdentityDataStoreRepository` stores a generated UUID, validated display name, and creation timestamp. Initialization reads the existing record inside a repository mutex and only generates/writes an identity when none exists. Editing the username preserves UUID and timestamp. Reads and writes surface failures through the repository `Result` contracts, and cancellation is rethrown.

The same application-private DataStore stores a set of runtime permissions that have actually been requested. Updates merge inside `DataStore.edit`, preserving concurrent entries transactionally. The app excludes this DataStore file from cloud backup and device transfer; an installation restored or transferred to another device generates a new local identity.

`ConnectivityPermissionResolver` resolves only the applicable runtime set: Bluetooth Scan/Advertise/Connect on API 31+, fine/coarse location for Wi-Fi Direct on API 31–32, and Nearby Wi-Fi Devices on API 33+. `PermissionStateClassifier` separates not-required, granted, not-yet-requested, rationale-available denial, and later denial without claiming permanent denial.

The connectivity screen requests permissions only after an explicit user action, can open app settings only after an explicit action, refreshes state at resume, and inspects Bluetooth/BLE/Wi-Fi Direct support plus Bluetooth/Wi-Fi enabled state. It does not scan, advertise, discover, connect, send data, enable radios, or retain an Activity in a singleton.

## Package boundaries

The intended root is `com.nodal.app`: `core` (common, protocol, DI), `domain`, `data`, `network`, `security`, `service`, and `presentation`. Packages are created only when concrete work needs them. Phase 0 contains `presentation.navigation`, `presentation.screens.initialization`, and `presentation.theme`.

## Proposed messaging and transport design

The messaging/routing engines will depend on a transport-independent contract, not directly on BLE or Wi-Fi P2P APIs. BLE will handle advertising, scanning, GATT, control packets, fragmentation, and reassembly. Wi-Fi Direct will handle P2P group lifecycle and bidirectional, length-prefixed TCP packet transport. Both must preserve a stable application-level device identity across transports.

```mermaid
flowchart LR
  MessageEngine --> TransportContract
  Routing --> TransportContract
  TransportContract --> Ble[BLE GATT]
  TransportContract --> Wifi[Wi-Fi Direct + TCP]
  TransportContract --> Simulated[In-memory simulated transport]
```

## Proposed adaptive transport and routing

The Adaptive Transport Manager will use normalized capability, link-quality, latency, failure, throughput, payload, stability, power, and history inputs. It will use EMA smoothing, hysteresis, minimum dwell periods, and cooldowns. A switch must validate the alternative link, verify logical identity, preserve unacknowledged messages, avoid duplicate presentation, and only retire the old link safely.

Routing will be reactive and on-demand, inspired by AODV rather than a complete AODV implementation. It will use bounded route requests, hop limits, duplicate suppression, route expiry, loop prevention, and link-quality-aware route selection. A physical Wi-Fi Direct mesh is not assumed.

## Forwarding, persistence, and acknowledgements

Live forwarding uses only current approved paths and retains undelivered messages in the sender queue. Store-and-forward permits bounded, expiring relay storage when its message policy permits it. Sender-side data must persist until a valid destination acknowledgement, expiry, or user removal. A message is delivered only after durable destination acceptance and a validated destination-originating acknowledgement; socket writes and relay acceptance are not delivery.

## Security and Android constraints

Encryption is not implemented. Future end-to-end protection must use established authenticated encryption and Android Keystore where appropriate; relay nodes should only access routing metadata. Android 12+ permissions, Android 13+ nearby-Wi-Fi/notification requirements, foreground-service restrictions, battery behavior, radio availability, and OEM variation must be handled in the applicable phases. The application will not silently enable radios or bypass platform restrictions.

