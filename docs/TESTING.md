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

## Phase 8 contacts, reconnection and profile updates

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests '*.TrustedReconnectScheduleTest' --tests '*.ConnectionCoordinatorTest' --tests '*.ConnectionControlProtocolTest' --tests '*.TlsControlLinkTest' --tests '*.BleConnectionFacadeTest' --tests '*.DataStorePeerTrustTest' --tests '*.DiscoverySessionTest' --tests '*.DiscoveryTokenProviderTest' --tests '*.TransportPolicyTest' --tests '*.NotificationQueueTest' :app:assembleDebug :app:assembleDebugAndroidTest :app:lintDebug
```

The targeted JVM run reported **53 passed, 0 failed, 0 skipped**. It covered first-contact approval, changed-key rejection, separate bindings for colliding short IDs and duplicate names, negotiated compatibility with a legacy TLS peer, trusted reconnection, live and offline rename, stale profile updates, online and offline revocation, message gating, notification serialization, and bounded foreground discovery and cleanup. These tests use fake transport links with real JVM TLS handshakes where appropriate.

Incremental debug and instrumentation APK assembly passed. Lint passed with **0 errors and 10 warnings**. A host SQLite check ran the production migration and queries against the exported version-1 schema and verified unchanged legacy rows and queued state, new unread counts and monotonic read markers. The Android Room execution is recorded below.

### Physical acceptance checklist

- Run `MessageMigrationTest` and open an in-place upgraded Phase 7 installation with the matching signer. Confirm existing identity, history, trust and queue data remain available.
- Open Add Contact on both phones, verify first-time BLE approval and the transition to chat. Send text and emoji offline and verify persisted delivery acknowledgements.
- Reopen the app and bring a trusted peer back into range. Verify bounded automatic BLE reconnection and exactly-once delivery of a queued message. Check Bluetooth loss and restoration, foreground exit and activity recreation. Use three devices to exercise scheduling between multiple saved contacts.
- Rename a connected contact and confirm that the conversation list and open chat update. Repeat while the peer is offline and reconnect without sending a message.
- Remove a contact while connected and confirm the peer also loses the relationship. Repeat while unreachable and confirm that queued messages remain blocked until fresh approval.
- Verify explicit Wi-Fi Direct still works and that ordinary text does not automatically switch to it.

### Phase 8 observed device results

The A059P and Oppo CPH2363 both updated in place with `adb install -r` using `com.nodal.app.phase7acceptance`. Both real test databases moved from Room version 1 to 2. Each retained its one conversation and five existing message rows. The test compared the existing message rows, conversation keys and identity DataStore bytes before and after migration. The original application ID and its app data were outside the test.

| Check | Result | Evidence |
| --- | --- | --- |
| Android Room migration regression | PASS | `MessageMigrationTest` reported `OK (1 test)` on the A059P. An initial test assertion expected a valid duplicate to return false. The DAO intentionally acknowledges an already persisted message again, and the corrected test verifies that the duplicate adds neither a row nor an unread message. |
| Foreground BLE reconnection | PASS | After the upgrade, both retained contacts showed Online with no approval action. After restarting the A059P isolated app, both phones returned to the same BLE conversation without approval. |
| Live rename and stable identity | PASS | Renaming the A059P kept its displayed Nodal ID. The new name appeared in the Oppo’s open chat header and conversation list. |
| Offline rename, unread and queue recovery | PASS | The Oppo renamed and queued a message while the A059P app was stopped. After reconnect, the A059P showed the new name and one unread message. Room contained one received row on the A059P and one Delivered row on the Oppo for that message. |
| Connected removal and fresh approval | PASS | The A059P displayed the removal confirmation and changed to Trust revoked. The Oppo displayed contact removal, and both retained the message history. A fresh BLE request produced an incoming approval prompt. Accept opened the existing chat on both phones. |
| Explicit Wi-Fi Direct from idle | PASS | With BLE sessions released, both phones opened the existing conversation over Wi-Fi Direct. Room contained one Delivered row on the sender and one received row on the peer. |
| Explicit switch from active BLE to Wi-Fi Direct | FAIL | On the observed attempt the A059P reported “Wi-Fi Direct group disconnected” and the Oppo reported “Another Nodal connection is active.” The later idle-start test succeeded. The cause of the active-switch failure remains unconfirmed. |
| Offline removal and queue protection | PASS | The Oppo revoked trust while the A059P app was stopped. After the A059P reopened, its local contact remained offline and the new message remained Queued on the Oppo, with no received row on the A059P. Fresh approval restored the link. Room then showed one received row on the A059P and one Delivered row on the Oppo. |
| Bluetooth loss and restoration | PASS | Disabling Bluetooth on the A059P made both open chats show Offline. Re-enabling Bluetooth restored the BLE connection on both phones without manual selection or approval. |

The original test display names and radio settings were restored. A final comparison showed the original five messages, conversation keys and identity DataStore bytes unchanged on both phones. Three synthetic messages were added to each test history. Activity recreation, three-device scheduling, and physical emoji delivery were not exercised. The active BLE-to-Wi-Fi Direct switch failed in this run. The successful retest is recorded under [replacement reservation correction](#phase-8-replacement-reservation-correction). The original A059P installation remains outside the upgrade check because of its signing mismatch.

### Phase 8 active BLE-to-Wi-Fi Direct stabilization

The previous sequence waited only for the initiator's BLE release. A regression with a deliberately delayed Android disconnect callback showed that the receiver still owned BLE and refused Wi-Fi Direct. The corrected sequence prepares both phones over the approved BLE session. It releases the receiving BLE owner before Wi-Fi reservation when the callback is still pending. The replacement requires the pinned peer and the matching switch ID. A second regression verifies that a group failure releases the reservation for BLE recovery.

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests '*.TlsControlLinkTest' --tests '*.BleConnectionFacadeTest' --tests '*.ConnectionCoordinatorTest' --tests '*.ConnectionControlProtocolTest' --tests '*.WifiDirectGroupTest' --tests '*.TransportPolicyTest' --tests '*.TrustedReconnectScheduleTest' :app:assembleDebug :app:lintDebug
```

