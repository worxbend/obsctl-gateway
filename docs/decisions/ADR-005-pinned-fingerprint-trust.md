# ADR-005: Trust is a pinned certificate fingerprint in both directions

## Status

Accepted. Stated by the owner and recorded in [SPEC 12](../../SPEC.md#12-decisions) as D5; the owner approved the spec on 2026-11-28.

## Date

2026-11-28

## Context

- Requirement 3 (SPEC 2): trust rests on predefined certificates. The relay expects known certificates from its callers; callers pin the relay's certificate. There must be a quick way to rotate them.
- Assumption A2 (SPEC 2): the operator creates certificates with the provided helper script (OpenSSL). The relay and agent never create keys.

## Decision

Trust is a pinned certificate fingerprint in both directions. Certificates are predefined and self-signed. A fingerprint has one role.

## Alternatives considered

### A private certificate authority

Rejected: revocation lists and issuing to run.

## Consequences

- There is nothing to operate beyond files.
- Each registered fingerprint maps to exactly one role.
