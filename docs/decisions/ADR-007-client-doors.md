# ADR-007: Clients use ws:// with the password and wss:// with certificate and password

## Status

Accepted. Stated by the owner and recorded in [SPEC 12](../../SPEC.md#12-decisions) as D7; the owner approved the spec on 2026-11-28.

## Date

2026-11-28

## Context

- Requirement 4 (SPEC 2): clients are served over `ws://` with a password and over `wss://` with a client certificate and the password.
- obsctl, obsctl-rs, obs-stats, SceneDeck and SceneDeck Android dial only `ws://host:port/`, with no TLS, path, query or custom header (F1).

## Decision

Clients: `ws://` with the password and `wss://` with certificate and password. The plain door can be switched off.

## Alternatives considered

### Certificates only

Rejected: no current client could connect.

## Consequences

- On `ws://` the password is the only credential (F1).
- Certificates on the client side need work in the client repositories, in plan phase 6 (F1, A6).