The targeted run reported **38 passed, 0 failed, 0 skipped**. Incremental debug and isolated APK assembly passed. Lint passed with **0 errors and 10 warnings**. Earlier Phase 8 Room and contact acceptance results were reused.

Both isolated installs updated in place and established a trusted BLE session. Android's Wi-Fi Direct history identified a stale group from the preceding Nodal test. One controlled A059P Wi-Fi cycle released it. The Oppo later reappeared in ADB, and the two-phone verification proceeded.

**Physical retest: FAIL.** In one explicit attempt, the Oppo accepted the authenticated preparation and the A059P released its BLE owner and reserved the replacement. Android formed a new group on both phones and reported a connected client on the Oppo. The Oppo queried group information while the group was active but produced no application-side Wi-Fi reservation. The A059P ended the TCP attempt, Android removed the group, and the Oppo's reservation expired. The record establishes failure before receiver-side application reservation. It does not establish whether the recipient's group information was incomplete or whether the discovered-peer match rejected it. The corrected application ownership path passed the delayed-disconnect regression. Both phones subsequently returned to the chat over BLE without another approval. No Wi-Fi test message was sent, and the original radio settings were confirmed. No second switch attempt was made.

### Phase 8 replacement reservation correction

The previous receiver path required one recently discovered DNS-SD peer even after accepting a prepared switch. It could return without reserving the replacement when discovery was one-sided or Android reported the group before supplying the client list. A deterministic regression reproduces those inputs. The historical device logs did not capture the exact group-info payload.

