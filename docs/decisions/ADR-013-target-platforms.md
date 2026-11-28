# ADR-013: Agent for Linux x86_64 and macOS arm64; relay image for linux/arm64 and linux/amd64

## Status

Accepted. Stated by the owner and recorded in [SPEC 12](../../SPEC.md#12-decisions) as D13; the owner approved the spec on 2026-11-28.

## Date

2026-11-28

## Context

- Requirement 5 (SPEC 2): the relay runs on an OCI compute instance: arm64, 24 GB, public IP address, no domain, self-signed certificate.
- Requirement 6 (SPEC 2): the agent runs on Linux x86_64 and macOS arm64.

## Decision

Agent for Linux x86_64 and macOS arm64; relay image for linux/arm64 and linux/amd64.

## Alternatives considered

None recorded in SPEC 12.

## Consequences

- Agent binaries are built for two targets: Linux x86_64 and macOS arm64.
- The relay image is built for two platforms: linux/arm64 and linux/amd64.
