# ADR-001: Terminate the OBS handshake, then pass frames through

## Status

Accepted. Proposed in [SPEC 12](../../SPEC.md#12-decisions) as D1; the owner approved the spec on 2026-11-28.

## Date

2026-11-28

## Context

- The OBS password never leaves the OBS host; clients use a separate gateway password (G3).
- Certificates are predefined and pinned in both directions (G4).
- Request ids differ per client (decimal counter, UUID, fixed strings such as `obs-stats-poll`) and collide across clients. obs-stats uses RequestBatch; macropad-obs uses Reidentify (F4).

## Decision

The relay terminates the OBS handshake, then passes frames through unchanged.

## Alternatives considered

### A fully transparent pipe

Rejected: the OBS password travels and unauthenticated traffic reaches the OBS host.

### A full protocol proxy

Rejected: 147 requests to model.

## Consequences

- The relay can authenticate callers itself (G3, G4).
- After the handshake, frames pass through unchanged, so wire fidelity is full (F4).
- The relay does not model the OBS requests.