Preparation still requires an approved foreground BLE session with the handoff capability and a live Wi-Fi Direct run with no selection or owner. An existing Android group at discovery startup remains a blocker. A late callback from another run or ticket, conflicting transport role, occupied replacement slot, unavailable radio, or a group with multiple peers cannot advance the prepared switch. Early group and connection information is reconsidered while the reservation remains bounded. TCP and TLS can then fail independently. The receiving app claims a provisional group only after the pinned peer proves the matching ticket and reaches approval. Failed attempts release the reservation for BLE recovery.

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests '*.TlsControlLinkTest' --tests '*.BleConnectionFacadeTest' --tests '*.ConnectionCoordinatorTest' --tests '*.ConnectionControlProtocolTest' --tests '*.WifiDirectGroupTest' --tests '*.TcpControlFramesTest' --tests '*.TrustedReconnectScheduleTest' :app:assembleDebug :app:lintDebug
```

The targeted run reported **42 passed, 0 failed, 0 skipped**. It covered early group delivery, a group owner with a delayed member list, delayed BLE acknowledgement, a skipped DNS-SD observation, blocked automatic BLE during the handoff, stale and duplicate callbacks, TCP-startup failure with BLE recovery, and authenticated replacement. Debug assembly and lint passed. Lint reported **0 errors and 10 warnings**. The previous Room, rename, and contact acceptance results were reused.

**Physical retest: PASS.** Both isolated APKs updated in place. In one explicit switch from an active BLE chat, the Oppo accepted the prepared Wi-Fi Direct route as group owner while Android reported zero members. It released the old BLE owner, started TCP, and authenticated the matching replacement. The A059P joined as client. Both returned to the same chat over Wi-Fi Direct. Room recorded exactly one Delivered row on the A059P and one received row on the Oppo for the same test message. Normal disconnect returned both Android Wi-Fi Direct stacks to Idle. The original radio settings, identity DataStore bytes, conversation keys, and legacy history matched their baselines. No second attempt was made.

Activity recreation, three-device scheduling, and physical emoji delivery remain separate unverified items. The original A059P app's upgrade remains unverified because of the signing mismatch. The successful reservation trace verifies the zero-member callback case on these phones. It does not establish that the earlier attempt supplied the same group-info payload.

## Phase 9 backup container groundwork

The focused BackupContainerTest exercises round-trip encryption, fresh
salt/nonce output, wrong passwords, tampered salt, nonce, ciphertext and
tag, unsupported versions, excessive KDF and size parameters, truncation,
and trailing bytes. BackupSnapshotTest exercises authenticated application payload round trips, preservation of profile, contact, conversation and queued message records, password recovery for credential-written files, duplicate and relationship checks, and the payload size limit.

BackupRestoreTest uses production Room, DataStore and Android Keystore to check replacement confirmation, stable IDs, fresh installation fingerprints, renewed approval, and recovery from a failure after DataStore writes but before the Room commit. The instrumented migration test uses both Room migrations. Run those instrumentation cases during device acceptance. Also exercise the actual SAF documents and folder providers, periodic job scheduling, cancellation, lost grants or Keystore keys, password changes, process death, and fresh approval against a device still pinning the original key.

The final targeted JVM run reported **48 passed, 0 failed, 1 skipped**. The existing Windows atomic-rename diagnostic remains skipped. Incremental debug and instrumentation APK assembly passed. Lint passed with **0 errors and 9 warnings**. The compiled Android cases also cover scheduling, cancellation, lost folder permission and missing Keystore material using the production backup controller with controlled scheduling and grant inputs. The Android cases were compiled for physical acceptance.

## Phase 9 physical acceptance

The Phase 9 app was installed on an Oppo CPH2363 and a Samsung SM-M115F using ADB. The Samsung accepted the matching instrumentation APK and reported **OK (5 tests)** for BackupRestoreTest and MessageMigrationTest. The Oppo already held a differently signed instrumentation package, which was preserved. An additional APK built from the same source with application ID com.nodal.app.phase9acceptance provided a fresh restore target on the Oppo. Existing packages and app data were preserved and the initial Wi-Fi, Bluetooth and mobile-data settings matched their final values on both phones.

| Check | Result | Observed evidence |
| --- | --- | --- |
| Password-protected manual backup | PASS | Android's document picker saved the encrypted backup. The app updated its last successful backup time. A subsequent export contained a synthetic chat with one delivered message and one pending message. |
| Restore into a fresh installation | PASS | The isolated Oppo installation opened onboarding, selected the populated file through Android's document picker, authenticated it, and confirmed restore. |
| Identity, trust records and message state | PASS | The full conversation owner and peer IDs, message IDs, timestamps, and contact fingerprint matched the source. The isolated database contained one conversation, one previously delivered message and one queued message. Imported trust required renewed approval. |
| Wrong password | PASS | The restored installation displayed the authentication error. The profile, trust, conversation, message IDs and delivery states matched the pre-attempt values. |
| Corrupted backup | PASS | The correct password could not authenticate a copy with altered ciphertext. The same stored records remained unchanged. |
| Automatic backup | PASS | A real JobScheduler invocation wrote a completed encrypted file to the folder selected in Android's picker and updated the success status. The job was triggered on demand for acceptance. |
| Disable automatic backup | PASS | Disabling removed the scheduled job. A later forced invocation reported that the job did not exist. |
| Missing folder access | PASS | Temporarily making the selected folder unavailable caused the real job to show a recoverable storage-access error and preserve the previous success time. The test restored the folder. The Android instrumentation case separately exercised a missing persisted grant. |
| Interrupted restore recovery | PASS | On-device instrumentation injected an interruption after DataStore writes and before Room commit. Production rollback kept the old conversation rows and restored the previous profile and trust. The test used controlled interruption rather than killing the live app process. |
| Changed key and renewed approval | PASS | The Samsung rejected the restored peer with its old pin, and no queued message arrived. The tester explicitly removed the old synthetic binding, retried, and accepted the incoming approval prompt on the restored installation. |
| Queued delivery exactly once | PASS | The restored sender reached Delivered. The Samsung stored exactly one received row carrying the original queued message ID. |

The synthetic BLE session was disconnected. Temporary backup files and the generated test password were removed. The app and isolated acceptance installation remain installed. The standard debug APK was regenerated at its usual output path after the isolated build.

**PHASE 9 PHYSICALLY ACCEPTED**

## Phase 10 message deletion

The final targeted JVM run passed 47 tests with zero failures or skips. It covered the original send clock and two-minute boundary, malformed deletion frames, authentication and session binding, real TLS through the Wi-Fi Direct test adapter, capability negotiation with older peers, revocation, schema 1 backup compatibility, and backup tombstone validation and merging.

A host SQLite check applied the production Room 3→4 SQL to the exported Phase 9 schema. It compared the resulting columns and indices with the version 4 schema, verified existing conversation, read and delivery records, and checked the production preview and late-acknowledgement queries after a body-free deletion.

The incremental debug and instrumentation APK builds passed. Lint reported zero errors and nine existing warnings. The Android tests for Room migration and reopen, deletion ordering and authorization, Compose actions, and crash-safe backup replacement compiled. They were not executed on a device or emulator.

Physical acceptance should exercise both deletion actions on open chats, offline and in-flight deletion across reconnect, duplicate request and acknowledgement handling, changed or revoked keys, a manual Wi-Fi Direct session, activity recreation, and restore from both backup schemas without resurrecting known deletions. The Phase 9 physical acceptance does not cover the new feature.

### Phase 10 physical acceptance

The Phase 10 APK updated in place on the Oppo CPH2363 and Samsung SM-M115F. The Oppo's pre-existing isolated test installation was also updated using the same sources under its existing package ID. This retained the trusted test pair and both sets of existing app data. The Samsung passed all eight focused Android instrumentation tests covering deletion persistence, authorization, migration, backup replacement and the chat menu.

| Scenario | Result | Observed evidence |
| --- | --- | --- |
| Delete for Me | PASS | Samsung hid its incoming copy and retained a body-free local marker. The Oppo's sent copy remained visible. The Samsung copy stayed hidden after BLE reconnection. |
| Delete for Everyone over BLE | PASS | The sender used the action within two minutes. Both open chats showed the placeholder and the sender showed Deletion confirmed. |
| Eligibility | PASS | The recipient's menu offered only local deletion. The sender's menu also offered only local deletion for a Phase 10 message observed at 259 seconds of age. |
| Offline deletion | PASS | The sender recorded Deletion pending while the recipient was stopped. After reconnect, the recipient showed a placeholder and the sender confirmed the matching deletion. |
| Queued cancellation and late updates | PASS | The sender recorded Canceled before sending with zero attempts. No recipient copy appeared after reconnect. Focused Android instrumentation verified replay suppression and that a late delivery acknowledgement did not resurrect a deleted row. |
| Restart and backup restore | PASS | Both apps retained their deletion state after restart. A password-protected backup restored into a fresh isolated Samsung package with the same two remote markers and one hidden local marker. All three kept their original message IDs and empty bodies. The focused restore instrumentation separately verified that an older backup did not requeue a locally deleted message. |
| Wi-Fi Direct | PASS | An initial BLE-to-Wi-Fi Direct handoff failed before authentication. A separate explicit connection from idle reached an authenticated Wi-Fi Direct chat. The sender confirmed deletion, the recipient no longer showed the original, and both databases recorded body-free deletion markers for the same message ID. |

Temporary backup files and the generated test password were removed. Both phones kept their original Wi-Fi, Bluetooth, and mobile-data settings. No functional changes were needed for acceptance.

**PHASE 10 PHYSICALLY ACCEPTED**

## Phase 11 attachments

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests '*.AttachmentProtocolTest' --tests '*.BackupContainerTest' --tests '*.BackupSnapshotTest' --tests '*.TlsControlLinkTest' --tests '*.ConnectionControlProtocolTest' --tests '*.ConnectionCoordinatorTest' --tests '*.MessageDeletionTest' --tests '*.BleConnectionFacadeTest' :app:assembleDebug :app:assembleDebugAndroidTest :app:lintDebug
```

