# ADR-004: No control plane; one configuration file per process

## Status

Accepted. Stated by the owner and recorded in [SPEC 12](../../SPEC.md#12-decisions) as D4; the owner approved the spec on 2026-11-28.

## Date

2026-11-28

## Context

Requirement 2 (SPEC 2): no user accounts, no sign-in, no identity service, no API server, no web UI, no database.

## Decision

No API server, no UI, no database, no users. One configuration file per process; the relay applies changes live.

## Alternatives considered

### A control plane with a command-line client

Withdrawn by the owner (SPEC 2).

## Consequences

- Each process is configured by one file.
- The relay applies changes to its file live.
- There are no accounts, no sign-in and no database to run.
