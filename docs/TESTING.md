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

## Phase 6 adaptive transport

The targeted JVM suites exercise endpoint eligibility, approved-peer hints, preservation of a healthy link, cooldown, definitive loss, measured latency, and replacement identity mismatch. The connection, TCP framing and Wi-Fi Direct group tests remain part of the affected validation. On-device Room delivery tests exercise interruption, peer isolation, duplicate receipt, and acknowledgement recovery.

For physical handover, keep both phones in Nearby Devices and discover the alternate transport. With a message queued, select the alternate endpoint and accept the new request on the other phone. Confirm that delivery resumes only after the matching UUID is approved. For automatic recovery, first approve the alternate endpoint in the same foreground run, then lose the active link while the alternate hint remains visible. If there is no valid hint, the app must ask the user to select an endpoint. Verify that disconnect or leaving the screen releases the owned resources and restore the original radio settings.

### Phase 6 validation results

All 28 affected JVM tests passed on the final build, including the release-order and wrong-peer regressions. Incremental debug assembly and lint passed. Four on-device Room delivery tests passed before the teardown-only correction.

On the Oppo and Samsung, BLE delivered with Wi-Fi and mobile data off. Wi-Fi Direct delivered with Bluetooth and mobile data off. Enabling Bluetooth while the Wi-Fi Direct session was healthy left the connection on Wi-Fi Direct. On the final build, an explicit Wi-Fi Direct to BLE handover released the old connection, presented a new approval request, and delivered a test message over BLE after acceptance.

After Bluetooth loss, automatic mode found no known eligible replacement and prompted for endpoint selection. A completed automatic fallback in either direction remains unverified on the phones. Intermittent one-sided Wi-Fi Direct discovery was again observed. No different physical peer or in-flight loss during a Phase 6 handover was exercised. Automated tests cover wrong-peer rejection, interrupted delivery, stale completion, and duplicate prevention.

### Automatic fallback stabilization

Before the correction, both radio losses entered recovery. Wi-Fi loss showed a live BLE endpoint without an approved mapping. Bluetooth loss started Wi-Fi Direct discovery without a known alternate. A foreground discovery lease now keeps the temporary hint consistent across radios. The policy nominates an alternate from a hint learned at approval, and the replacement still requires fresh approval and a matching persistent UUID.

BLE to Wi-Fi Direct completed on the first corrected APK. The requester selected Wi-Fi Direct automatically, the recipient accepted, and the queued sample was delivered once. On the same build, the reverse attempt exposed a second issue. The Samsung started BLE advertising roughly 28 seconds after the Oppo began recovery. The earlier 20-second selection window ended before that advertisement. The bounded 45-second BLE recovery window now covers that observed delay. Ordinary discovery still uses 30 seconds.

On the final APK, BLE loss automatically selected Wi-Fi Direct, but Android rejected the P2P connect request before forming a group. Two attempts to establish an initial Wi-Fi Direct session for the reverse retest were blocked by one-sided service discovery. Final two-device acceptance remains pending in both directions. The failure UI kept the outgoing message queued.

The final targeted run passed 28 JVM tests. Incremental debug assembly and lint passed with zero lint errors and eight warnings. Both phones' original radio settings were restored. Neither retained a Wi-Fi Direct group or active discovery.

### Revised BLE-first policy

This revision supersedes the automatic Wi-Fi Direct scenarios above. BLE remains selected while healthy. After link loss, automatic recovery only considers current BLE endpoints associated with the intended peer and still requires approval. If Bluetooth stays unavailable or a known endpoint cannot be found in the bounded window, messages remain queued and the user can retry. Wi-Fi Direct remains available through explicit user selection. The permanent compatibility and validation policy is recorded in AGENTS.md.

The revision passed 20 targeted JVM tests across TransportPolicyTest, ConnectionCoordinatorTest, and BleConnectionFacadeTest. Incremental debug assembly and lint passed with zero errors and eight warnings. Existing Room delivery and physical handover results were retained as historical evidence. No new physical checks were performed for the revised policy. The previously observed intermittent one-sided Wi-Fi Direct discovery remains unresolved.