The targeted JVM run reported **50 passed, 0 failed, 0 skipped**. Host coverage included wire bounds, size and transport thresholds, staged-source failure, low storage, duplicate chunks, integrity rejection, idle leases, backup compatibility, and attachment framing on an approved TLS session. A host SQLite check ran the production Room 4→5 migration against the exported version-4 schema. It preserved the Phase 10 queue, deletion marker, conversation, read state, and restore journal and matched the new exported table and index.

Incremental debug and instrumentation APK builds passed. Lint reported **0 errors and 12 warnings**, including filesystem free-space advisories. Android cases for consent, file round trips with fake transports, revoked trust, lost acknowledgements, Wi-Fi setup failure, transport replacement, and Room migration compiled. The Android cases and on-radio transfers await device execution.

### Physical acceptance checklist

- Upgrade a Phase 10 copy and run the Android attachment and migration tests. Verify existing chats, queued text and deletion markers.
- Select and preview an image, then cancel. Confirm there is no remote offer. Test document selection and unavailable URI access.
- Send a small file over BLE. Reject one offer, accept another, and observe progress, verified delivery and the exported file. Measure the 32 KiB case.
- Accept a larger file over Wi-Fi Direct. Verify no Wi-Fi setup before acceptance, resume existing chat over BLE after the idle timeout, and try a setup failure without oversized BLE fallback.
- Interrupt, cancel, retry, revoke, and rotate during transfers. Confirm stable IDs, no duplicate received file, and text progress on BLE where available.
- Test both deletion actions, backup restore of attachment details, the exclusion of file contents, and preservation of prior deletion markers.

