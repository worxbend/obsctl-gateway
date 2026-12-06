# obsctl-gateway

obsctl-gateway relays obs-websocket 5.x sessions from several clients to one OBS Studio on a private
host: clients to the edge, the edge to the relay, an agent to the relay, and the agent to OBS. To a
client the edge is an ordinary OBS WebSocket server. The agent dials out, so the OBS host needs no
public address, port forward or VPN.

## Topology

```text
clients ──▶ edge ──▶ relay
              ▲
              │
            agent ──▶ OBS
```

Clients connect to the edge. The edge connects to the relay. The agent connects to the relay through
the edge. The agent connects to OBS. Each client session has its own OBS connection.

## Quick start

Local Compose stack only. The OCI host, the agent install and per-client files stay in the
[runbook](docs/runbook.md).

Run the blocks below in one bash shell, from the repository root. The first image build downloads a JDK.
Leave `OBSCTL_EDGE_TLS_PORT` and `OBSCTL_EDGE_PLAIN_PORT` unset unless 443 or 4455 is already taken.
With the defaults, a client uses `ws://127.0.0.1:4455` and the gateway password. It does not send a
client certificate. The password is the single line in `$OBSCTL_CONFIG_DIR/gateway_password`. Nothing
below prints that line or a private key.

```bash
set -euo pipefail
export OBSCTL_CONFIG_DIR="${OBSCTL_CONFIG_DIR:-${HOME}/obsctl/config}"
export OBSCTL_CERTS_DIR="${OBSCTL_CERTS_DIR:-${HOME}/obsctl/certs}"
export OBSCTL_RELAY_UID="$(id -u)"
export OBSCTL_RELAY_GID="$(id -g)"
export OBSCTL_RELAY_IMAGE=obsctl-relay:local
export OBSCTL_EDGE_TLS_PORT="${OBSCTL_EDGE_TLS_PORT:-443}"
export OBSCTL_EDGE_PLAIN_PORT="${OBSCTL_EDGE_PLAIN_PORT:-4455}"
install -d -m 700 -- "$OBSCTL_CONFIG_DIR"
install -d -m 755 -- "$OBSCTL_CERTS_DIR"
```

```bash
relay_work="$(mktemp -d)"
OBSCTL_PKCS12_PASSWORD="$(openssl rand -base64 24)"
export OBSCTL_PKCS12_PASSWORD
deploy/certs/new-cert.sh relay relay "$relay_work" 127.0.0.1
unset OBSCTL_PKCS12_PASSWORD
install -m 644 -- "$relay_work/relay.crt" "$OBSCTL_CERTS_DIR/relay.crt"
install -m 600 -- "$relay_work/relay.key" "$OBSCTL_CERTS_DIR/relay.key"
rm -rf -- "$relay_work"
agent_work="$(mktemp -d)"
OBSCTL_PKCS12_PASSWORD="$(openssl rand -base64 24)"
export OBSCTL_PKCS12_PASSWORD
deploy/certs/new-cert.sh agent agent "$agent_work"
unset OBSCTL_PKCS12_PASSWORD
install -m 644 -- "$agent_work/agent.crt" "$OBSCTL_CONFIG_DIR/agent.crt"
rm -rf -- "$agent_work"
```

```bash
./mill --no-daemon relay.imageBinary
docker build \
  --file deploy/relay/Dockerfile \
  --build-context binary=out/relay/imageBinary.dest \
  --tag obsctl-relay:local \
  deploy/relay
```

```bash
relay_output="$(
  docker run --rm --network none \
    --volume "$OBSCTL_CERTS_DIR/relay.crt:/certificate.crt:ro" \
    obsctl-relay:local fingerprint /certificate.crt
)"
agent_output="$(
  docker run --rm --network none \
    --volume "$OBSCTL_CONFIG_DIR/agent.crt:/certificate.crt:ro" \
    obsctl-relay:local fingerprint /certificate.crt
)"
relay_fingerprint="$(awk '/^sha256:[0-9a-f]{64}$/ { print; exit }' <<< "$relay_output")"
agent_fingerprint="$(awk '/^sha256:[0-9a-f]{64}$/ { print; exit }' <<< "$agent_output")"
test -n "$relay_fingerprint"
test -n "$agent_fingerprint"
python3 - "$OBSCTL_CONFIG_DIR/relay.yml" "$relay_fingerprint" "$agent_fingerprint" <<'PY'
import pathlib
import sys

path, relay, agent = sys.argv[1:]
pathlib.Path(path).write_text(
    "listen:\n"
    '  host: "0.0.0.0"\n'
    "  plain: { port: 8455, enabled: true }\n"
    "  tls:   { port: 8443 }\n"
    "password_file: gateway_password\n"
    f'gateway_certificates: [ "{relay}" ]\n'
    "agent:\n"
    f'  certificates: [ "{agent}" ]\n'
    "clients: []\n",
    encoding="utf-8",
)
PY
rm -f -- "$OBSCTL_CONFIG_DIR/agent.crt"
( umask 077 && openssl rand -base64 24 > "$OBSCTL_CONFIG_DIR/gateway_password" )
chmod 600 -- "$OBSCTL_CONFIG_DIR/gateway_password"
test "$(wc -c < "$OBSCTL_CONFIG_DIR/gateway_password")" -ge 16
```

```bash
docker compose --file deploy/compose.yaml config
docker compose --file deploy/compose.yaml run --rm --no-deps relay check --config /etc/obsctl/relay.yml
docker compose --file deploy/compose.yaml up -d --wait --wait-timeout 180
docker compose --file deploy/compose.yaml port edge 443
docker compose --file deploy/compose.yaml port edge 4455
```

`deploy/compose.yaml` refuses to render when `OBSCTL_RELAY_UID` is missing. Relay ports 8443 and 8455
are not published. Stop the stack later with `docker compose --file deploy/compose.yaml down`.

## Security

- Plain door: `ws://<host>:4455` with the gateway password. The five clients use this door and do not send a client certificate.
- TLS door: `wss://<host>:443` with a client certificate and the gateway password.
- Relay ports 8443 and 8455 are not published.
- Fingerprints are the trust decision.
- The OBS password stays on the OBS host.

## Site

The site will be [https://worxbend.github.io/obsctl-gateway/](https://worxbend.github.io/obsctl-gateway/). T5.2 adds the pages.

Design notes: [GOALS.md](GOALS.md), [SPEC.md](SPEC.md), [PLANS.md](PLANS.md). Deployment:
[docs/runbook.md](docs/runbook.md).

## Licence

[MIT](LICENSE)
