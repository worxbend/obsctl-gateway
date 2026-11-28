# ADR-009: The agent is a GraalVM native image; the relay stays on the JVM

## Status

Accepted. Proposed in [SPEC 12](../../SPEC.md#12-decisions) as D9; the owner approved the spec on 2026-11-28.

## Date

2026-11-28

## Context

- Uni's Scala Native WebSocket client supports `ws://` only, has no DNS, and limits frames to 1 MB (F12).
- Spike: a Uni WebSocket server and client ran as a 36 MB GraalVM native image with no extra configuration (F12).
- Assumption A3 (SPEC 2): the relay stays a JVM service in a container; only the agent is a native binary.

## Decision

The agent is JVM code shipped as a GraalVM native image; the relay stays a JVM service.

## Alternatives considered

### Scala Native

Rejected: our own TLS WebSocket client.

## Consequences

- The agent is written as JVM code (F12).
- Only the agent is a native binary; the relay runs as a JVM service in a container (A3).