## Phase 12 background communication

The targeted JVM selection covers service admission and ownership tokens, default opt-out, stale lifecycle callbacks, Bluetooth prerequisites, bounded discovery and backoff, notification eligibility, trusted handshake and rejection, BLE facade cleanup, TLS, and affected attachment and deletion protocol regressions. Android tests use real Room to check that a committed text message triggers one notification event while a duplicate can still be acknowledged, and that a changed key cannot claim or acknowledge a pinned queue entry.

The Phase 12 run of CommunicationOwnershipTest, DiscoverySessionTest, TrustedReconnectScheduleTest, BleConnectionFacadeTest, ConnectionCoordinatorTest, TlsControlLinkTest, MessageDeletionTest and AttachmentProtocolTest passed **55 tests, with 0 failed and 0 skipped**. Incremental `assembleDebug`, `assembleDebugAndroidTest` and `lintDebug` passed. Lint reported 0 errors and 12 warnings. The Android tests compiled and remain unexecuted. No physical acceptance was performed for Phase 12, and Phase 11 attachment physical acceptance remains pending.

### Physical acceptance checklist

- Upgrade an existing installation. Confirm the default remains disabled and contacts, pending messages, deletions and attachments are preserved.
- Enable background communication with Nodal open. Check the service indicator, Stop action, app toggle and recovery after denied Nearby Devices permissions or a disabled Bluetooth radio. Confirm there is one service and one BLE session during activity recreation.
- On two trusted phones, minimize and turn screens off. Check trusted reconnection, profile updates, queued texts and deletes, and durable delivery acknowledgements. Move out of range and return. Check that revoked and changed keys cannot authorize traffic and that an unknown peer needs a foreground approval.
- On API 33 or later, deny notifications and verify storage and delivery. Grant them and verify generic content, opt-in previews, the correct conversation on tap, unread counts, and no duplicate alert or alert for a visible chat.
- Minimize during an accepted BLE attachment and an explicit Wi-Fi Direct transfer. Check recovery with the same transfer ID, file integrity, and owned-group cleanup. Confirm the background service does not initiate Wi-Fi Direct.
- Observe behavior during Doze and representative manufacturer battery restrictions. Stop the service through Android, then force-stop and reopen Nodal. Verify that reopening rechecks authorization. Record repeatable behavior and coverage gaps per device.

## Optional attachment image optimization

Run the directly affected JVM classes `AttachmentImagePolicyTest`, `AttachmentProtocolTest`, and `MessageDeletionTest`. The focused Android classes `AttachmentImagesTest` and `AttachmentTransferTest` use generated fixtures, Android JPEG and WebP codecs, real Room and fake attachment transports. Checks cover EXIF orientation, transparency, scale limits, corrupt and mismatched bytes, cancellation cleanup, original bytes, actual transport thresholds, consent, digest verification, deletion and retry.

The targeted JVM run passed **10 tests, 0 failed, 0 skipped**. The two focused Android classes passed **12 tests** on the API 37 emulator. The attachment tests exercised real Room, real encoded files and fake transports. Incremental debug and instrumentation APK assembly passed. Lint passed with **0 errors and 12 warnings**.

| Generated image | Original bytes | Optimized bytes |
| --- | ---: | ---: |
| JPEG with EXIF orientation | 389,672 | 52,531 |
| JPEG used for the BLE threshold check | 152,763 | 16,763 |
| Opaque WebP | 4,352 | 4,060 |
| Transparent PNG to lossless WebP | 206 | 530 |

The emulator exercised attachment routing decisions without real radios. The smaller JPEG was BLE-eligible after encoding. The larger optimized JPEG remained above the BLE threshold, and the transparent fixture grew while preserving alpha.

