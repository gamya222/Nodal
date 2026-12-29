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


## Phase 2 BLE discovery protocol

Nodal uses service UUID `97e22b87-1f8d-4cb2-bdf8-810ceba17743`. The advertiser uses non-connectable, scannable legacy advertising with balanced settings. Each structure below includes the BLE AD length and type bytes.

| Packet | AD structure bytes in wire order | Size |
|---|---|---|
| Primary advertisement | `11 07` followed by the service UUID in BLE byte order | 18 bytes |
| Scan response | `1A 21` followed by the same UUID in BLE byte order, version `01` and an eight-byte big-endian temporary discovery token | 27 bytes |

The UUID bytes in both structures are `43 77 A1 EB 0C 81 F8 BD B2 4C 8D 1F 87 2B E2 97`. Android constructs the AD structures. The primary packet also has room for a three-byte flags structure if the platform adds one. Both packets fit the 31-byte legacy limits. The app requests neither the adapter name nor a TX power AD field.

The scanner filters by service UUID. It skips missing service data and accepts only a nine-byte version-1 payload. The process keeps the 64-bit random token in memory and reuses it when discovery restarts less than 30 seconds after the previous session ends. A restart at or after that monotonic inactivity threshold generates a new token. The token can survive destination ViewModel recreation within the process. Each run has its own internal object identity for callback isolation. NOD-009 fixed duplicate rows created when a restart changed the advertised token while the receiving device still held the preceding observation. Two-device acceptance confirmed that rapid restarts keep one row and that observations still expire after 15 seconds. The token identifies observations for deduplication and self-filtering, with no continuity guarantee across process death. The payload contains no username, persistent UUID, device name, or address, and offers no authentication or contact approval.

The destination ViewModel owns a single coordinator with independent scan and advertising states. The Android adapter owns native callback registration and reports platform failures. Scanner registration and stop commands are serialized off the UI thread because Android can wait for registration. The coordinator uses a monotonic clock, expires unrefreshed observations after 15 seconds and clears peers on stop. Pause ends the session, including navigation, foreground loss and configuration change. Returning requires an explicit start. Android 12+ Bluetooth permissions gate the feature. The scan permission declares `neverForLocation` because Nodal uses these advertisements solely for discovery and reports RSSI without estimating distance or location. Android can filter some beacon types under this declaration. The Nodal payload passed discovery on the two acceptance devices. Device and OEM differences remain possible.

Connections, approval, handshakes, messaging, routing and background discovery are outside the Phase 2 protocol.

## Phase 3 connection control

The GATT control service is `98c68f86-8e6e-4f9b-9a37-8d4fe1c2a001`; client write and server notification characteristics end in `a002` and `a003`. The service has no readable identity characteristic. Control frames are version 1 with type, UUID session identifier, 64-bit request identifier, unsigned payload length and a maximum 512-byte payload. Frames are fragmented into bounded ATT payloads and reassembled before decoding.

One foreground logical peer is supported. GATT connection, control-channel readiness, pending approval, identity exchange and approved state are distinct. A request is never approval. The requester sends its display name with the explicit request; persistent UUID and username exchange only after acceptance. Exchanged claims are not cryptographic proof and are not persisted as trusted contacts.

The server registers before connectable advertising. A single notification queue sends one fragment only after the previous callback succeeds. Discovery may end independently of a pending/approved connection; foreground loss, Bluetooth disablement, permission loss, failure or disconnect ends the connection. A bare GATT link does not claim the logical connection. An incoming request claims it only while idle. When both peers initiate, the recipient of a competing request replies with a rejection for that request before releasing the local link.

Terminal actions publish the UI decision when made or received and keep the transport available for the last write or notification callback. Per-peer cleanup leaves the shared discovery GATT service running. Android link-loss detection remains separate from deliberate control frames.

After notification timeout, cancellation, or asynchronous failure, the server invalidates that peer's notification transport until its GATT disconnect callback. Android notification callbacks carry device identity but no operation token, so this conservative rule prevents a delayed callback from advancing a replacement same-peer operation.

### Phase 3 stabilization corrections

| Issue | Decision |
|---|---|
| NOD-010 | Reserve the outgoing connection before GATT setup. A bare server callback cannot claim the logical session. Retain the notification subscriber and queue approval and identity fragments in order. |
| NOD-011 | Publish the local rejection immediately and retain the link until the terminal notification completes or fails. Apply the received rejection as soon as the matching control frame arrives. |
| NOD-012 | Guard actions by phase, session, and request. Ignore stale callbacks and overlapping UI actions. Reply to a competing outgoing request before releasing the link. |
| NOD-013 | Release only the connected peer. Preserve the active scanner, advertiser, and shared GATT service so discovery and reconnection can continue within the original session. |
| NOD-014 | Send explicit cancellation and disconnect frames. Update the remote state when the corresponding frame arrives, while keeping unexpected Bluetooth link loss separate. |

## Phase 4 direct offline messaging

