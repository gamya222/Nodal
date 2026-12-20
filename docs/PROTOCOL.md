# Protocol

## Status

The identity portion is implemented in Phase 1: each installation has a local persistent random UUID and an editable username. No protocol, transport, discovery, connection, packet, acknowledgement, or encryption behavior is implemented.

## Proposed envelope

Packets will be versioned and transport-independent. Candidate fields are protocol version, packet ID, type, source/destination device IDs, optional message or correlation ID, creation time, expiry, hop count, hop limit, forwarding policy, and bounded payload.

Packet IDs and message IDs are distinct. Retransmission may create a new packet ID while retaining the original message ID.

## Proposed packet types

`HELLO`, `CONNECTION_REQUEST`, `CONNECTION_RESPONSE`, `MESSAGE`, `DELIVERY_ACK`, `ROUTE_REQUEST`, `ROUTE_REPLY`, `ROUTE_ERROR`, `HEARTBEAT`, `TRANSPORT_SWITCH`, and `TRANSPORT_SWITCH_ACK` are candidate packet types.

## Identity and approval

Each installation receives a persistent random application UUID on first valid identity initialization. A username is only a display attribute; changing it preserves the UUID and creation timestamp. Bluetooth/Wi-Fi MAC addresses, IP addresses, phone numbers, and hardware identifiers are not permanent identities. The identity DataStore is excluded from Android cloud backup and device transfer, so this UUID intentionally does not migrate via those mechanisms. Discovery can exchange minimal control data in a future phase, but user messages and relaying require an explicit approved peer connection. Approval is not cryptographic identity verification.

## Lifecycle and acknowledgement semantics

The planned message lifecycle is `CREATED`, `QUEUED`, `IN_TRANSIT`, `AWAITING_ACK`, `DELIVERED`, `FAILED`, and `EXPIRED`. The destination acknowledges only after durable acceptance. Acknowledgements may use a different route; duplicates must be harmless.

## Validation requirements

Implementations must bound packet sizes and buffers, validate versions/types/field values, reject malformed input, enforce hop/expiry limits, and deduplicate both packets and messages. Unsafe deserialization is prohibited.

## Unresolved decisions

- Exact wire encoding and version-negotiation policy.
- Control-packet size limits and BLE fragmentation parameters.
- Final route metric weighting and transport-switch handshake details.
- Key verification and secure session establishment design.

