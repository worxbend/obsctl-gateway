# ADR-011: UniTest for tests

## Status

Accepted. Proposed in [SPEC 12](../../SPEC.md#12-decisions) as D11; the owner approved the spec on 2026-11-28.

## Date

2026-11-28

## Context

- Uni advises one library per concern.
- UniTest supports `Design` fixtures.

## Decision

UniTest for tests.

## Alternatives considered

### MUnit

The default in the owner's Ox projects. Rejected for the reasons above.

## Consequences

- Tests use UniTest with `Design` fixtures.
- This project differs from the owner's Ox projects, which use MUnit.