Physical acceptance remains pending. On two compatible phones, pick a photo, cancel one preview, and send both an unmodified original and an optimized copy. Verify BLE eligibility when the selected file fits and verify that a larger selected file only starts Wi-Fi Direct after consent. Confirm the correct received preview and exported file, then delete or retry an attachment. Compare sizes on representative photos and transparent images.

## Combined physical acceptance for Phase 11, Phase 12 and image optimization

The A059P and Samsung SM-M115F ran the current working tree under the isolated `com.nodal.app.imageacceptance` application ID. Both original installs used a different signing certificate from the available debug key. The original applications, chats, identities and signing keys were left intact. The isolated pair established BLE through explicit approval. All inputs were generated fixtures. The focused emulator and JVM results above were reused.

| Physical scenario | Observed transport | Receiver bytes | SHA-256 verified | Result |
| --- | --- | ---: | --- | --- |
| Original text document, A059P → Samsung | BLE | 416 | Yes | PASS |
| Original text document, Samsung → A059P | BLE | 416 | Yes | PASS |
| Oriented JPEG, including receiver minimized during transfer | BLE | 21,034 | Yes | PASS |
| Send Original JPEG | BLE | 690 | Yes | PASS |
| Transparent PNG optimized to WebP | BLE | 530 | Yes | PASS |
| Cancel before Send | Local preview | 0 | N/A | PASS |
| Recipient rejection of animated GIF | BLE offer only | 0 | N/A | PASS |
| Optimized large JPEG | BLE offer, Wi-Fi Direct setup attempted | 0 | No received file | FAIL |

For each completed transfer, the isolated receiver held one Room attachment row and a complete private file. The sender held one matching `DELIVERED` row. The receiver file matched the sender's exact staged bytes, advertised hash and recorded length. The two documents and original JPEG also matched the generated sources. The documents reached durable delivery in approximately 7.1 and 5.0 seconds from the start of the acceptance action. The 690-byte JPEG decoded at 70 × 40. The optimized 196,484-byte JPEG shrank to 21,034 bytes, an 89.3% reduction, and decoded upright at 480 × 640. The Samsung was minimized at 8,330 bytes of recorded progress and reached verified delivery 32.6 seconds after the test started waiting in that minimized state.

The transparent fixture grew from 175 to 530 bytes. The preview reported the growth and still offered Send Original. The received 80 × 40 WebP decoded with alpha values spanning 0 through 128. Canceling a separate alpha preview left the remote offer absent and the private preview directory empty. The animated GIF offered Send Original only. Rejecting it left receiver progress at zero and produced no receiver blob.

The large JPEG shrank from 499,830 to 52,579 bytes, an 89.5% reduction that still required Wi-Fi Direct. Both rows recorded acceptance. They entered retry after about 29 seconds while the BLE chat remained connected. Neither handset reported a P2P group, and the authenticated replacement, TCP startup and TLS stages were not observed. There was no receiver file and no oversized BLE fallback. This isolates the failure to pre-group Wi-Fi Direct setup. The evidence did not establish whether peer discovery or Android negotiation was the underlying cause. Large-file group release after the idle timeout remains unverified because no group formed.

Both isolated connected-device services reported foreground ownership. With the Samsung minimized from the conversations screen, one text arrived durably and its notification opened the correct chat. A second text arrived while the Samsung was dozing with keyguard showing. After one A059P Bluetooth interruption, a queued message resumed on the trusted BLE connection and appeared exactly once on each handset. The sender recorded `DELIVERED` and the receiver recorded `RECEIVED` for each marker. Ordinary background text produced no observed Wi-Fi Direct group. These checks cover short foreground-service operation and do not establish long-idle reliability.

After the checks, both phones matched their original Bluetooth, Wi-Fi, mobile data, airplane mode and USB keep-awake settings. Both isolated services stopped and their opt-in returned to off. The original applications and their data remained intact.

**Physical acceptance partial.** Receiver-side BLE files, original and optimized image integrity, consent/rejection and the focused Phase 12 checks passed. Large-file Wi-Fi Direct delivery and idle release of a formed group are still pending.

## 128 KiB BLE attachment threshold

The targeted JVM run passed 9 tests with 0 failed and 0 skipped. Explicit cases covered 32,768, 52,579 and 131,072 bytes over BLE, 131,073 bytes over Wi-Fi Direct, and rejection above 25 MiB. All 8 attachment integration tests passed on the API 37 emulator. They covered actual encoded-size routing, consent, digest verification, and same-ID retry and deduplication after an interrupted delivery acknowledgement. The incremental app, instrumentation and isolated APK builds passed. Lint passed with 0 errors and 12 warnings.

