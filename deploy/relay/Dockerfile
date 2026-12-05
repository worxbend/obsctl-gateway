# syntax=docker/dockerfile:1

# Bytecode stays at -release:25. Temurin 27.0.1.1+4 is the current JRE that runs it.
# The digest is the linux multi-arch index (amd64 and arm64), looked up 2026-12-05.
# The assembly is not in git. Build it with `./mill relay.imageBinary` and pass its
# directory as `--build-context binary=<that directory>`. Context for this file is
# `deploy/relay`.
FROM eclipse-temurin:27.0.1.1_4-jre@sha256:3c6bf5a5c6d9365435904811c1909a6e34a6a10e9244a77443eebc9291d4f0c7

COPY --chmod=755 entrypoint /usr/local/bin/obsctl-relay
COPY --chmod=755 healthz /usr/local/bin/obsctl-healthz
COPY --from=binary --chmod=755 obsctl-relay /usr/local/lib/obsctl-relay/obsctl-relay

# The base image account is uid 1000. No extra user layer, and the process is not root.
USER ubuntu
WORKDIR /home/ubuntu

# Default TLS-side port. A config that moves it must replace this check. No second port.
HEALTHCHECK --interval=10s --timeout=3s --start-period=15s --retries=3 \
    CMD ["/usr/local/bin/obsctl-healthz"]

ENTRYPOINT ["obsctl-relay"]
