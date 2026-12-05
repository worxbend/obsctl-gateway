# Deployment runbook

Run from the repository root. One OCI arm64 instance, 24 GB, one public IPv4, no domain name.
The relay listens on the Compose network. Do not publish 8443 or 8455.
The image health check calls `127.0.0.1:8443`. Operators do not open that port.

Export this for every `docker compose` command. A missing `OBSCTL_RELAY_UID` fails `docker compose config` on purpose (`set OBSCTL_RELAY_UID`). The image user is not the host uid.

```sh
export OBSCTL_PUBLIC_IPV4=<public IPv4>
export OBSCTL_CONFIG_DIR="${HOME}/obsctl/config"
export OBSCTL_CERTS_DIR="${HOME}/obsctl/certs"
export OBSCTL_RELAY_UID="$(id -u)"
export OBSCTL_RELAY_GID="$(id -g)"
export OBSCTL_RELAY_IMAGE=obsctl-relay:local
```

`OBSCTL_PKCS12_PASSWORD` is the PKCS#12 password. Set it with `read -r -s`. Never print it.
No command below contains a password or a private key.

## Instance and security list

1. `export OBSCTL_PUBLIC_IPV4=<public IPv4>`
2. On this instance, print the subnet security list OCIDs and export `OBSCTL_SECURITY_LIST_ID` when the subnet has one list. If more than one OCID is printed and the command exits 1, `export OBSCTL_SECURITY_LIST_ID` to the list you will update. The update below changes only that list.

```sh
export OBSCTL_INSTANCE_ID="$(curl -fsS -H "Authorization: Bearer Oracle" -L http://169.254.169.254/opc/v2/instance/id)" &&
export OBSCTL_SUBNET_ID="$(oci compute instance list-vnics --instance-id "$OBSCTL_INSTANCE_ID" --all --query '(data[?"is-primary"]."subnet-id" | [0]) || data[0]."subnet-id"' --raw-output)" &&
ids="$(oci network subnet get --subnet-id "$OBSCTL_SUBNET_ID" --query 'data."security-list-ids"' --raw-output)" &&
printf '%s\n' "$ids" &&
OBSCTL_SECURITY_LIST_ID="$(printf '%s\n' "$ids" | python3 -c 'import json, sys
ids = json.load(sys.stdin)
if not isinstance(ids, list) or len(ids) != 1:
    sys.stderr.write("subnet security-list-ids must be one OCID\n")
    raise SystemExit(1)
print(ids[0])')" &&
export OBSCTL_SECURITY_LIST_ID &&
printf '%s\n' "$OBSCTL_SECURITY_LIST_ID"
```

3. `oci network security-list get --security-list-id "$OBSCTL_SECURITY_LIST_ID" --query 'data."ingress-security-rules"' > ingress-current.json`
4. `oci network security-list update` replaces the whole ingress list. Write `ingress.json` as every rule in `ingress-current.json`, plus public TCP 443 and public TCP 4455 when that rule is not already there. Do not add 8443 or 8455.

```sh
python3 - <<'PY'
import json
import sys

def camel(key):
    if "-" not in key:
        return key
    parts = key.split("-")
    return parts[0] + "".join(part[:1].upper() + part[1:] for part in parts[1:])

def convert(value):
    if isinstance(value, list):
        return [convert(item) for item in value]
    if isinstance(value, dict):
        return {camel(key): convert(item) for key, item in value.items()}
    return value

def public_tcp(rule, port):
    if str(rule.get("protocol")) != "6" or rule.get("source") != "0.0.0.0/0":
        return False
    span = (rule.get("tcpOptions") or {}).get("destinationPortRange") or {}
    return span.get("min") == port and span.get("max") == port

with open("ingress-current.json", encoding="utf-8") as handle:
    current = json.load(handle)
if not isinstance(current, list):
    sys.stderr.write("ingress-current.json is not a JSON list\n")
    raise SystemExit(1)
rules = convert(current)
for port, description in ((443, "obsctl TLS door"), (4455, "obsctl plain door")):
    if any(public_tcp(rule, port) for rule in rules):
        continue
    rules.append({
        "description": description,
        "isStateless": False,
        "protocol": "6",
        "source": "0.0.0.0/0",
        "tcpOptions": {"destinationPortRange": {"min": port, "max": port}},
    })
with open("ingress.json", "w", encoding="utf-8") as handle:
    json.dump(rules, handle, indent=2)
    handle.write("\n")
PY
```