Physical BLE retry passed from A059P to Samsung SM-M115F after updating both isolated installs. The existing 52,579-byte JPEG retained its transfer ID and hash. The receiver stored all 52,579 bytes and decoded an upright 768 × 1024 JPEG. Both phones recorded one attachment row in DELIVERED, and the receiver SHA-256 matched the sender's staged file and metadata (`403906d7d7de0af274577c4346241d2a58893cf75ba9e471eb754109c67295de`). Durable delivery was observed 269.9 seconds after starting the acceptance action. Both chats showed Bluetooth LE, and neither phone had a Wi-Fi Direct group. The temporary USB keep-awake settings were restored. Physical throughput at the full 128 KiB limit was not measured.

## BLE MTU throughput comparison

The focused fragmentation, GATT facade, notification queue, TLS link and attachment-policy JVM suites passed 28 tests with 0 failures or skips. Incremental standard and isolated APK builds passed. Lint reported 0 errors and 12 warnings.

The comparison reused the synthetic 52,579-byte JPEG. The earlier build took 269.9 seconds through the sender's durable acknowledgement at approximately 195 B/s. It did not capture a negotiated MTU or stage timings. The updated phones reported MTUs of 247 and 517 on separate connections. The measured transfer used MTU 517 with a 244-byte application cap. On the Samsung, the offer was visible 7.393 seconds before acceptance, the first 490-byte chunk was stored 0.696 seconds after acceptance, and durable receiver storage completed after 34.643 seconds. Receiver verification and the Room commit accounted for 56 ms. The Samsung held one complete file that decoded upright at 768 × 1024 and matched the expected SHA-256. Its first 64 notification completions accounted for 7,060 value bytes and 365.758 ms of cumulative callback wait. The earlier build's fixed 20-byte fragment cap required far more serialized operations.

The sender dropped off USB ADB during the comparison. Final sender acknowledgement, sender write timing and retransmission counts could not be retrieved. The receiver-side time corresponds to approximately 1,518 file bytes/s from consent to durable storage. This is a receiver-side result and the earlier timing included the sender acknowledgement. The Samsung keep-awake setting was restored. The A059P setting could not be rechecked or restored while it was absent from ADB.

## Wi-Fi Direct stabilization retest

The prior two-phone large-file attempt ended before group formation with zero receiver bytes and a retryable attachment. Android ERROR (0), one-sided discovery, and groups that failed to reach TCP were reported across earlier attempts. The missing PTR dependency was demonstrated in source. The evidence does not attribute every historical failure to that defect.

The targeted JVM selection covers DNS-SD hint qualification, early group admission under the matching ticket, stale and unrelated group rejection, TCP introduction and framing, facade ownership and cleanup, authenticated approval and attachment integrity. Only the Samsung was visible in ADB during the latest retest. The A059P was absent after the cable was reconnected. A new two-phone transfer, receiver hash, Room commit, sender acknowledgement and idle cleanup of a formed group remain unverified. Broader Android device compatibility, observed DNS-SD reliability and group-to-TCP timing remain future physical checks.

Final incremental validation passed: 36 targeted JVM tests, 0 failed and 0 skipped. Standard and isolated debug APK assembly passed. Lint reported 0 errors and 12 warnings.

### Physical retest with two Samsung phones

The SM-M115F and SM-A217F used the latest isolated APK. The 140,000-byte fixture initially entered retry before discovery because receiving Wi-Fi was off. With Wi-Fi temporarily enabled, both devices discovered the peer, formed a group, started TCP and authenticated the replacement. The receiver stored the first 490-byte chunk. A duplicate acceptance step in the test harness timed out and restored Wi-Fi while the transfer was still running.

With that harness step corrected, the next same-ID attempt discovered the peer and reached Android connection acceptance. The SM-A217F opened its owner-side TCP listener, but Android still reported zero group members at reservation. The SM-M115F did not log a usable group route or TCP startup. The receiver listener timed out and no attachment data arrived on that attempt. Both sides retained exactly one retryable record. The receiver had no completed file and the sender had no durable acknowledgement, so this retest did not pass. Both phones' original Wi-Fi and USB keep-awake settings were restored.

### Stabilization closure

The first two-Samsung attempt reached authenticated TLS and stored 490 bytes before test cleanup turned Wi-Fi off. The second reached the receiver TCP listener and timed out without a usable sender route. Full large-file delivery remains unverified. A physical pass requires the receiver to store the whole file, verify SHA-256, commit the attachment, and return the authenticated acknowledgement to the sender. No additional physical attempts or builds were run for this documentation-only closure. The 36 targeted JVM tests and successful build and lint results above remain the recorded validation.

## Phase 1–12 stabilization audit

Baseline was main at `4c99af1` with the existing uncommitted image, 128 KiB, MTU and Wi-Fi Direct work preserved. Gradle 9.6.0 ran on Temurin Java 21 with Android minSdk 31 and compile/target SDK 37.

