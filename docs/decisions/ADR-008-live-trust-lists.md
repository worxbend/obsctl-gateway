# ADR-008: Trust lists are sets, reloaded live

## Status

Accepted. Proposed in [SPEC 12](../../SPEC.md#12-decisions) as D8; the owner approved the spec on 2026-11-28.

## Date

2026-11-28

## Context

- Requirement 3 (SPEC 2) asks for a quick way to rotate certificates: rotation in minutes with no downtime, revocation in seconds.
- Assumption A5 (SPEC 2): the relay may replace the agent's pin set over the tunnel.

## Decision

Every trust list is a set; the relay reloads its file live; it announces its own pin set to the agent; `cert` commands edit the file.

## Alternatives considered

### Restart to apply

Rejected: sessions drop on every change.

## Consequences

- Every rotation procedure of SPEC 4.6 works because every trust list is a set and the relay reloads its file live.
- The agent learns the relay's pin set from the relay (A5).
- The `cert` commands edit the trust lists in the file.
