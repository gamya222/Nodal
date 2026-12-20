# Testing

## Phase 1 automated coverage

The JVM suite covers username validation; identity initialization, persistence, UUID/timestamp preservation, invalid updates, and controlled read/write/cancellation failures; permission-history persistence and controlled failures; API-aware permission resolution; filtering; classification; and connectivity state management. The Windows-specific filesystem diagnostics remain in source but are intentionally ignored; they are not passing evidence.

Android instrumentation tests use a real application-private Preferences DataStore and are compiled into the debug Android-test APK. They cover concurrent permission-history writes, concurrent identity initialization, and identity modification after DataStore recreation. They have not yet executed on a device or emulator and therefore do not verify Android behavior yet.

## Windows JVM DataStore diagnostics

`PermissionRequestHistoryRepositoryTest.windowsConcurrentWritesDiagnostic` is ignored after a Windows JVM `IOException` during DataStore atomic rename while testing concurrent writes. `IdentityDataStoreRepositoryTest.identityModificationAfterDataStoreRecreationDiagnostic` is ignored after the same class of atomic-rename `IOException` during a write after reopening DataStore. Both full diagnostic implementations are preserved. The root cause remains unresolved and has not been attributed to OneDrive or production DataStore logic. The Android instrumentation tests above are the required equivalent verification, pending execution.

## Final physical-device verification checklist

- [ ] Install the debug APK and launch the application.
- [ ] Execute all Android instrumentation tests, including the real DataStore concurrency and recreation tests.
- [ ] Complete onboarding with a valid username and confirm invalid names are rejected.
- [ ] Restart the app and verify the local identity persists.
- [ ] Edit the username and verify the UUID remains unchanged.
- [ ] Navigate between home and connectivity settings, including back navigation.
- [ ] Request connectivity permissions explicitly and observe the Android dialogs.
- [ ] Deny at least one permission, verify profile use remains available, then grant it later.
- [ ] Open Android application settings from the app, change a permission, return, and verify state refresh.
- [ ] Toggle Bluetooth and Wi-Fi where supported, return to the app, and verify enabled-state refresh without the app enabling radios.
- [ ] Check unsupported-hardware messaging where applicable.
- [ ] Check both light and dark themes.

## Available devices and limitations

Two physical Android devices are currently available, including a Nothing Phone (3a) Pro. They can validate Phase 1 identity and permission behavior, but cannot validate a three-physical-node relay topology. No Phase 1 radio communication exists.

## Planned deterministic coverage

- Direct A-to-B communication and A-to-B-to-C forwarding.
- Competing/disconnected routes, link failures, transport switching, and loops.
- Queue persistence, retries, expiry, duplicate packets/messages, lost acknowledgements, and idempotent delivery.
- Connection rejection, malformed packets, app restart, and store-and-forward expiry.
- Mixed BLE and Wi-Fi Direct logical routes.

Future tests should inject clocks, dispatchers, and transport implementations when needed.

