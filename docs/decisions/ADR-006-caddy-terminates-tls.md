# ADR-006: Caddy terminates TLS; the relay decides

## Status

Accepted. Proposed in [SPEC 12](../../SPEC.md#12-decisions) as D6; the owner approved the spec on 2026-11-28.

## Date

2026-11-28

## Context

- Uni's WebSocket server has no TLS (F10).
- Uni has no TLS and no certificate or crypto helpers (F14).
- Assumption A4 (SPEC 2): TLS ends at Caddy, and the relay trusts the fingerprint Caddy passes on.

## Decision

Caddy terminates TLS, requires a client certificate and forwards its fingerprint; the relay decides. Caddy also fronts the plain port.

## Alternatives considered

### TLS inside the relay

Rejected: our own TLS plumbing around Uni.

### Trust lists in Caddy

Rejected: two places to rotate, and no way to tell agent from client by path.

## Consequences

- The lists of trusted callers live in one place, the relay's configuration file, not in Caddy.
- The relay always learns the caller's address.
- The relay trusts the fingerprint Caddy passes on (A4).
- Fingerprints, pinning and key loading use the JDK (F14).
- Found by spike T0.6 (F22): a Caddy reload closes every open WebSocket, so replacing the relay certificate
  reconnects the agent and every client once.