Room 2.8.5 uses the existing KSP toolchain. The app-private `nodal-messages.db` database contains conversations keyed by owner and peer UUID, and messages indexed by conversation and local insertion sequence. A unique sender UUID and message ID index makes receipt idempotent. Matching duplicates receive a new acknowledgement without changing history. Conflicting duplicates receive no acknowledgement. Database files are excluded from backup and device transfer. The initial Room schema is checked in and destructive migrations are disabled.

The Phase 3 COMPLETE payload advertises support for messaging v1 with a single byte `01`. Empty or unknown capability payloads leave connection approval available without messaging. Control types 8 and 9 carry text and delivery acknowledgements. Their payload starts with a version byte `01` and unprotected-mode byte `00`, then three 16-byte UUIDs in message, sender, recipient order, an eight-byte creation timestamp, and a two-byte body length. Integers are big-endian. Text uses strict UTF-8 and the 512-byte existing frame payload allows 452 text bytes after the 60-byte envelope header. An acknowledgement swaps sender and recipient, retains the message ID, and has an empty body. An envelope is confined to the approved session and checked against its endpoint UUIDs.

The foreground Nearby Devices owner keeps its connection and delivery worker while the chat screen is shown. Room records QUEUED, SENDING, SENT, DELIVERED and RETRY_REQUIRED. Transport completion yields SENT. Only an acknowledgement matching a previously attempted outgoing message yields DELIVERED, after the receiver commits the message. A single text is in flight per approval. The worker allows three attempts with an eight-second acknowledgement deadline and 0.5/1-second backoff. A missing transport completion ends the link and leaves the message recoverable. Interrupted sends return to the queue on disconnect or database reopen. A new approved session for the same peer or a manual retry makes exhausted messages eligible again.

The development payload and database are unencrypted. Approval and UUID exchange provide application-level consistency only. Delivery means receiver persistence. Read receipts, background work, and intermediate forwarding are outside Phase 4.

## Phase 5 Wi-Fi Direct and TCP

