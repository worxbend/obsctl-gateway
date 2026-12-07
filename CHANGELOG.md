# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

The agent version in `agent/package.mill` is 0.1.0. That number is not a release tag. As of 2026-12-07 no version tag has been published. OCI deployment and a session against a live OBS are not done.

### Added

- Non-root relay image with `obsctl-relay` as the entry point.
- Compose file for the edge and the relay, and a script that rotates the gateway certificate.
- Agent native image for Linux x86_64 and macOS arm64. Its version is the build version, 0.1.0.
- Deployment runbook: instance and security list, certificates, first start, the agent, clients, six rotation procedures, upgrading, and the pin check.
- Release workflow that, on a version tag, publishes the relay image and the two agent binaries with their checksums. It has not run.
