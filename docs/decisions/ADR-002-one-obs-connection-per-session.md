# ADR-002: One OBS connection and one data channel per client session

## Status

Accepted. Proposed in [SPEC 12](../../SPEC.md#12-decisions) as D2; the owner approved the spec on 2026-11-28.

## Date

2026-11-28

## Context

- Request ids differ per client and collide across clients (F4).
- Uni's WebSocket server has no backpressure API. The built-in JVM server uses one virtual thread per connection and a blocking `send`. A blocking send gives per-session backpressure if each session has its own sockets (F10).

## Decision

One OBS connection and one data channel per client session.

## Alternatives considered

### Multiplexing on one tunnel socket

Rejected: head-of-line blocking and our own flow control.

## Consequences

- Request ids of different clients never share an OBS connection (F4).
- Each session gets its backpressure from Uni's blocking writes (F10).
- There is no flow control of our own to write.
