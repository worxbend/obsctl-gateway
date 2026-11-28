# ADR-010: Reuse obs-websocket-client-protocol behind an anti-corruption layer

## Status

Accepted. Proposed in [SPEC 12](../../SPEC.md#12-decisions) as D10; the owner approved the spec on 2026-11-28.

## Date

2026-11-28

## Context

`com.worxbend::obs-websocket-client-protocol:0.3.0` (Maven Central, JVM) has `WireMessage`, `Protocol.decode/encode`, enums and a tested `Authentication.compute`. It has no server handshake and no published fake OBS (F13).

## Decision

Reuse `obs-websocket-client-protocol` behind an anti-corruption layer.

## Alternatives considered

### Writing the codec again

Rejected: the owner's own tested codec and password function already exist (F13).

## Consequences

- The relay and the agent use the owner's tested codec and password function, through `protocol.obs`.
- A 0.4.0 break stays in one module.
- The server handshake and a fake OBS are written in this repository (F13).