5. Read `ingress.json`. Then `oci network security-list update --security-list-id "$OBSCTL_SECURITY_LIST_ID" --ingress-security-rules file://ingress.json`. Do not pass `--egress-security-rules`.

## Certificates

`deploy/certs/new-cert.sh` writes `<name>.key`, `<name>.crt` and `<name>.p12`. It refuses to overwrite.
The relay role requires an IPv4 SAN. Agent and client take no address.
The edge reads `/certs/relay.crt` and `/certs/relay.key`, so the relay name is `relay` and the directory is mounted, not the files.

1. `install -d -m 700 -- "$OBSCTL_CONFIG_DIR"`
2. `install -d -m 755 -- "$OBSCTL_CERTS_DIR"`
3. `read -r -s OBSCTL_PKCS12_PASSWORD` then `export OBSCTL_PKCS12_PASSWORD`
4. `work="$(mktemp -d)"`
5. `deploy/certs/new-cert.sh relay relay "$work" "$OBSCTL_PUBLIC_IPV4"`
6. `install -m 644 -- "$work/relay.crt" "$OBSCTL_CERTS_DIR/relay.crt"`
7. `install -m 600 -- "$work/relay.key" "$OBSCTL_CERTS_DIR/relay.key"`
8. `rm -rf -- "$work"`
9. `unset OBSCTL_PKCS12_PASSWORD`
10. On the OBS host, from a checkout: `install -d -m 700 -- "${HOME}/.config/obsctl-agent"`. A name is one path segment of letters, digits, `.`, `_` or `-`.
11. `read -r -s OBSCTL_PKCS12_PASSWORD` then `export OBSCTL_PKCS12_PASSWORD`
12. `deploy/certs/new-cert.sh agent agent "${HOME}/.config/obsctl-agent"`
13. `umask 077 && printf '%s\n' "$OBSCTL_PKCS12_PASSWORD" > "${HOME}/.config/obsctl-agent/agent.p12.pass" && chmod 600 "${HOME}/.config/obsctl-agent/agent.p12.pass" && unset OBSCTL_PKCS12_PASSWORD`
14. `scp "${HOME}/.config/obsctl-agent/agent.crt" <oci-user>@<oci-host>:<OBSCTL_CONFIG_DIR>/agent.crt`. Do not copy `agent.key`, `agent.p12` or `agent.p12.pass`.

## First start

1. `./mill --no-daemon relay.imageBinary`
2. `docker build --file deploy/relay/Dockerfile --build-context binary=out/relay/imageBinary.dest --tag obsctl-relay:local deploy/relay`
3. `docker run --rm --network none --volume "$OBSCTL_CERTS_DIR/relay.crt:/certificate.crt:ro" obsctl-relay:local fingerprint /certificate.crt`
4. `docker run --rm --network none --volume "$OBSCTL_CONFIG_DIR/agent.crt:/certificate.crt:ro" obsctl-relay:local fingerprint /certificate.crt`
5. `cp deploy/relay.example.yml "$OBSCTL_CONFIG_DIR/relay.yml"`
6. Edit `"$OBSCTL_CONFIG_DIR/relay.yml"`. Keep `listen.host: 0.0.0.0`, plain port 8455 and tls port 8443. Replace the two placeholder digests with the `sha256:` lines from step 3 and step 4. Set `clients: []`. `password_file` stays `gateway_password`.
7. `rm -f -- "$OBSCTL_CONFIG_DIR/agent.crt"`
8. `read -r -s OBSCTL_GATEWAY_PASSWORD` (16 characters or more)
9. `umask 077 && printf '%s\n' "$OBSCTL_GATEWAY_PASSWORD" > "$OBSCTL_CONFIG_DIR/gateway_password" && chmod 600 "$OBSCTL_CONFIG_DIR/gateway_password" && unset OBSCTL_GATEWAY_PASSWORD`
10. `docker compose --file deploy/compose.yaml config`
11. `docker compose --file deploy/compose.yaml run --rm --no-deps relay check --config /etc/obsctl/relay.yml`
12. `docker compose --file deploy/compose.yaml up -d --wait --wait-timeout 180`
13. `docker compose --file deploy/compose.yaml port edge 443`
14. `docker compose --file deploy/compose.yaml port edge 4455`
15. `docker compose --file deploy/compose.yaml port relay 8443` must fail
16. `docker compose --file deploy/compose.yaml port relay 8455` must fail

Do not add a `ports` key to the relay service.

## Agent

Build on the OBS host. Linux x86_64 or macOS arm64. The binary is for the host that builds it.
The OBS password stays in `OBS_WEBSOCKET_PASSWORD` on this host. The unit and the plist do not set it. It is never sent to the relay.