## Phase 7 secure sessions and trust

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests '*.TlsControlLinkTest' --tests '*.DataStorePeerTrustTest' --tests '*.IdentityDataStoreRepositoryTest' --tests '*.ConnectionCoordinatorTest' --tests '*.BleConnectionFacadeTest' :app:assembleDebug :app:assembleDebugAndroidTest :app:lintDebug
```

Final JVM result was 28 passed, zero failed, and one pre-existing Windows identity recreation diagnostic skipped. The TLS tests use real JSSE handshakes and generated EC certificates over fake transport ports. They cover approval and rejection, duplicate names, fingerprint pinning, trusted reconnection, rejection of a copied UUID with a different key, ciphertext corruption and replay, rejection of a stale message session, same-ID acknowledgements, and reapproval after revocation. The multi-session test uses the production trust store with in-memory Preferences to avoid the known Windows atomic rename failure. Separate tests verified real trust-store reopen and rejection of stale approval after revocation.

Debug assembly, Android test APK assembly, and lint passed. Lint reported zero errors and 10 warnings, including the enabled custom trust-manager warning for the self-signed TOFU certificate path.

The Android Keystore mutual-TLS and Room history preservation instrumentation regressions compiled before devices were available. The existing Room schema required no migration. The on-device results are recorded below.

### Final non-physical audit

A new coordinator regression reproduced an incoming cancellation race while a trust write was suspended. After the fix, the 10 coordinator tests and 3 TLS tests passed with zero failures or skips. The regression checks that cancellation stops the pending write and prevents a late trust confirmation from opening messaging. Incremental debug assembly and lint passed with zero errors and 10 warnings. The custom trust-manager warning remains enabled. Prior trust-store, identity, facade and instrumentation-build results were reused. No physical tests were performed in this audit.

### Physical acceptance attempt

ADB listed one authorized phone (A059P). The second phone did not appear. Android rejected the data-preserving `adb install -r` of the Phase 7 APK with `INSTALL_FAILED_UPDATE_INCOMPATIBLE` because the installed package and the APK have different signing certificates. The existing app and its data were left in place. Wi-Fi, Bluetooth and mobile data were enabled on the visible phone before and after the attempt. No radio settings were changed.

**Follow-up:** ADB subsequently authorized both phones. The Phase 7 app installed and launched on the Oppo CPH2363. With approval, the older instrumentation-only package was replaced on that phone. AndroidJUnitRunner reported `OK (2 tests)` for `AndroidKeystoreTlsTest.platformTlsAuthenticatesBothKeystoreKeysAndReusesTheLocalIdentity` and `MessageDeliveryTest.phaseFourHistoryAndQueueSurviveTrustInitializationAndRevocation`. The latter verified history and an unchanged queued message ID in a test Room database. Two-phone transport acceptance was exercised separately below.

**Signing follow-up:** Both phones remained authorized. On the A059P, Android retained Nodal package metadata but reported the package uninstalled for every listed user. ADB returned no installed APK path, and the former base APK path could not be read. The original certificate could therefore not be verified from the phone. The Phase 7 APK's public signing certificate matched the local debug keystore. No original or alternate signing configuration was found in the repository or checked local locations. The prior signer mismatch and successful Oppo instrumentation results stand. No installation, app-data cleanup, identity change, or radio change was performed in this follow-up.

### Two-phone Phase 7 acceptance using isolated installations

The original application ID still failed to update on the A059P with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`. An incremental debug build under `com.nodal.app.phase7acceptance` installed and launched on the A059P (API 37) and Oppo CPH2363 (API 34). Both isolated profiles started with separate identities, trust and chat data. The original installation and its data were left untouched. These runs cover real BLE and Wi-Fi Direct communication using the isolated profiles. Updating the A059P's legacy installation and exercising its retained data remain unverified.

| Check | Result | Evidence |
| --- | --- | --- |
| First-contact BLE approval and messaging | PASS | The Oppo showed the incoming request and required explicit acceptance. Both phones displayed an approved BLE connection. Synthetic messages traveled in both directions and showed Delivered. |
| Trusted reconnection and persistence after restart | PASS | Both isolated apps were force-stopped and relaunched. A new BLE request reached the approved state on both phones without a recipient accepting again. |
| Rename preserves identity | PASS | The A059P kept the same displayed Nodal ID after a profile rename. A focused on-device test independently verified preservation of the full UUID and creation timestamp during another rename. |
| Queue recovery and history | PASS | A message showed Queued while offline and Delivered after the restart and BLE reconnect. The receiving Room history contained exactly one row for it, and existing test history survived revocation. |
| Revocation and fresh approval | PASS | A focused instrumentation test called the production trust repository against the A059P's isolated trust store and verified that the real peer was revoked. The Oppo's next BLE request showed Accept on the A059P. Both phones reached the approved state after explicit acceptance. Phase 7 has no user-facing revocation action. |
| Secure Wi-Fi Direct messaging | PASS | Both phones displayed an approved Wi-Fi Direct connection and exchanged synthetic messages with delivery acknowledgements. The A059P's Room history confirmed receipt from the Oppo. |

The two previously passing Oppo Keystore and Room instrumentation results were reused. The separate isolated A059P acceptance test passed once. The observed sessions used mutual TLS. Emoji was not exercised in this run. Wi-Fi, Bluetooth and mobile-data settings matched their starting values on both phones.
