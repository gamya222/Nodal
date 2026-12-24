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


## Phase 1 stabilization manual acceptance — passed

Physical Phase 1 acceptance has passed. The checklist below records the scope for future verification.

- Cold launch in light and dark mode. Check the starting window and first frame.
- Navigate between home, profile editing and connectivity in dark mode. Check text, labels, outlines, buttons and permission descriptions.
- Switch light to dark and dark to light while the app is open. Check system bars and navigation after recreation.
- Open the keyboard on onboarding and profile editing. Check scrolling and system bar spacing.
- Verify Wi-Fi radio state and network association separately. Explicit radio disable and restore were confirmed on the connected device. Quick Settings can disconnect a network while Android still reports the radio enabled. The reason for that platform behavior remains unconfirmed.
- Toggle Bluetooth and verify its state.
- Grant, deny and revoke permissions in Android settings. Verify the request action is disabled when all are granted, and settings remain available for recovery.
- Restart and verify the username and device identity persist. Repeat with internet unavailable.
- Android instrumentation execution remains unverified. Its APK was compiled during the earlier validation.

## Phase 2 BLE discovery — physical acceptance passed

Run only the new discovery JVM suites and incremental checks for this change.

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests 'com.nodal.app.domain.discovery.*Test' assembleDebug lintDebug
```

`DiscoveryProtocolTest` passed 3 tests and `DiscoverySessionTest` passed 8 tests, with zero failures or skips. The incremental APK build and lint passed. Lint reported zero errors and eight existing warnings. Phase 1 validation was reused.

On one BLE-capable phone, an in-place install preserved app data. Android reported successful scanner registration and Nodal displayed advertising active after the platform success callback. Explicit Stop, the 30-second timeout, Back, app backgrounding and disabling Bluetooth ended the session. Re-enabling Bluetooth restored availability. The remaining physical acceptance checks, including permission dialogs and rotation, were subsequently completed.

For mutual discovery, install the same APK on two compatible BLE-advertising phones. Leave Bluetooth enabled, disconnect infrastructure networking where practical, and overlap explicit discovery sessions. Verify each phone sees one row for the other and repeat observations update it. Stop one phone while the other still scans and check that the peer expires after 15 seconds. Verify both phones stop cleanly and restore any changed settings. Mutual discovery passed on two Android devices. Early testing exposed duplicate rows after rapid restarts, which the NOD-009 correction resolved.

### NOD-009 restart acceptance — passed

The targeted run passed all 15 tests across the protocol, session and token-provider suites. The incremental debug build passed. Two-device acceptance confirmed that rapid restarts updated the same peer row and that the row expired normally while the receiver continued scanning.

Use the corrected APK on both phones. Start A and then B, and confirm A shows exactly one peer. Quickly stop and restart B while A is still scanning, keeping each gap below 15 seconds. Repeat and verify the same row continues to receive updates. Stop B early enough that A has more than 15 seconds left in its own session, then check that the row expires while A is still scanning.

## Phase 3 automated and physical acceptance — passed

JVM coverage exercises bounded control-frame encoding, malformed rejection, fragmentation/reassembly, request cancellation, stale-session isolation, rejection, incoming explicit-decision behavior, and approval only after identity exchange plus completion acknowledgement. The tests use fakes for Android GATT. The two-device checks below supplement this coverage.

The production notification queue has deterministic JVM coverage for callback sequencing, stale-peer callbacks, immediate submission failure and timeout. A failed notification transport is conservatively invalidated until GATT disconnect, preventing same-peer delayed callback ambiguity.

`BleConnectionFacadeTest` uses the production client/server port contracts with fakes to cover incoming ownership, readiness gating, stale callbacks, cancellation, disconnect cleanup and foreground Bluetooth-loss termination.

The stabilization run passed 17 targeted connection, queue and facade tests with zero failures or skips. Incremental debug assembly and lint passed. Lint reported zero errors and eight existing warnings. The developer manually accepted the corrected build on two Android devices.

Two-device procedure: discover mutually, request from A to B, verify B sees an incoming request, accept and verify both show the exchanged peer display name, then disconnect from either device. Repeat rejection and requester cancellation. Confirm an active connection survives discovery timeout, and Bluetooth disablement or permission loss ends it safely. No claim of encrypted, verified, or persistent trust is made.

### Phase 3 stabilization evidence

Both phones discovered each other, approved requests, and kept an approved connection after discovery expired. Recipient-side disconnect cleared both screens, and the phones exchanged another request within the original discovery session. Requester cancellation cleared the receiving screen. Duplicate Accept taps produced one approved connection. Disabling Bluetooth cleared the approved connection, and Bluetooth was restored afterward. In a near-simultaneous request test on the final build, one phone reported the collision and the other showed rejection. Neither remained waiting for a decision in those samples.

Timing used a single host stopwatch and ADB UI snapshots. Before the changes, rejection was already visible on the requester at its first sample (2.47 s) and the requester still showed Connected at its first sample after recipient disconnect (2.54 s). After the changes, rejection was visible by 2.51 s and deliberate disconnect by 2.59 s. These are UI observation times, including the ADB dump overhead. The two rejection samples do not establish a latency improvement. The measurements do not isolate wire latency or demonstrate sub-second response. Unexpected link loss still depends on Android reporting disconnection.

## Phase 4 direct messaging and keyboard layout — accepted

Run the directly affected JVM suites and incremental APK and lint checks:

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests 'com.nodal.app.domain.messaging.*' --tests 'com.nodal.app.domain.connection.*' --tests 'com.nodal.app.data.connection.*' assembleDebug assembleDebugAndroidTest lintDebug
```

