# Roadmap

| Phase | Objective | Dependencies | Measurable acceptance criteria |
|---|---|---|---|
| 0 | Project Foundation | Android toolchain | Valid Compose app, docs, tests attempted |
| 1 | Device identity and permissions | Phase 0 | Implemented; pending final physical-device verification of persistent UUID/username, required runtime permissions, and compiled instrumentation tests |
| 2 | BLE discovery | Phase 1 | Native BLE scan/advertise and truthful nearby UI |
| 3 | BLE connection and approval | Phase 2 | Explicit request/accept/reject; approved-peer state |
| 4 | Direct BLE messaging | Phase 3 | GATT transfer, fragmentation, direct text message test |
| 5 | Wi-Fi Direct transport | Phase 3 | P2P negotiation and framed bidirectional TCP transfer |
| 6 | Adaptive transport | Phases 4–5 | Metric-based selection, hysteresis, validated switch |
| 7 | Persistence and reliability | Phase 4 | Persistent sender queue, retries, valid ACK delivery state |
| 8 | Multi-hop routing | Phases 6–7 | Simulated A-B-C route, bounded discovery, deduplication |
| 9 | Store-and-forward | Phase 8 | Expiring bounded relay storage that respects policy |
| 10 | End-to-end security | Direct messaging validated | Vetted encryption and verified key/identity workflow |
| 11 | Background communication | Transport lifecycle mature | Foreground service, notification, cleanup behavior |
| 12 | Optimization and comprehensive testing | All prior phases | Deterministic simulation suite and documented physical-device validation |

No phase authorizes work on a later phase without explicit approval.