- Consolidated JVM reports recorded 159 tests across 35 suites, with 157 passed, 0 failed and 2 skipped. The skips were the existing Windows DataStore concurrent-write and reopen-and-write diagnostics. The matching Android DataStore cases passed on the SM-A217F.
- Incremental app and instrumentation APK assembly passed. Final lint reported 0 errors and 12 warnings. The warnings remain dependency update advisories, the existing trust-manager and disk-space advisories, missing app icon, and one existing Kotlin Android extension advisory.
- The SM-A217F ran 34 focused Android tests covering real Room migrations, queued delivery, deletion, backup and restore, Android Keystore, attachment codec and transfer, identity and permission-history persistence. The first pass returned 33 passes and one failure. The failing Keystore assertion compared session-negotiated capabilities with certificate-only metadata. The corrected assertion checks persisted identity and negotiated capabilities separately. Its isolated rerun passed, giving passing evidence for all 34 cases.
- The upgraded isolated Samsung pair showed the authenticated TLS label in both chats and reconnected without a fresh approval. Two synthetic text messages traveled in opposite directions. In each case one sender row reached Delivered and one receiver row contained the matching text. No new first-time approval or live Wi-Fi Direct session was required for that check.
- Earlier physical evidence for onboarding and discovery, trust revocation and reapproval, renames, document-picker backup, deletion, short background and screen-off communication, notification routing, and file integrity was reviewed and retained in the phase sections above. Physical emoji in both directions on the current build, activity recreation during active communication, multi-peer radio scheduling, and long-idle/background permission transitions remain open checks. The attempted fresh live deletion replay did not reach the deletion actions. The earlier physical acceptance and the current persistence regressions are the available deletion evidence.
- Complete large-file Wi-Fi Direct transfer was excluded from the audit. It remains best effort with unresolved route readiness across devices.

- Fresh post-MTU physical attachment check passed. The SM-M115F encoded the generated JPEG to 52,659 bytes. The SM-A217F stored one complete matching file, decoded it upright at 768 × 1024, and recorded one delivered row. The sender recorded one matching delivered row and a durable acknowledgement over BLE. SHA-256 was `399d428aafbf83c4b966e1f29e75e0d27830b1f9920de4ce1fb6491c0ad826d8`. The test observed 56.7 seconds from the acceptance action, with 51.676 seconds in the sender's transfer loop. Device radio settings and USB keep-awake matched the prior baseline, and both isolated background services were stopped afterward.

## Phase 13 secure relay validation

### Three-device physical acceptance checklist

1. Install Phase 13 on A, B and C. Verify their pinned contacts and provision A and C directly before separating them. Confirm direct delivery with an authenticated durable acknowledgement while A and C are in range.
2. Keep each app visible and leave B in BLE reach of both endpoints. Put A and C out of direct BLE range of each other. Verify B has a recent eligible endpoint for C and that Nodal keeps a single approved link on B as it switches from A to C and back.
3. Send synthetic text from A. Verify one durable C row with the original ID, no copy of the text on B, and Delivered on A only after C's receipt comes back.
4. Break B's return link during a second attempt. Verify A retains the original queue entry and that a bounded retry produces one C row and an authenticated receipt. Check that Bluetooth loss or revoked trust releases the relay resources without delivering unauthorized data.
5. Verify a relayed Delete for Everyone request after a delivered text, preserving the existing eligibility window and tombstone rules. Verify ordinary direct messaging after relay cleanup.

Physical status remains pending until a real A → B → C delivery and its return acknowledgement are observed. Emulator tests replace transport links with logical fixtures and exercise the production crypto and storage paths.

### Non-physical results

- 38 targeted JVM tests passed with zero failures or skips across relay crypto and framing, TLS negotiation, connection coordination, Phase 10 authorization, and backup snapshots. The relay checks cover maximum-size text, wrong recipient and signing keys, ciphertext and header tampering, forged and replayed receipts, route loops, expiry, and stale fragments.
- Seven focused API 35 emulator cases have passing evidence. They covered Android Keystore signing and wrapped HPKE key recreation, lost receipt and same-ID recovery, duplicate suppression, a relayed deletion and final receipt, unavailable routes, revoked trust and local cancellation, direct delivery, and backup restore. The first run exposed a fixture missing the prior conversation required by the production queue. After fixing the fixture, all four affected cases passed. Those four cases also passed against the final abandoned-fragment cleanup. The three-node cases use real Room and production encryption and coordination with simulated BLE links.
- Incremental debug and instrumentation APK builds passed. Lint reported 0 errors and 12 warnings. No Room migration was required.