Run `com.nodal.app.data.messaging.MessageDeliveryTest` on an authorized Android device. The tests use real Room databases for reopen, uniqueness, conflicting duplicates, failed writes and interrupted delivery. They use controlled transport callbacks to exercise acknowledgement loss and mismatched session or peer IDs.

The first two-phone run used the existing approved BLE link with Wi-Fi and mobile data disabled. Both phones displayed the other phone's sample message and the sender showed Delivered. Additional samples arrived, leaving and reopening chat preserved approval, and a message created after disconnect showed Queued. On the final build, a fresh offline sample remained queued after force-stop and cold launch. After approval, the receiving phone displayed one copy and the sender showed Delivered for that message. Tapping Send with a 453-byte draft left it unchanged. Network settings were restored after the offline runs.

Final validation passed 21 targeted JVM tests, four on-device Room and delivery tests, debug APK assembly, Android test APK assembly, and lint with zero errors and eight warnings. Unicode and emoji passed automated codec and database coverage. Controlled delivery tests covered interrupted writes and lost acknowledgements.

The developer accepted Phase 4 messaging and the keyboard correction on two Android phones. With the keyboard open, the composer met the keyboard edge. The header, Send button and latest message remained visible through opening and closing. After the layout change, incremental debug assembly and lint passed with zero errors and eight existing warnings.

## Phase 5 Wi-Fi Direct and TCP

The targeted suite covers partial and adjacent TCP records, malformed lengths, truncated input, introduction compatibility, real loopback sockets in both logical roles, group peer selection, stale logical callbacks, and approval-gated delivery through the production facade. The Phase 4 on-device Room results carry forward.

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests 'com.nodal.app.data.connection.*' --tests 'com.nodal.app.domain.connection.*' --tests 'com.nodal.app.domain.messaging.*' :app:assembleDebug :app:lintDebug
```

The final incremental run passed 30 targeted JVM tests with zero failures or skips. Debug APK assembly passed and lint reported zero errors and nine warnings. ADB listed no connected devices.

The completion check reran the two Wi-Fi Direct group tests after the discovery and group cleanup fixes. Both passed. Incremental debug assembly and lint passed with zero lint errors and nine warnings. Earlier transport and messaging results were reused.

The developer confirmed successful Phase 5 physical acceptance. The handover records the overall result and supplies no individual check results.

### Two-device regression procedure

Install the same debug APK on two authorized phones, preserving app data. Leave Wi-Fi enabled and disconnect from infrastructure Wi-Fi and mobile data. Start Wi-Fi Direct discovery on both phones. Let A request B, respond to any Android invitation, then accept the Nodal request on B. Verify the transport label and send text both ways. Confirm Delivered follows receiver persistence. Test Reject, Cancel, simultaneous requests, disconnect, group release, and a fresh connection. Disable Wi-Fi during a send, reconnect to the same approved peer, and verify the queued message arrives once. Check that a different approved peer cannot receive the queue and that BLE still works after Wi-Fi Direct ends. Restore the original device settings.

### Two-device stabilization results

On the Oppo CPH2363 and Samsung SM-M115F, the diagnostic build passed Nodal request rejection, requester cancellation, and repeated Wi-Fi Direct reconnections without cycling Wi-Fi. Both devices reached TCP readiness before app approval. In a radio-cut test, the sender kept the sample queued and it arrived exactly once after reconnection. The diagnostic trace did not establish that TCP had begun writing before the radio cut.

The delayed-owner loopback regression reproduced a startup race when six immediate connection refusals exhausted the retry count before the listener bound. The TCP client now retries with backoff within a 10-second elapsed-time deadline. The final run passed six TCP tests and two Wi-Fi Direct group tests, with zero failures or skips. Incremental debug APK assembly and lint passed with zero lint errors and eight warnings. The cause of intermittent one-sided DNS-SD discovery was not established.

The developer confirmed the two-phone reconnect retest on the final APK and the Wi-Fi-loss check during an in-flight send. This completes the Phase 5 physical stabilization acceptance.

After testing, Nodal exited the Nearby Devices screen and both phones reported no formed Wi-Fi Direct group and discovery stopped. The original radio settings were restored and verified on both devices. The Oppo had Wi-Fi on, mobile data off, and Bluetooth off. The Samsung had Wi-Fi, mobile data, and Bluetooth on.
