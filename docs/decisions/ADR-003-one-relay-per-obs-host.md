# ADR-003: One relay serves one OBS host

## Status

Accepted. Stated by the owner and recorded in [SPEC 12](../../SPEC.md#12-decisions) as D3; the owner approved the spec on 2026-11-28.

## Date

2026-11-28

## Context

Requirement 1 (SPEC 2): one relay serves one OBS host (one agent) and several OBSCTL clients at the same time.

## Decision

One relay serves one OBS host: one agent, many clients, one plain port and one TLS port.

## Alternatives considered

### Profiles with a port pair each

Withdrawn by the owner (SPEC 2).

## Consequences

- A relay has one agent, one plain port and one TLS port.
- Many clients share that relay at the same time.
