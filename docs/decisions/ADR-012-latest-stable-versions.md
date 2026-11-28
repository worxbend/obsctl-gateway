# ADR-012: Always the latest stable release of everything

## Status

Accepted. Stated by the owner and recorded in [SPEC 12](../../SPEC.md#12-decisions) as D12; the owner approved the spec on 2026-11-28.

## Date

2026-11-28

## Context

Requirement 8 (SPEC 2): always the latest stable version of every library, the JDK and GraalVM.

## Decision

Always the latest stable release of everything, kept current by automated update pull requests.

## Alternatives considered

### The older pins of the sibling repositories

Rejected: requirement 8.

### Pre-releases such as Mill 2.0.0-M2

Rejected: only stable releases are used.

## Consequences

- Automated update pull requests keep every version current.
- Pre-releases are not used.