1. On Linux: `sudo apt-get update && sudo apt-get install --yes build-essential zlib1g-dev`
2. `./mill agent.nativeImage`
3. `install -d -m 700 -- "${HOME}/.local/bin"`
4. `cp deploy/agent/config.yml "${HOME}/.config/obsctl-agent/config.yml"`
5. Edit that file. `gateway.host` is the public IPv4. `gateway.port` stays `443`. `gateway.certificates` is the relay `sha256:` line from [First start](#first-start) step 3. `identity.file` stays `agent.p12`. `identity.password_file` stays `agent.p12.pass`. `obs.url` stays `ws://127.0.0.1:4455`. `obs.password_env` stays `OBS_WEBSOCKET_PASSWORD`.
6. `install -m 0755 out/agent/nativeImage.dest/native-executable "${HOME}/.local/bin/obsctl-agent"`
7. `read -r -s OBS_WEBSOCKET_PASSWORD` then `export OBS_WEBSOCKET_PASSWORD`
8. Linux: `mkdir -p "${HOME}/.config/systemd/user" && cp deploy/agent/obsctl-agent.service "${HOME}/.config/systemd/user/" && systemctl --user import-environment OBS_WEBSOCKET_PASSWORD && systemctl --user daemon-reload && systemctl --user enable --now obsctl-agent`
9. macOS: `launchctl setenv OBS_WEBSOCKET_PASSWORD "$OBS_WEBSOCKET_PASSWORD" && cp deploy/agent/com.worxbend.obsctl.agent.plist "${HOME}/Library/LaunchAgents/" && launchctl bootstrap "gui/${UID}" "${HOME}/Library/LaunchAgents/com.worxbend.obsctl.agent.plist"`

## Clients

Today the five clients dial `ws://<public-ip>:4455` with the gateway password. They do not send a client certificate. That is phase 6. Do not claim they do.
The variable they read holds the gateway password, not the OBS password.

1. obsctl. On Linux and on macOS edit `$HOME/.config/obsctl/config.yml`. obsctl does not read `XDG_CONFIG_HOME`. `OBSCTL_CONFIG` or `--config` selects another file. Set `connection.host` to the public IPv4 and `connection.port` to `4455`. Leave `connection.password_env` as the variable name.
2. obsctl-rs. On Linux edit `$XDG_CONFIG_HOME/obsctl/config.yml` when `XDG_CONFIG_HOME` is an absolute path, otherwise `$HOME/.config/obsctl/config.yml`. On macOS edit `$HOME/Library/Application Support/obsctl/config.yml`. That is not the obsctl file. Set `connection.host` to the public IPv4 and `connection.port` to `4455`. `--config`, or an absolute `OBSCTL_CONFIG` that is not a symlink, selects another file.
3. obs-stats. Edit `~/.config/obs-stats/config.yml` (macOS: `~/Library/Application Support/obs-stats/config.yml`). Set `connection.host` and `connection.port: 4455`. Leave `connection.tls` unset (`false`). Do not pass `--tls`.
4. SceneDeck. Edit `$XDG_CONFIG_HOME/scenedeck/config.json`, or `~/.config/scenedeck/config.json`. Set `obs.host`, `obs.port`, each `connections[].obs.host`, each `connections[].obs.port`, and `legacy_registry_endpoint` to `<public IPv4>:4455`. The password the app stores for that connection is the gateway password. It is not a field in this file.
5. SceneDeck Android. This repository has no file for that connection. In the app, set host to the public IPv4, port to `4455`, and `Password (optional)` to the gateway password. The AndroidKeyStore key is created with no user password.

A TLS client that does have a certificate:

1. On that client: `read -r -s OBSCTL_PKCS12_PASSWORD` then `export OBSCTL_PKCS12_PASSWORD`
2. `deploy/certs/new-cert.sh client <name> <output-directory>`
3. `umask 077 && printf '%s\n' "$OBSCTL_PKCS12_PASSWORD" > <output-directory>/<name>.p12.pass && chmod 600 <output-directory>/<name>.p12.pass && unset OBSCTL_PKCS12_PASSWORD`
4. `scp <output-directory>/<name>.crt <oci-user>@<oci-host>:<OBSCTL_CONFIG_DIR>/<name>.crt`
5. `docker compose --file deploy/compose.yaml exec -T relay obsctl-relay cert add --client <name> "/etc/obsctl/<name>.crt" --config /etc/obsctl/relay.yml`
6. `rm -f -- "$OBSCTL_CONFIG_DIR/<name>.crt"`
7. Edit the TLS client's configuration: URL `wss://<public-ip>:443`, certificate `<output-directory>/<name>.p12`, password file `<output-directory>/<name>.p12.pass`, gateway password, pin the relay `sha256:` line from [First start](#first-start) step 3.

## Rotation

Commands run on the OCI host unless the step says OBS host. `docker compose exec` uses the exports at the top.

### 1. A client certificate

1. On the client host: `read -r -s OBSCTL_PKCS12_PASSWORD` then `export OBSCTL_PKCS12_PASSWORD`
2. `deploy/certs/new-cert.sh client <file-name> <output-directory>`
3. `umask 077 && printf '%s\n' "$OBSCTL_PKCS12_PASSWORD" > <output-directory>/<file-name>.p12.pass && chmod 600 <output-directory>/<file-name>.p12.pass && unset OBSCTL_PKCS12_PASSWORD`
4. `scp <output-directory>/<file-name>.crt <oci-user>@<oci-host>:<OBSCTL_CONFIG_DIR>/<file-name>.crt`
5. `docker compose --file deploy/compose.yaml exec -T relay obsctl-relay cert add --client <client-name> "/etc/obsctl/<file-name>.crt" --config /etc/obsctl/relay.yml`
6. `rm -f -- "$OBSCTL_CONFIG_DIR/<file-name>.crt"`
7. Edit the TLS client's identity path to `<output-directory>/<file-name>.p12` and its password file to `<output-directory>/<file-name>.p12.pass`. The five `ws://` clients have no certificate to switch.
8. `docker compose --file deploy/compose.yaml exec -T relay obsctl-relay cert list --config /etc/obsctl/relay.yml`
9. `docker compose --file deploy/compose.yaml exec -T relay obsctl-relay cert remove <old fingerprint> --config /etc/obsctl/relay.yml`

### 2. Cut off a client

1. `docker compose --file deploy/compose.yaml exec -T relay obsctl-relay cert list --config /etc/obsctl/relay.yml`
2. `docker compose --file deploy/compose.yaml exec -T relay obsctl-relay cert remove <fingerprint> --config /etc/obsctl/relay.yml`. Sessions that presented that fingerprint close with 4011 within 5 s. A new attempt gets 403.

### 3. The agent certificate

1. On the OBS host: `read -r -s OBSCTL_PKCS12_PASSWORD` then `export OBSCTL_PKCS12_PASSWORD`
2. `deploy/certs/new-cert.sh agent <name> "${HOME}/.config/obsctl-agent"`
3. `umask 077 && printf '%s\n' "$OBSCTL_PKCS12_PASSWORD" > "${HOME}/.config/obsctl-agent/<name>.p12.pass" && chmod 600 "${HOME}/.config/obsctl-agent/<name>.p12.pass" && unset OBSCTL_PKCS12_PASSWORD`
4. `scp "${HOME}/.config/obsctl-agent/<name>.crt" <oci-user>@<oci-host>:<OBSCTL_CONFIG_DIR>/<name>.crt`
5. `docker compose --file deploy/compose.yaml exec -T relay obsctl-relay cert add --agent "/etc/obsctl/<name>.crt" --config /etc/obsctl/relay.yml`
6. `rm -f -- "$OBSCTL_CONFIG_DIR/<name>.crt"`
7. On the OBS host, edit `"${HOME}/.config/obsctl-agent/config.yml"`: `identity.file` is `<name>.p12` and `identity.password_file` is `<name>.p12.pass`.
8. Linux: `systemctl --user restart obsctl-agent`
9. macOS: `launchctl kickstart -k "gui/${UID}/com.worxbend.obsctl.agent"`
10. `docker compose --file deploy/compose.yaml exec -T relay obsctl-relay cert list --config /etc/obsctl/relay.yml`
11. `docker compose --file deploy/compose.yaml exec -T relay obsctl-relay cert remove <old fingerprint> --config /etc/obsctl/relay.yml`

### 4. The relay certificate, planned

1. `OBSCTL_CONFIG_DIR="$OBSCTL_CONFIG_DIR" OBSCTL_CERTS_DIR="$OBSCTL_CERTS_DIR" deploy/rotate-gateway-cert.sh "$OBSCTL_PUBLIC_IPV4"`. The script sets `OBSCTL_RELAY_UID` and `OBSCTL_RELAY_GID` from `id`. It waits up to 60 s for a log line `trust_ack pins=<list>`. If that line is missing it exits 1 with `trust_ack did not arrive; edge certificate was not changed` and does not change the edge files. Stop there. Success prints only the new fingerprint on stdout. The reload closes open sessions with 1001. The agent reconnects by itself. Clients reconnect as they do after any drop.
2. Edit each TLS client's pin to the fingerprint on stdout.

### 5. The relay certificate, after a key leak

Do not run `deploy/rotate-gateway-cert.sh`. That script waits for `trust_ack` from a `TrustUpdate`. A `TrustUpdate` over the leaked key is not trusted. The agent stays offline until `obsctl-agent trust --replace`.

1. `read -r -s OBSCTL_PKCS12_PASSWORD` then `export OBSCTL_PKCS12_PASSWORD`
2. `work="$(mktemp -d)"`
3. `deploy/certs/new-cert.sh relay relay "$work" "$OBSCTL_PUBLIC_IPV4"`
4. `unset OBSCTL_PKCS12_PASSWORD`
5. `docker run --rm --network none --volume "$work/relay.crt:/certificate.crt:ro" obsctl-relay:local fingerprint /certificate.crt`
6. Edit each TLS client's pin to the `sha256:` line from step 5.
7. `install -m 644 -- "$work/relay.crt" "$OBSCTL_CERTS_DIR/relay.crt.next" && mv -f -- "$OBSCTL_CERTS_DIR/relay.crt.next" "$OBSCTL_CERTS_DIR/relay.crt"`
8. `install -m 600 -- "$work/relay.key" "$OBSCTL_CERTS_DIR/relay.key.next" && mv -f -- "$OBSCTL_CERTS_DIR/relay.key.next" "$OBSCTL_CERTS_DIR/relay.key"`
9. `docker compose --file deploy/compose.yaml kill --signal USR1 edge`. The reload closes open sessions with 1001. The agent stays offline. Its pin set still names the old certificate.
10. `install -m 644 -- "$work/relay.crt" "$OBSCTL_CONFIG_DIR/gateway-next.crt"`
11. `docker compose --file deploy/compose.yaml exec -T relay obsctl-relay cert add --gateway /etc/obsctl/gateway-next.crt --config /etc/obsctl/relay.yml`
12. `rm -f -- "$OBSCTL_CONFIG_DIR/gateway-next.crt"`
13. `rm -rf -- "$work"`
14. On the OBS host, with `OBS_WEBSOCKET_PASSWORD` already set and not printed: `"${HOME}/.local/bin/obsctl-agent" trust --replace <new fingerprint> --config "${HOME}/.config/obsctl-agent/config.yml"`
15. `docker compose --file deploy/compose.yaml exec -T relay obsctl-relay cert remove <old fingerprint> --config /etc/obsctl/relay.yml`

### 6. The gateway password

1. `read -r -s OBSCTL_GATEWAY_PASSWORD` (16 characters or more)
2. `umask 077 && printf '%s\n' "$OBSCTL_GATEWAY_PASSWORD" > "$OBSCTL_CONFIG_DIR/gateway_password" && chmod 600 "$OBSCTL_CONFIG_DIR/gateway_password" && unset OBSCTL_GATEWAY_PASSWORD`. New connections need the new password. Open sessions stay. Do not restart the relay.

## Upgrading

Do not publish an image tag. T4.5 is not done.

1. `./mill --no-daemon relay.imageBinary`
2. `docker build --file deploy/relay/Dockerfile --build-context binary=out/relay/imageBinary.dest --tag obsctl-relay:local deploy/relay`
3. `docker compose --file deploy/compose.yaml up -d --force-recreate --wait --wait-timeout 180`

On the OBS host, replace the agent binary. Do not publish a tag.

1. `./mill agent.nativeImage`
2. `install -m 0755 out/agent/nativeImage.dest/native-executable "${HOME}/.local/bin/obsctl-agent"`
3. Linux: `systemctl --user restart obsctl-agent`
4. macOS: `launchctl kickstart -k "gui/${UID}/com.worxbend.obsctl.agent"`

## Pin check

No update tool covers these pins. Read them. Do not change them in this check.

1. `grep -nE 'mill-version:|mill-jvm-version:|^  val jvm |^  val graalVm ' build.mill`
2. `grep -nE 'Script Version:|DEFAULT_MILL_VERSION=' mill`

`build.mill` holds `mill-version`, `mill-jvm-version`, `Versions.jvm` (JDK) and `Versions.graalVm` (GraalVM). The agent image uses `Versions.graalVm`. The `./mill` launcher holds `DEFAULT_MILL_VERSION`.