Phase 5 passed developer physical acceptance. [Testing notes](TESTING.md#phase-5-wi-fi-direct-and-tcp) record the confirmation and retain the regression procedure.

Both phones start Wi-Fi Direct discovery in Nearby Devices. The platform adapter advertises and filters the `Nodal-v1` DNS-SD instance under `_nodal._tcp`. P2P addresses are transient adapter data. The UI receives temporary peer numbers. A preexisting group prevents startup. A new group is used only if it has a single peer matching the outgoing selection or a recent Nodal advertisement.

Android chooses the group owner, which listens on the group interface's IPv4 address at TCP port 47280. The client binds to its P2P interface address and connects to the owner address supplied by Android. Owner and client each send a six-byte introduction containing ASCII `NODL`, version `01` and a requester flag of `00` or `01`. Competing requests and incompatible introductions close the link. Each subsequent record is a four-byte big-endian length followed by one existing control frame of 28–540 bytes. Lengths outside those bounds, truncated records and socket failures end the session. TCP uses a bounded writer queue and the existing application-level approval and delivery protocol.

The same foreground owner handles BLE, Wi-Fi Direct and chat. Discovery expiry stops scanning and clears service discovery and advertisements for an idle run. A reserved or approved link owns its own lifetime. Leaving the foreground closes sockets and requests removal only of the matching group. A matching incoming group is recorded before logical reservation so cleanup can remove it if the coordinator is busy. If the platform builder rejects address-only configuration, the adapter uses Android's legacy peer negotiation with push-button setup. Android's group invitation may appear before Nodal approval. Nodal still requires explicit acceptance and identity exchange before messaging. The single-peer restriction remains in place.

Wi-Fi Direct uses `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE` and `INTERNET` for local sockets. The feature requests location on API 31–32, Nearby Wi-Fi Devices on API 33+ and Local Network access on API 37+. Android may require Location to be enabled for discovery. [Wi-Fi Direct guide](https://developer.android.com/develop/connectivity/wifi/wifi-direct) and [local network permissions](https://developer.android.com/privacy-and-security/local-network-permission).

The DNS-SD marker, TCP introduction and exchanged UUIDs are compatibility and session checks. Messages are unencrypted and peer identity is unauthenticated.

## Phase 6 adaptive transport

Automatic mode ranks live discovery endpoints previously associated with the selected peer UUID in the current foreground owner. The discovery handle is a routing hint. Every replacement runs normal connection approval and identity exchange, and the coordinator rejects a different UUID before the replacement reaches messaging readiness. Unknown endpoints require the user to select one. Selecting a row explicitly also allows manual switching. Wi-Fi endpoint handles belong to the current discovery run. The foreground owner shares a temporary random discovery hint across the BLE advertisement and Wi-Fi Direct DNS-SD TXT record. It can nominate an alternate only after association with an approved UUID. Duplicate or conflicting hints are ineligible. No endpoint history is persisted. The hint is visible to nearby scanners during discovery and is released when leaving the foreground owner.

BLE is the default for discovery, approval, control, ordinary text and delivery acknowledgements. A working link is retained. Automatic recovery considers BLE only, even after BLE loss. Wi-Fi Direct remains available through explicit discovery and selection. Future high-throughput attachment routing is outside this phase. The compatibility and validation policy in AGENTS.md applies to all later phases.

Handover is break-before-make. Explicit switching waits for the previous logical session to finish releasing its link. The coordinator releases the old transport before publishing the terminal state, and teardown callbacks are accepted only for the current link. Automatic recovery has one 45-second window to observe Bluetooth availability and choose a valid BLE endpoint. Normal BLE discovery remains 30 seconds. The previous requester initiates automatic recovery while the recipient advertises and waits for approval, avoiding competing requests. When no known alternate qualifies, the app asks the user to choose an endpoint and displays the queued status in chat. There is one connection coordinator and one delivery worker. Room recovers interrupted messages by their original IDs and only drains the queue after a matching approved session. Existing deduplication and acknowledgement persistence semantics remain in force.

Both transports use development-mode unprotected messages. Protected requirements exclude these endpoints. Discovery and UUID exchange provide no cryptographic identity guarantee.

## Phase 7 identity and trust

Phase 7 supersedes the Phase 6 unprotected wire path. Each installation retains the existing DataStore UUID and uses a P-256 signing key generated in Android Keystore under an alias scoped to that UUID. The self-signed X.509 certificate binds its public key to the full UUID. The profile and conversation list display the first 12 hex digits as a label, and the conversation list shows full UUIDs when those labels collide. Storage, approval and delivery use the full UUID. Usernames remain editable display names. Discovery continues to advertise temporary hints.

The platform JSSE provider runs mutual TLS 1.3 with a fresh context per link and client certificates required. TLS supplies peer proof of possession, forward-secret sessions, integrity and replay protection. The app pins the SHA-256 fingerprint of the peer certificate's public key. TLS records use bounded type-10 chunks over existing BLE fragmentation or TCP framing. Approval, identity, messages and acknowledgements are carried inside TLS. The app verifies the certificate UUID against the selected identity and the encrypted identity frame. Old peers and failed TLS sessions cannot use the production plaintext path.

The requester consents when explicitly selecting a peer. An unknown or revoked peer requires an incoming Accept action. Once TLS and identity exchange succeed, each side saves its own binding and sends an encrypted trust confirmation before ordinary delivery can start. A previously pinned peer can skip another approval by proving possession on a fresh session. A trusted UUID with a different key is rejected. Automatic outbound BLE recovery requires an existing matching pin. Explicit selection can initiate fresh approval. A first contact can still be impersonated by an active intermediary because there is no independent verification step. Approval is local to each device, so interruption during confirmation can leave one side pinned and the other requiring approval.

The app-private trust DataStore holds one versioned binding per full peer UUID with the display name, status, timestamps and a revision for atomic approval/revocation checks. The peer UUID is also the existing Room conversation key. Revocation stops the local session, leaves chat history and queued messages in Room, and invalidates any pending approval based on an older trust record. A fresh explicit approval is required to repin a revoked identity.

Upgrades retain the existing UUID, Room schema and queues. Previous session approvals do not seed the new trust store. Android backup and device transfer exclude the trust store. Installation private keys are not exported. A future password-protected backup cannot restore authorization from a UUID alone. An offline recovery design will need an independently verifiable way to authorize a replacement key, or each contact will need to approve the replacement explicitly. Phase 7 defines no recovery protocol.

The custom trust-manager lint warning is retained. A self-signed certificate is accepted as provisional key material only. JSSE verifies possession during mutual TLS, and the app checks the pinned key or requires first-contact consent before delivery. An active handshake participant can see the certificate's public key and UUID. The username travels inside the resulting TLS channel and chat frames require app approval.

A received terminal frame cancels any pending trust write and closes the approval gate immediately. A write that already committed can still leave a local pin, but a late completion cannot publish an approved session or resume delivery after the terminal frame.

Phase 7 physical acceptance used a separate debug application ID on both phones because the original A059P package could not be updated with the available signing key. The isolated profiles had separate identities, trust and conversations. The original data was preserved. In-place migration of the A059P installation remains unverified. [Testing notes](TESTING.md#two-phone-phase-7-acceptance-using-isolated-installations) record the results.

## Phase 8 contacts and foreground scheduling

Contacts and conversations are keyed by full UUID after authentication. The trust DataStore remains authoritative for trust and current contact names. Room preserves historical conversations without treating them as trusted contacts. The conversation list shows full UUIDs when short labels collide. Discovery advertisements retain anonymous temporary tokens. A cached contact hint is identified as unverified until the next handshake.

One activity-scoped owner serves discovery, chats and connection state. With at least one trusted contact, automatic BLE discovery uses 30-second balanced-scan windows with a 20-second rest. Automatic windows can rotate a token aged at least two minutes once its previous lease ends. The lower unsigned discovery token initiates a probe. Probes are separated by at least 12 seconds, and a probed token has a 60-second cooldown. Every probe must authenticate a locally pinned key before requesting a trusted session. Unknown and revoked contacts require an explicit request. With multiple saved contacts, a BLE session can yield after a minute when another eligible endpoint is visible and the active conversation has no pending delivery. One peer owns the link at a time. Bluetooth availability and foreground state gate the radio work. Stopping the foreground owner releases the GATT server and invalidates callbacks from that instance. Wi-Fi Direct remains explicit.

The TLS ALPN identifier `nodal-contacts/1` negotiates the Phase 8 control frames. Trusted requests carry no display name. Profile updates use a version byte, a monotonically increasing session-local sequence, and bounded UTF-8. TLS and the existing session and request IDs scope ordering, and DataStore validates the current binding revision before writing a name. The latest local name is sent on approval and when the connected profile changes. Phase 7 peers use the existing explicit connection protocol without the new control frames.

Removing a contact disables messaging on that link before persisting local revocation. The app sends an authenticated removal notice over a compatible active session when possible. Its receiver revokes the matching current binding and closes its delivery gate. Unreachable peers may retain their local trust state. Automatic reconnection still requires both devices to accept the existing trust relationship. Revocation preserves history and pending messages. Explicit approval is required to restore delivery.

Room version 2 adds a per-conversation read watermark. The migration seeds it from stored history, so existing messages do not all become unread. The migration leaves conversation associations, message IDs, delivery states and queues intact. Identity and trust retain their existing schemas.

### Explicit BLE-to-Wi-Fi Direct switching

The initiating phone asks the current contact to prepare the replacement over the approved BLE session. The recipient requires an active Wi-Fi Direct discovery run and reserves the switch before replying. The initiator releases BLE after readiness and requests the selected Wi-Fi group. The recipient can then release a still-owned BLE link synchronously when reserving Wi-Fi Direct, even if Android has not delivered the BLE disconnect callback. The foreground scheduler and BLE admission both defer to the switch reservation.

The replacement must authenticate the same pinned UUID and key over fresh mutual TLS and match the one-time switch ID from the BLE session before it can open delivery. The `nodal-contacts/2` ALPN capability carries switch preparation, readiness and replacement frames. Version 1 remains available for contact features with older builds. Those builds require an idle, explicitly selected Wi-Fi Direct session. A refused or expired switch releases its reservation and allows eligible BLE recovery. Android group matching and cleanup remain scoped to Nodal's discovery run.

The incoming preparation authorizes one provisional socket route on the same Wi-Fi Direct discovery run. The receiver can reconsider an early Android group callback when readiness is sent. It can open a listener before Android supplies the group owner's member list, or use a single member that DNS-SD did not find. An ordinary incoming connection still needs a fresh discovery match. The provisional group cannot be removed by the receiver until the pinned TLS peer proves the matching switch ID and the replacement becomes approved. TCP starts once, after consistent group information and an IPv4 address are available. Any prior run or switch ticket loses authority when the current run ends.

## Phase 9 backup container groundwork

The version 1 container is a single AES-256-GCM record. The complete
48-byte header is authenticated as additional data. Integers use big-endian
byte order. The header contains the eight ASCII bytes NODALBKP, then one
byte each for the container version, payload schema, KDF identifier and
cipher identifier (all 1). Next are the four-byte PBKDF2 iteration count,
four-byte plaintext length, 16-byte salt and 12-byte nonce. The remaining
bytes are the ciphertext followed by the 16-byte authentication tag.
The codec accepts payload lengths from 1 byte to 16 MiB and rejects
trailing data. Schema 1 serializes length-prefixed records for the profile, trust, conversations, messages and read markers. The decoder bounds row counts and validates owner and peer relationships, identifiers, duplicate keys, and delivery states. The earlier container groundwork produced no application snapshots.

Version 1 derives a 256-bit key using the platform PBKDF2-HMAC-SHA256
implementation at a fixed 600,000 iterations. A secure random generator
supplies a new salt and nonce for each write. The reader rejects other
KDF parameters before deriving a key. Password configuration generates one random salt and derives the backup key once. Android Keystore wraps that key and salt with a separate AES-GCM key. Each file uses a fresh random 96-bit nonce. Earlier files still require the password used to configure their key. Password changes pause automation. Disabling automation cancels the Android job and removes retained unlocking material. The folder permission and schedule are device settings and are excluded from app backup and transfer.

Phase 8 stores a fingerprint of each peer installation key. Those pins
cannot authenticate a different installation key generated after restore:
they do not include a recovery authority. Fresh contact approval is
required for those peers. A future continuity protocol would need to
establish a recovery authority through the already authenticated session
before any replacement, and preserve changed-key rejection and revocation.
A restored UUID cannot authorize a key. Fully offline peers cannot
globally enforce a single restored installation or determine which copy
is newest.

### Snapshot and restore transaction

Export reads Room in one transaction while the identity and trust DataStore writers are held in a fixed order. This gives an overlapping consistency point without copying SQLite files or their WAL. Existing connectivity permissions, BLE state and destination settings stay local to the installation. Oversized exports fail explicitly.

Restore authenticates the full file and validates the snapshot before confirmation and before live writes. It stops the foreground communication owner and waits for its coroutines to exit. The new Keystore key is generated under a fresh installation alias. The old identity and pins are recorded in a dedicated Room rollback journal. Room 2→3 adds only that journal table.

Room replaces history and read markers in one transaction. While the transaction remains open, the app writes the replacement identity and trust records to DataStore. It clears the journal in the same transaction as the history replacement. If the transaction fails or the process dies before commit, SQLite keeps the old history and the startup gate restores the old DataStore values from the journal. If storage prevents rollback, the app keeps communication gated and offers retry. The current local contact journal is limited to 512 KiB so it fits Android’s cursor window. An over-limit restore fails before changing live records.

Pending SENDING and SENT messages return to QUEUED because their transport sessions no longer exist. Other states and original message IDs are preserved. Imported contacts are marked as needing fresh approval through the existing revoked-trust state. On peers holding the old key, the peer owner must remove that trust binding and explicitly approve the new connection. The old binding never authorizes the replacement key. Separate restores of the same file generate different installation keys and will conflict with an already pinned copy.

### Scheduled backups

JobScheduler runs one persisted, optional daily, three-day or weekly job. Android may delay execution for battery or storage conditions. The job uses a persisted document-tree grant, an installation-bound opt-in, and the locally wrapped derived key. A restore changes the installation binding and requires enabling the schedule again. The job serializes writes with manual backup operations, writes a partial document, and publishes the completed document after the output closes. It keeps the newest successful automatic backup in the current selected folder, removes prior scheduler-owned files after success, and reports provider access or cleanup failures. Previous folders and manually chosen files remain user managed. The backup provider must support persistent grants, document creation, rename and deletion for automated rotation.

## Phase 10 message deletion

Delete for Me blanks the stored body and hides the row immediately, including from previews and unread counts. It does not enqueue a remote request. A hidden row retains its stable sender and message IDs so a retransmitted incoming copy can still receive the existing delivery acknowledgement. A locally deleted outgoing row is excluded from text retries. Deletion and text submission share a lock. Once a write has been claimed, it is treated as potentially transmitted, even if the device never received its completion.

Delete for Everyone is offered only on an eligible outgoing message. The sender compares the original send-action wall time and elapsed time against both current clocks, using a strict window shorter than 120 seconds. Confirmation checks again. A wall-clock rollback, a boot change, or missing send-clock metadata disables new remote requests. Backups retain the original wall time and previously authored deletion requests. They do not restore clock eligibility for new requests. An unsent message can be canceled without sending it or a deletion request. The recipient does not compare synchronized wall clocks. The two-minute limit is a sender-side application rule and a modified client can misrepresent it.

TLS ALPN nodal-contacts/3 adds DELETE_MESSAGE, DELETE_ACK and DELETE_REJECT to the existing bounded application control protocol without changing ordinary text framing. Older peers can still negotiate /2 or /1 for their existing capabilities. The approved authenticated session, conversation peer, sender and recipient IDs, original message ID and send timestamp scope the request. The sender binds the request to the original recipient pin. The receiver requires the active trusted sender pin and checks it against a known message before deleting its body. A legacy message without a recorded sender pin cannot be removed remotely. An early request can store a marker in the authenticated sender's own conversation. A peer cannot use this operation to delete a message sent by the recipient.

The sender persists the deletion intent before attempting transmission and stops retrying the original text. The existing foreground worker makes up to three attempts per approved connection. Transient failures can retry on a subsequent authenticated connection with the same pin. Explicit rejections remain unconfirmed. Revocation, changed keys and peers without the capability do not receive deletion requests. Only a matching authenticated acknowledgement updates the sender to confirmed, and the recipient sends it after its Room transaction commits. Replayed requests and acknowledgements are idempotent.

Room 3→4 adds nullable deletion and original-send clock metadata, a peer fingerprint and a visibility flag. Bodies are cleared when markers are created. The app keeps markers for the life of the retained conversation data because independent offline backups and delayed packets have no safe expiration horizon. Each conversation permits at most 128 unmatched early deletions. Receiving a matching original completes an early marker without storing the original body. Normal marker storage grows with distinct deleted messages.

Backup container version 1 now writes payload schema 2, with the schema byte authenticated in the header. It still reads Phase 9 schema 1. The new schema preserves deletion state, visibility and the authenticated peer pin without exporting a deleted body. Same-identity restore merges known local markers before replacing Room history, so an older file cannot requeue those messages. The rollback journal and restored-contact approval policy remain in effect. A new installation key cannot authorize erasure of a message pinned to the old sender key, even after the contact approves the new installation for future messages.

Confirmation means the recipient's Nodal client acknowledged application of the deletion. The recipient may have read, copied or photographed the message. A modified client can keep it. Filesystem remnants and independent backups may still contain it. A device restoring an older backup with no accessible deletion marker cannot discover all later deletions while offline.

## Phase 11 attachment transfers

The app accepts JPEG, PNG, WebP, GIF, PDF, plain text as declared by the provider, and DOCX. It uses Android's photo picker and Storage Access Framework and exposes received files by exporting to a user-chosen content URI. Only Send stages the source, checks actual size and declared type, and saves a durable offer. The original URI is read-only. App-private filenames derive from canonical sender and transfer UUIDs. Names from offers and backups are display metadata. Previews use sampled image decoding and files are never opened automatically.

A transfer ID is also the chat message ID. The approved TLS session identifies the conversation participants and the current pinned fingerprint, and the Room message binds that pin and the original send time to the offer. ALPN `nodal-contacts/4` enables control type 21 over the existing TLS record carrier. Its payload begins with one version byte, one operation byte, and a 16-byte transfer ID in big-endian UUID order. Offer adds an eight-byte send timestamp, four-byte size, 64 ASCII SHA-256 hex digits, and one-byte-length-prefixed UTF-8 name and MIME fields. Accept may include an eight-byte temporary Wi-Fi discovery hint. Data carries a four-byte offset and at most 490 bytes. Progress carries a four-byte confirmed offset. Reject, Start, Cancel, Fail, Complete, and Delivered have no trailing payload. Older ALPN versions keep their prior behavior.

The receiver's recorded decision gates Start. On BLE the 32 KiB threshold and one outstanding application chunk limit contention. Each existing ATT write or notification retains its callback sequencing and uses the fixed 20-byte fallback, which fits the minimum ATT MTU. A full-size BLE file uses 67 application chunks before fragmentation and acknowledgements. Radio throughput still needs device measurement. Files larger than 32 KiB and at most 25 MiB require Wi-Fi Direct. For a new bulk link the receiver supplies its temporary route hint after accepting, and the sender uses the existing authenticated handoff to the matching peer. There is no large-file BLE fallback. Ordinary queued text waits for BLE on attachment-driven Wi-Fi Direct links. Already-authorized manual Wi-Fi Direct sessions can be reused. The last transfer starts a 60-second idle lease, and active transfers prevent idle teardown.

The receiver accepts only contiguous data or an identical retransmission. Delivery requires exact size, SHA-256 verification, durable private-file publication and a committed Room delivery row. The sender waits for the authenticated acknowledgement. Repeating an offer or completion for the same verified transfer returns the existing result. Interrupted transfers restart at offset zero using the same IDs. Deletion invalidates associated transfer state and frees private storage, while the original message clock and tombstones continue to govern Phase 10 deletion. Files already exported remain outside Nodal.

Room 4→5 adds the attachment table and owner/peer index without rewriting Phase 10 data. Backup schema 3 preserves transfer metadata, progress state, hashes and message/deletion records. Its attachment entries are metadata-only. Restored entries are archived and do not restart or claim file availability. The UI discloses the exclusion for both export and restore. Payloads still fail explicitly above the container's 16 MiB limit. Schemas 1 and 2 remain readable. Crash-safe restore and the same-identity deletion merge still apply.

## Phase 12 background BLE ownership

Background communication and message previews default off. The installation-local DataStore opt-in is excluded from Android backup and device transfer and is outside Nodal's backup payload. Users enable it in Connectivity → Background Communication. On opening Nodal with an existing opt-in, the visible UI can start the non-exported connected-device foreground service once local backup recovery is ready. The ongoing service notification includes Stop, which relinquishes service ownership and turns off the opt-in. Leaving the app with the service disabled retains the previous foreground-only behavior. Android can reject launch. The screen reports rejection and offers a visible retry.

One process-owned runtime contains the existing discovery session, GATT facade, TLS coordinator, delivery worker and attachment worker. The UI has priority while visible. A running service retains the same BLE connection on minimize or recreation, or releases it when neither owner remains. Backup/restore takes exclusive ownership and shuts down communication before replacement. Service-only mode admits already pinned contacts and rejects unknown, revoked or incompatible peers. The foreground approval path is still available when Nodal is open. Endpoint hints and rotating advertisements only nominate a peer. Authentication and pinned key checks still precede queued delivery. Queued text created in a trusted chat is bound to the current pin, and both send and acknowledgement check a row's existing pin. Legacy rows without a pin can bind to their first authorized session.

The service uses the existing service UUID filter with a low-power BLE callback scan and connectable advertising in 30-second windows. It leaves 75–135 seconds between window starts, based on a jittered deadline, and backs off after failed registrations. It stops searching when there are no trusted contacts or a background session is active. A background connection does not rotate among peers. Radio events and discovery changes trigger rechecks. A 15-second in-process wait bounds permission rechecks while running, with no wake locks or alarms. A PendingIntent scan could surface sightings after process exit, but registering a second scanner would complicate ownership and a scan result does not generally authorize a foreground service launch. There is no scan receiver, boot starter or sticky restart. The existing automatic backup job is independent.

Android 12 and later require Nearby Devices Bluetooth grants. The service declares the connected-device type and its Android 14+ permission. On Android 13 and later, message notifications require POST_NOTIFICATIONS. The service must supply its ongoing notification even if Android hides it from the notification drawer after denial. Message notifications are emitted after the Room transaction inserts a new authenticated text message. Retransmissions still receive acknowledgement. Visible chats suppress their notifications and mark messages read only while resumed. A tap opens the matching local conversation. Default notification content is generic, and optional previews are private on the lock screen when Android hides sensitive content.

Minimized and screen-off operation is best effort while the service remains alive. Doze, permission changes, Android's task controls and manufacturer battery policies may delay or terminate communication. After process death or force-stop, reopen Nodal to reconstruct the runtime from local settings, recheck Bluetooth and authenticate again. No live endpoints or transport handles are saved. Wi-Fi Direct remains foreground-only. Leaving the UI releases Nodal-owned groups and interrupted transfers can retry with their existing IDs. A consented small BLE transfer can continue when the same service-owned session survives. No Room or backup schema change was needed.

Android references include [background BLE guidance](https://developer.android.com/develop/connectivity/bluetooth/ble/background), [foreground service types](https://developer.android.com/develop/background-work/services/fgs/service-types), [foreground-service launch restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start), and [notification permission](https://developer.android.com/develop/ui/views/notifications/notification-permission).

## Optional image optimization for attachments

The picker snapshots a supported image into an app-private cache and shows its actual size. Optimization requires an explicit action. It decodes through Android ImageDecoder, applies the encoded orientation, and resizes the longest edge to at most 1,600 pixels without upscaling. Android encodes photos picked as JPEG at quality 82, opaque WebP at quality 80, and PNG or images with transparency as lossless WebP. Lossless encoding preserves the resulting pixels after any resize and sRGB conversion. Re-encoding drops source metadata such as location and the EXIF orientation tag. Original sending preserves the source bytes. Animated images stay in their original format.

The preview shows the resulting image and both byte counts, even when the optimized result is larger. There is no target-size quality loop. One review owns the cache files and releases them on cancellation, failure or after ordinary attachment staging. The next review clears files left by process termination. Local sources and encoded copies are capped at 25 MiB each. The decoder checks the reported MIME type and rejects malformed images, sides above 8,192 pixels or rasters above 24 million pixels before allocating the target bitmap. Previews have a 320-pixel longest edge.

The sender stages only the selected byte stream as an attachment. On receipt, Nodal checks the exact encoded size and SHA-256 and validates image decoding before publishing the attachment. Preview and export use that verified file. The receiver does not need the source image. Room, backups and the wire format retain the existing MIME, name, byte count, hash and transfer ID. The existing TLS session and recipient consent remain required. BLE eligibility uses the final encoded size through 32 KiB. Larger attachments still follow the existing Wi-Fi Direct path after consent. Optimization does not change Wi-Fi Direct discovery or group setup.

See [Android ImageDecoder](https://developer.android.com/reference/android/graphics/ImageDecoder) and [Android bitmap compression formats](https://developer.android.com/reference/android/graphics/Bitmap.CompressFormat).

## BLE attachment limit raised to 128 KiB

The shared transport policy now allows attachments through 131,072 bytes over BLE. Larger files through 25 MiB still require Wi-Fi Direct. The size is the final staged byte count, including any image encoding. Both peers need the updated limit for BLE files above the earlier 32 KiB ceiling. The wire format and image encoding are unchanged.

An attachment still waits for consent, then sends one bounded chunk at a time and waits for its progress acknowledgement before submitting another. This leaves text and control writes opportunities between chunks and preserves GATT sequencing. The fixed chunk size, TLS, file verification, retry and durable delivery semantics are unchanged.

## BLE attachment throughput

The previous BLE path capped every control fragment at 20 bytes despite Android's MTU negotiation API. The four-byte fragment header left 16 bytes of framed TLS data per serialized GATT operation. The client now requests an MTU before service discovery. A refused request or failure callback retains the default 23-byte MTU. A missing callback ends the connection through the setup timeout so discovery never overlaps an outstanding MTU request. Both roles use their confirmed MTU minus the three-byte ATT overhead, capped at 244 bytes. Balanced fragments preserve compatibility with the previous receiver's frame-size estimate. Reassembly enforces the actual cumulative frame bound.

Writes and notifications remain callback-serialized. Attachment chunks and progress acknowledgements remain bounded, leaving text and control writes opportunities between chunks. No connection-priority override was needed for this change. Debug diagnostics report timing, byte counts, MTU and retransmission events without logging file contents, names or keys. The 128 KiB and 25 MiB limits, TLS, consent, SHA-256 and durable acknowledgement remain intact. See the [Android MTU API](https://developer.android.com/reference/android/bluetooth/BluetoothGatt#requestMtu(int)).

## Wi-Fi Direct discovery and handoff stabilization

Previously, the DNS-SD TXT callback could supply a valid recovery hint but could not publish an endpoint until Android also delivered a PTR service callback. A fully qualified Nodal TXT record with a valid hint now creates or updates the endpoint on its own. A later PTR merges at the same platform address. Addresses still come from Android Wi-Fi Direct, and an endpoint hint does not authorize a session. The receiving device can arm an authenticated incoming handoff once it has registered its local service, even if it cannot discover the sender. Existing ticket, single-member and pinned TLS checks continue to gate the replacement.

Discovery startup retries Android BUSY or ERROR at most twice with bounded backoff. A connection request is not replayed automatically because Android can already be negotiating or waiting for approval. Failures report the discovery or request stage and Android error code where available. The attachment chat displays the Wi-Fi Direct state, including group formation and TCP readiness, while authenticated attachment delivery remains gated by the approved session. Cleanup still identifies Nodal-owned groups before removal. See the [Android WifiP2pManager API](https://developer.android.com/reference/android/net/wifi/p2p/WifiP2pManager).

### Stabilization closure

Wi-Fi Direct attachment delivery is best effort. The sender rechecks group state after Android accepts the request, on group-change broadcasts, and during bounded setup. It requires a matching group member, connection information and a local interface address before opening TCP. Callbacks are scoped to the active discovery run, route and link. The receiver opening a provisional listener does not establish sender readiness. The latest evidence did not show which sender prerequisite failed or that Nodal discarded a valid current callback. No additional transport change is justified by that evidence.

Future work includes broader Android device coverage and targeted diagnostics for sender group membership and interface readiness if a reproducible failure warrants another capture.

## Stabilization audit security status

The chat status now follows the coordinator's authenticated session state. An authenticated open chat shows its TLS status. The earlier static development label incorrectly suggested that authenticated traffic was unencrypted. This changes presentation only. The Keystore regression independently asserts persisted UUID and fingerprint, and verifies the application capabilities negotiated on the live TLS link.

## Phase 13 secure foreground relay

A relay-capable direct connection negotiates TLS ALPN nodal-contacts/5. Earlier peers keep their existing direct capabilities. Direct foreground BLE with a pinned contact provisions that peer's relay public key and identity signing public key. A received signing key must hash to the pin used by that exact approved session. Provisioning frames are handled only as direct local control messages. A relay cannot publish another contact's key. After restore or trust removal, a fresh direct approval and successful provisioning are required. Public relay material is outside the backup format, and the private keyset is outside Android backup.

Relayed traffic uses RFC 9180 HPKE with X25519, HKDF-SHA-256 and AES-256-GCM through Tink. The existing Android Keystore P-256 TLS key has signing permission. It signs an explicitly domain-separated request and final receipt. A separate HPKE keyset is wrapped by an Android Keystore AES-256-GCM key and stored atomically in no-backup storage under the TLS installation binding. The signed and authenticated request binds the attempt ID, stable message ID, sender, recipient, relay, original timestamp, issue time, expiry, and operation. The receipt signs the exact sealed request digest and outcome using the destination's pinned signing key. A relay sees the participants, timing and length, and can drop or delay traffic. It cannot decrypt content or produce the final recipient's receipt. This is offline object encryption with a provisioned recipient key and does not provide forward secrecy against later compromise of that private key.

Only the visible foreground runtime offers relaying. A prefers a direct candidate and considers an already authenticated BLE contact for a relay when no direct candidate is fresh. B requires a recent BLE observation linked to its locally trusted C, then requires a fresh matching pinned TLS session before forwarding. Hints are process-local and nominate endpoints without granting trust. B holds one bounded request in memory, releases A, connects to C, forwards one request, and reconnects to A to return the signed receipt or a coarse failure when possible. A 15-second observed endpoint limit, 60-second hint limit, per-attempt deadlines, bounded frame assembly and replay tracking cap work. The fixed A/B/C roles prohibit second relays and loops. There is no persistent relay mailbox, Wi-Fi Direct escalation, or attachment routing. A and C need Phase 13 provisioning from a prior direct meeting. B needs fresh observations for both sequential links.

C uses the existing Room transaction, stable message ID and deletion markers before signing its result. A verifies the final signature against its current destination pin before updating Room. The sender rechecks cancellation and authorization before each fragment; already handed-off traffic cannot be recalled. The existing Delete for Everyone authorization and durable markers apply to relayed deletes. Watchdogs return failed or lost attempts to the original queue or Retry required. Responses from an old session or attempt cannot confer delivery. The same Room and backup schemas remain in use. Clock differences beyond the allowed 30-second future skew can prevent a relay attempt. Relaying is best effort when Android or discovery cannot provide the return link.
