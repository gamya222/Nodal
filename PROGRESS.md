# Progress

## Current phase

Phase 13 — Secure multi-hop messaging. Three-device physical acceptance is pending.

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

## Phase 8

- Nodal opens to conversations. Add Contact opens BLE discovery and a newly approved connection opens its chat. Profile, connectivity settings, and contact details are accessible from the conversation experience.
- A single foreground owner uses bounded BLE discovery and retry scheduling for saved contacts. Contact selection and message queues still use full authenticated UUIDs. Wi-Fi Direct remains an explicit choice.
- Negotiated encrypted profile updates refresh saved names and open chats. Contact removal closes the delivery gate, revokes trust, and sends a notice over an active compatible link when possible. Chat history and queued messages remain local.
- Room migration 1→2 adds conversation read markers. Existing conversation rows, message IDs, delivery states, identity and trust formats are preserved.
- All 53 targeted JVM tests passed. Incremental debug and Android test APK assembly passed, and lint reported 0 errors and 10 warnings. The host SQLite migration check and A059P Android Room migration test passed.
- Both isolated installations migrated in place with identity and existing history preserved. Physical checks passed for trusted BLE reconnection after restart and Bluetooth loss, live and offline rename, connected and offline removal, fresh approval, and queued delivery. Explicit Wi-Fi Direct passed from idle. The active BLE-to-Wi-Fi Direct switch failed on the observed attempt. See [device results](docs/TESTING.md#phase-8-observed-device-results).
- Stabilization added authenticated readiness on both sides before an explicit active BLE-to-Wi-Fi Direct switch. The receiver can release BLE before Android reports the disconnect. A fresh pinned TLS session and a matching switch ID gate delivery. All 38 targeted JVM tests passed, debug assembly passed, and lint reported 0 errors and 10 warnings. The single physical retest reached Android group formation, but the Oppo did not reserve the replacement and TCP timed out. Both phones recovered over BLE. See [stabilization results](docs/TESTING.md#phase-8-active-ble-to-wi-fi-direct-stabilization).
- The reservation correction lets the prepared receiver open a provisional socket when Android reports a group before its member list or DNS-SD result. The matching authenticated replacement grants group ownership. All 42 targeted JVM tests passed, debug and isolated APK builds passed, and lint reported 0 errors and 10 warnings. In one physical retest, the Oppo reserved the replacement with zero listed members, both phones switched to authenticated Wi-Fi Direct, a message delivered once, and disconnect released the group. See [reservation results](docs/TESTING.md#phase-8-replacement-reservation-correction).

## Phase 9

- Settings and onboarding use Android’s document picker for offline .nodalbackup export and restore.
- The snapshot preserves profile revision, peer records and revocations, conversation and message IDs, read markers, and delivery state.
- A Room rollback journal protects the previous profile and trust records while replacement history is committed. Communication waits for startup recovery.
- Restoring preserves the logical UUID and generates a new Android Keystore installation key. Restored contacts require fresh approval. Existing remote pins still reject changed keys.
- Optional automatic backups use a persisted Android job, a user-selected folder, and a Keystore-wrapped backup key. Physical acceptance passed on the Oppo CPH2363 and Samsung SM-M115F. The Samsung passed all five focused Android tests. The restored peer required fresh approval and the queued message arrived once. See the [physical acceptance results](docs/TESTING.md#phase-9-physical-acceptance).

## Phase 10

- Chat supports Delete for Me and sender-only Delete for Everyone. Local deletion hides the message and stops unsent copies from leaving the device. Remote deletion stores a placeholder and reports whether the recipient confirmed it.
- Room 3→4 preserves history and queues while adding body-free deletion records. Authenticated deletion resumes on the matching trusted peer and uses the existing BLE and explicitly selected Wi-Fi Direct links.
- Backup payload schema 2 includes deletion state and still reads Phase 9 backups. Restoring the same local identity preserves deletions it already knows about.
- Physical acceptance passed on the Oppo CPH2363 and Samsung SM-M115F, including offline BLE synchronization, queued cancellation, isolated backup restore, and authenticated deletion over explicitly selected Wi-Fi Direct. See [Phase 10 physical acceptance](docs/TESTING.md#phase-10-physical-acceptance).

## Phase 11

- Chat offers files picked through Android's photo and document pickers. Preview stays local, recipients explicitly accept or reject, and verified files can be exported with Android's Save picker.
- Files through 32 KiB can use BLE. Larger files through 25 MiB use an existing authenticated Wi-Fi Direct session or the consent-driven handoff. Attachment sessions opened over Wi-Fi Direct return to BLE after the 60-second idle lease.
- Bounded TLS attachment frames carry a stable transfer and message ID. The receiver checks offsets, byte count and SHA-256, publishes the app-private file, and commits Room state before acknowledging delivery. Interrupted files restart from zero.
- Room 4→5 adds attachment records alongside existing message IDs and deletion markers. Backup payload schema 3 preserves metadata and delivery state without file contents. The backup and restore screens explain this limit.
- The targeted JVM run passed all 50 tests. The host SQLite 4→5 migration check, incremental debug and instrumentation APK builds, and lint passed. Lint reported 0 errors and 12 warnings. Device execution is pending. See [attachment test results](docs/TESTING.md#phase-11-attachments).

## Phase 12

- Connectivity settings include an opt-in background communication service. It starts from visible Nodal UI and shares one BLE connection and delivery runtime with the UI. Users can stop it from its ongoing notification or settings.
- Filtered, low-power discovery uses 30-second windows with cooldown and backoff. Background sessions require pinned mutual TLS, and queued text remains bound to its recorded peer key. Unknown contacts need foreground approval.
- Newly stored authenticated text can post a generic notification. Optional previews default off, a tap opens the matching conversation, and duplicate packets and resumed chats do not produce extra notifications.
- Background operation is best effort. Reopen Nodal after process death or force-stop. Wi-Fi Direct remains foreground-only. Room and backup payload versions are unchanged.
- All 55 targeted JVM tests passed, along with incremental debug assembly, test APK assembly and lint. Android instrumentation execution and physical acceptance are pending. See [Phase 12 validation](docs/TESTING.md#phase-12-background-communication).

## Optional attachment image optimization

- Users can send a supported image unchanged or explicitly optimize it and review both byte counts. Android encodes JPEG and WebP locally and previews the verified encoded file on receipt. Animated images keep their original format.
- The existing 32 KiB BLE threshold and 25 MiB maximum apply to the file selected for sending. TLS, recipient consent, SHA-256, durable acknowledgements, deletion, retry and backup metadata use the existing attachment pipeline.
- Ten targeted JVM tests and 12 API 37 emulator tests passed. Incremental APK builds and lint passed. Two-device acceptance is pending. See [measurements and validation](docs/TESTING.md#optional-attachment-image-optimization).

## Combined physical acceptance

- The A059P and Samsung SM-M115F used isolated installations. Normal BLE attachments passed in both directions with verified receiver files, matching SHA-256 and one matching Room row per phone.
- The optimized JPEG crossed below the BLE threshold and completed with the receiver minimized. The receiver decoded the expected orientation. Original and transparent image checks, preview cancellation and recipient rejection passed.
- The foreground services delivered text while minimized and while the receiver was dozing at the lock screen. The notification opened the correct chat, and one queued message after a Bluetooth interruption arrived exactly once.
- The large Wi-Fi Direct test remained retryable with zero received bytes. Setup stopped before group formation, TCP or TLS. Physical acceptance is partial. See the [two-phone results](docs/TESTING.md#combined-physical-acceptance-for-phase-11-phase-12-and-image-optimization).

## BLE attachment threshold

- BLE eligibility now extends through 128 KiB of final encoded data. Larger attachments through 25 MiB still use Wi-Fi Direct. Existing BLE chunk pacing, text delivery, recipient consent and integrity checks remain in place.
- Nine targeted JVM tests and eight emulator integration tests passed. Incremental builds and lint passed. See [threshold validation](docs/TESTING.md#128-kib-ble-attachment-threshold).
- The previously retryable 52,579-byte JPEG passed two-phone BLE delivery in about 4 minutes 30 seconds, with the original transfer ID, matching SHA-256, receiver decoding and a durable acknowledgement.

## BLE throughput

- GATT fragmentation uses the confirmed MTU up to a 244-byte value while preserving callback pacing and attachment acknowledgement. The 52,579-byte comparison file reached verified receiver storage in 34.643 seconds after acceptance. Sender acknowledgement verification is pending because USB ADB lost the A059P.
- All 28 targeted JVM tests passed. Incremental builds and lint passed. See [comparison and limitations](docs/TESTING.md#ble-mtu-throughput-comparison).

## Wi-Fi Direct stabilization

- Qualified Nodal TXT responses can publish a peer even when Android omits the PTR callback. The receiving side can arm an authenticated handoff once its advertisement is registered. Temporary discovery failures get bounded retries, and the attachment chat shows the Wi-Fi Direct setup stage.
- Two-phone delivery verification remains pending. The Samsung was authorized in ADB and the A059P was absent. See [stabilization validation](docs/TESTING.md#wi-fi-direct-stabilization-retest).

- Wi-Fi Direct stabilization closed as best effort. Sender route and callback ownership review found no demonstrated defect requiring another code change. Full large-file physical delivery and the sender's durable acknowledgement remain unverified. Broader device reliability is future scope.

## Phase 1–12 stabilization audit

- The consolidated JVM run passed 157 tests with two documented Windows skips. Standard and isolated APK builds passed. Final lint reported 0 errors and 12 warnings. All 34 selected Android instrumentation cases have passing evidence after correcting and rerunning a Keystore test assertion.
- The current Samsung pair reconnected securely and delivered text in both directions with matching durable records. The chat now shows the coordinator's authenticated TLS status. Open physical checks remain listed in [the audit results](docs/TESTING.md#phase-112-stabilization-audit).

## Phase 13 secure multi-hop messaging

- Text and eligible deletion requests can use one foreground BLE relay with HPKE confidentiality and pinned identity signatures. The final recipient signs its receipt after Room commits.
- Direct provisioned contact keys bind encryption to the intended installation. The relay uses sequential authenticated BLE connections and keeps ciphertext only in bounded memory. Direct delivery stays preferred.
- Three-device physical acceptance is pending. See [Phase 13 validation](docs/TESTING.md#phase-13-secure-relay-validation).
