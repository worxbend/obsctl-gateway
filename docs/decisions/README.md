# Decision records

One record per decision of [SPEC 12](../../SPEC.md#12-decisions). Each record keeps its decision id.
A changed decision gets a new record that supersedes the old one; old records stay.

| Record | Summary | Status | Date |
| --- | --- | --- | --- |
| [ADR-001](ADR-001-terminate-obs-handshake.md) | D1: The relay terminates the OBS handshake, then passes frames through unchanged. | Accepted | 2026-11-28 |
| [ADR-002](ADR-002-one-obs-connection-per-session.md) | D2: One OBS connection and one data channel per client session. | Accepted | 2026-11-28 |
| [ADR-003](ADR-003-one-relay-per-obs-host.md) | D3: One relay serves one OBS host: one agent, many clients, one plain port and one TLS port. | Accepted | 2026-11-28 |
| [ADR-004](ADR-004-no-control-plane.md) | D4: No API server, no UI, no database, no users. One configuration file per process. | Accepted | 2026-11-28 |
| [ADR-005](ADR-005-pinned-fingerprint-trust.md) | D5: Trust is a pinned certificate fingerprint in both directions. | Accepted | 2026-11-28 |
| [ADR-006](ADR-006-caddy-terminates-tls.md) | D6: Caddy terminates TLS and forwards the client certificate's fingerprint; the relay decides. | Accepted | 2026-11-28 |
| [ADR-007](ADR-007-client-doors.md) | D7: Clients use `ws://` with the password and `wss://` with certificate and password. | Accepted | 2026-11-28 |
| [ADR-008](ADR-008-live-trust-lists.md) | D8: Every trust list is a set; the relay reloads its file live. | Accepted | 2026-11-28 |
| [ADR-009](ADR-009-agent-native-image.md) | D9: The agent is a GraalVM native image; the relay stays a JVM service. | Accepted | 2026-11-28 |
| [ADR-010](ADR-010-reuse-obs-protocol-library.md) | D10: Reuse `obs-websocket-client-protocol` behind an anti-corruption layer. | Accepted | 2026-11-28 |
| [ADR-011](ADR-011-unitest.md) | D11: UniTest for tests. | Accepted | 2026-11-28 |
| [ADR-012](ADR-012-latest-stable-versions.md) | D12: Always the latest stable release of everything. | Accepted | 2026-11-28 |
| [ADR-013](ADR-013-target-platforms.md) | D13: Agent for Linux x86_64 and macOS arm64; relay image for linux/arm64 and linux/amd64. | Accepted | 2026-11-28 |
| [ADR-014](ADR-014-public-mit-repository.md) | D14: Public MIT repository with a designed README and a GitHub Pages microsite. | Accepted | 2026-11-28 |
