# Progress

## Current phase

Phase 7 — Secure identity, persistent trust, and authenticated sessions. Physical acceptance passed on two isolated Android installations.

Room persists history and queued messages. On two phones, bidirectional BLE delivery worked offline, and a queued message survived relaunch and delivered after fresh approval. Both phones kept the header, Send button and latest message visible when opening and closing the keyboard.

## Completed

- Phase 0 foundation remains in place with Compose, Material 3, Navigation and Hilt.
- DataStore-backed identity supports persistent UUIDs, validated usernames and profile editing. Save completion and failure are handled explicitly.
- Connectivity settings provide API-aware permission requests, request history, recovery navigation and lifecycle refresh.
- System-adaptive starting windows and shared Compose surfaces support light and dark themes and safe window insets.
- Wi-Fi radio state and Wi-Fi network association are displayed separately. Foreground observation updates both as the platform changes.
- BLE advertising capability is reported as unknown when it cannot be established.

## Validation

- The previous full Phase 1 validation passed debug APK compilation, JVM tests, lint and Android-test APK compilation. The JVM suite had 45 tests, 43 passed, 0 failed and 2 documented Windows DataStore skips.
- Targeted identity/connectivity validation passed after the save and capability corrections.
- The final Wi-Fi change passed incremental APK compilation, 9 targeted tests and lint with 0 errors and 8 existing warnings.
- Physical acceptance of Phase 1 is complete. The explicit Wi-Fi radio test confirmed enabled/connected, disabled/disconnected and restored enabled/connected states. The original Wi-Fi setting was restored.
- Android instrumentation execution remains unverified. The Android-test APK was compiled during the earlier validation.

## Known issues

- Two Windows JVM DataStore diagnostics remain intentionally skipped after atomic-rename IOExceptions. Their root cause remains unconfirmed.

## Phase 2

- Nearby Devices starts an explicit 30-second BLE advertising and scan session. Leaving the destination, pausing the app or rotating the device ends the session.
- Discovery uses temporary peer tokens, merges repeat observations and clears the results when discovery stops. Peer observations confer no trust, approval or messaging capability.
- Phase 2 incremental debug APK compilation and lint passed. Lint reported zero errors and eight existing warnings. After NOD-009, all 15 targeted JVM tests and the incremental debug build passed.
- One physical phone confirmed scanner registration, advertising startup, the 30-second timeout, explicit Stop, screen exit, app backgrounding and session cancellation when Bluetooth was turned off. The original Bluetooth setting was restored. Two Android devices subsequently passed mutual discovery and final physical acceptance.
- NOD-009 keeps the temporary discovery token across rapid restarts and rotates it after 30 seconds of inactivity. The 15-second observation TTL and BLE wire format are unchanged. Two-device testing confirmed that rapid restarts update one peer row and that the row expires normally once observations stop. The token is process-local and provides no authentication or continuity guarantee across process death.
- Connection handshakes, messaging, additional transports and background discovery remain future phases.

## Phase 3

- Foreground BLE GATT control and approval passed developer acceptance on two Android devices. Stabilization covered NOD-010 through NOD-014, including rejection, cancellation, disconnect, and reconnection during active discovery. All 17 targeted JVM tests, incremental debug assembly, and lint passed. Lint reported zero errors and eight existing warnings.
- The connection protocol is versioned and bounded; discovery identifiers remain distinct from exchanged persistent identities.
- Phase 3 covered connection approval. Messaging was introduced in Phase 4 and the Wi-Fi Direct path in Phase 5.

## Phase 5

- Nearby Devices offers explicit Wi-Fi Direct discovery and connection alongside BLE. Both transports share the same approval, Room history, queued delivery and acknowledgement logic.
- Wi-Fi Direct uses Android group formation and bounded foreground TCP framing.
- Incremental debug assembly and lint passed. The targeted connection and messaging suites passed 30 JVM tests with zero failures or skips.

## Phase 7

- The profile retains its existing UUID and displays a read-only short Nodal ID.
- BLE and Wi-Fi Direct use the same mutual TLS 1.3 channel, Android Keystore identity keys, and locally pinned contact keys. First contact requires approval. A known peer can reconnect only after authenticating with its pinned key.
- Trust is stored separately from Room history. Revocation closes an affected session and requires fresh approval. Incompatible builds cannot exchange plaintext.
- Final non-physical audit fixed a race between incoming cancellation and trust confirmation. All 13 affected JVM tests passed. Incremental debug assembly and lint passed with 0 errors and 10 warnings.
- On-device Keystore and Room regression tests passed on the Oppo. Two isolated installations passed BLE approval and messaging, trusted reconnection after restart, identity preservation after a rename, revocation and fresh approval, exactly-once receipt of the tested queued message, and secure Wi-Fi Direct messaging.
- A signing mismatch blocked an in-place update of the original A059P package. Its original data was preserved, and migration of that installation remains unverified. [Testing notes](docs/TESTING.md#two-phone-phase-7-acceptance-using-isolated-installations) record the acceptance evidence and limitations.
