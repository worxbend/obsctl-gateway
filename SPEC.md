# Spec: obsctl-gateway

[GOALS.md](GOALS.md) says why. [PLANS.md](PLANS.md) lists the tasks, how agents work them, and whether the
owner has approved this design. Section numbers here are stable: tasks cite them.

## 1. Objective

Relay obs-websocket 5.x sessions between several clients and one OBS Studio on a private network, so
that a client needs only a host, a port and a password, and every connection between the parts is tied
to a predefined, pinned certificate.

```
clients ──ws (password)──────────────▶┐
clients ──wss (certificate+password)─▶│ edge ─▶ relay ◀─ edge ◀──wss (certificate)── agent ──ws──▶ OBS
```

## 2. Requirements

Confirmed by the owner on 2026-11-28. These are fixed; changing one needs the owner.

1. One relay serves one OBS host (one agent) and several OBSCTL clients at the same time.
2. No user accounts, no sign-in, no identity service, no API server, no web UI, no database.
3. Trust rests on predefined certificates. The relay expects known certificates from its callers; callers pin the relay's certificate. There must be a quick way to rotate them.
4. Clients are served over `ws://` with a password and over `wss://` with a client certificate and the password.
5. The relay runs on an OCI compute instance: arm64, 24 GB, public IP address, no domain, self-signed certificate.
6. The agent runs on Linux x86_64 and macOS arm64.
7. Scala 3 with Uni; Mill multi-module build with a Scala DSL root and one `package.mill` or `package.mill.yaml` per module; root package `com.worxbend.obsctl`.
8. Always the latest stable version of every library, the JDK and GraalVM.
9. Public repository, MIT licence, a designed README and a GitHub Pages microsite.
10. The code follows dependency injection, object-oriented design patterns and clean-code rules.

Withdrawn the same day and no longer part of the design: several users with an identity service, an
API server with a command-line client, an admin UI built from micro-frontends, PostgreSQL, and one port
pair per profile.

Assumptions: design choices the owner did not state. Say so if one is wrong.

- A1. All clients share one gateway password; a client is told apart only by its certificate.
- A2. The operator creates certificates with the provided helper script (OpenSSL). The relay and agent never create keys.
- A3. The relay stays a JVM service in a container; only the agent is a native binary.
- A4. TLS ends at Caddy, and the relay trusts the fingerprint Caddy passes on (D6).
- A5. The relay may replace the agent's pin set over the tunnel (D8).
- A6. The real clients get `wss://` only in plan phase 6, after the first release.
- A7. The root package is `com.worxbend.obsctl`; the owner gave the `com.worxbend` prefix.
- A8. Not requested but included: the address allow-list, the `cert` commands that edit the file, and the decision records.

## 3. Research findings

Sources: the client repositories, the obs-websocket protocol document, and the Uni documentation and
source (`wvlet/uni` at `3ed052d`), all read on 2026-11-28. "Spike" means it was run on the owner's machine.

| Id | Finding | Consequence |
| --- | --- | --- |
| F1 | obsctl, obsctl-rs, obs-stats, SceneDeck and SceneDeck Android dial only `ws://host:port/`. No TLS, path, query or custom header. | On `ws://` the password is the only credential. Certificates on the client side need work in the client repositories (plan phase 6). |
| F2 | The Rust clients and macropad-obs fail the upgrade if the server returns a `Sec-WebSocket-Protocol` they did not request. SceneDeck Android requests `obswebsocket.json`. | Never send the header unrequested. Whether Android accepts a missing echo needs a spike (R2). |
| F3 | obs-stats and SceneDeck Android require `negotiatedRpcVersion == 1`. SceneDeck requires a semver `obsWebSocketVersion` and then gates on `GetVersion` (OBS >= 30.2, obs-websocket ^5.5). | Hello carries the real OBS versions; `GetVersion` is answered by real OBS. |
| F4 | Request ids differ per client (decimal counter, UUID, fixed strings such as `obs-stats-poll`) and collide across clients. obs-stats uses RequestBatch; macropad-obs uses Reidentify. | One OBS connection per client session; frames pass through unchanged. |
| F5 | SceneDeck Android treats any clean close before Identified as a terminal authentication error. | When the agent or OBS is unavailable, refuse the HTTP upgrade (503) instead of accepting and closing. |
| F6 | obsctl and obsctl-rs retry forever, including after an authentication failure. | Lock out repeated failures per address. |
| F7 | obsctl waits 2.5 s for Hello and for Identified; obs-stats allows 3 s for the whole handshake; SceneDeck retires its socket after one 10 s request timeout. | Hello is sent at once from cached OBS status; opening the upstream session has a 2 s budget. |
| F8 | No client sends pings; obsctl and obs-stats do not detect half-open sockets. | The relay pings clients and the agent. |
| F9 | Every client subscribes to `InputVolumeMeters` (about 20 per second). The largest payloads are screenshots up to 2 MiB (SceneDeck Android). | Bounded buffering per session; message limit 4 MiB by default. |
| F10 | Uni WebSocket server: exact-path routes; a per-route filter can reject an upgrade; the handler gets the upgrade `Request`; close codes 1000–4999 work; no subprotocol echo; no TLS; no backpressure API. The built-in JVM server uses one virtual thread per connection and a blocking `send`. | TLS at a reverse proxy. A blocking send gives per-session backpressure on the relay's server sockets if each session has its own sockets (the client side differs: F19). |
| F11 | Uni's `WebSocketRelay` dials an upstream URL itself and cannot attach to a socket the server already accepted. | The session bridge is our own code. |
| F12 | Uni's Scala Native WebSocket client: `ws://` only, no DNS, 1 MB frames. | The agent is JVM code. Spike: a Uni WebSocket server and client ran as a 36 MB GraalVM native image with no extra configuration. |
| F13 | `com.worxbend::obs-websocket-client-protocol:0.3.0` (Maven Central, JVM) has `WireMessage`, `Protocol.decode/encode`, enums and a tested `Authentication.compute`. It has no server handshake and no published fake OBS. | Reuse it behind our own handshake types; write the server handshake and a fake OBS here. |
| F14 | Uni has no TLS and no certificate or crypto helpers. It reads YAML into case classes (`YAML.fromYaml`) and can edit a YAML document in place (`YAML.parseDocument`). Its client offers no way to set a trust store and, from its source, creates one shared HTTP client. | Caddy terminates TLS. Fingerprints, pinning and key loading use the JDK. The agent sets the JVM default `SSLContext` once, with a trust manager that reads the current pin set at every handshake (R6). |
| F15 | Spike: Mill 1.4.0 with Scala 3.10.1 on Temurin 27 and `-release:25` compiles and runs the Uni server and client; UniTest runs under Mill. The coursier JVM index has no GraalVM beyond the 25 line. | The build skeleton is verified. Bytecode stays at level 25 so the agent's native image can use the shared modules. |
| F16 | Spike: three Uni servers ran in one process on different ports; stopping one left the others serving. | The relay can run its two listeners in one process. |
| F17 | Spikes T0.3 and T0.7: Caddy can require a client certificate without verifying a chain and forwards `sha256:` plus its fingerprint in a header that replaces caller-sent values. With client authentication on, Caddy answers 421 to clients that dial an IP address unless `strict_sni_host insecure_off` is set. Uni's JVM client connects by IP with a PKCS#12 identity and a pin set installed through the default `SSLContext`; the trust manager must extend `X509ExtendedTrustManager`; Uni creates one shared HTTP client at its first connection. The same works in a GraalVM native image on Linux x86_64 with no extra flag. | The trust model of D5 and D6 works as designed. The agent installs the default `SSLContext` once, before its first connection, and changes pins inside the trust manager. macOS arm64, and refusing a removed pin when the server resumes TLS sessions, are still to be shown. |
| F18 | Spike T0.4: a Ktor client on OkHttp (SceneDeck Android's stack) connects although Uni does not echo the requested subprotocol. | The edge needs no subprotocol rule. |
| F19 | Spike T0.5: Uni's server ends a stalled write itself after `writeTimeoutMillis` (set only at start; default 30 s); the stalled peer sees the connection drop, not a close code. A `close` called while a `send` is blocked waits for that timeout. Uni's JVM client `send` never blocks: it queues up to 16 MiB and then aborts with 1013. | The relay sets the write timeout and closes a stalled session from a thread that may block. The agent bounds its own buffers; it cannot rely on a blocked send. |
| F20 | Spike T0.5: Uni's server ping closes a silent peer with 1011 about three ping intervals after the peer's last frame or pong. Uni's client sends a close on a missed pong but does not tell its handler. | Liveness of the tunnel uses our own heartbeat messages (4.3). Dead clients are found by Uni's ping within four intervals. |
| F21 | Spike T0.5: `YAML.fromYaml` ignores unknown keys. Editing a YAML document keeps comments but may change the layout of a list. A server bound to `127.0.0.1` answers 403 to another `Host`. Uni's own connection limit is set only at start. | The configuration loader checks keys itself. `max_sessions` is enforced in the upgrade filter. Behind the edge the relay binds `0.0.0.0`. |
| F22 | Spike T0.6: with the admin API off, Caddy reloads on `SIGUSR1` and then serves replaced certificate files to new handshakes; it does not watch the files. Every reload closes all open WebSockets on both doors: the client sees 1001, the relay sees the connection drop. | Replacing the relay certificate reconnects the agent and every client once (4.6). Certificate directories are mounted, not single files. |

## 4. Architecture

### 4.1 Components

| Component | Kind | Responsibility | Holds |
| --- | --- | --- | --- |
| **relay** | JVM service on the OCI instance | Accept clients and the agent; run the OBS handshake with clients; pair each client with an agent data channel; move frames; check fingerprints, password and limits. | Its configuration file. Live state only in memory. |
| **agent** | Native binary on the OBS host | Keep a control channel to the relay; on request open an OBS connection and a data channel and bridge them; report whether OBS is reachable. | Its configuration, its identity file, its pin set, the OBS password. |
| **edge** | Caddy on the OCI instance | Terminate TLS with the relay's certificate; require a client certificate; pass its fingerprint and the caller's address to the relay. | The relay's certificate and private key. |

There is nothing else: no API server, no database, no UI.

### 4.2 Client session flow

```
client                         relay                              agent                    OBS
  │ GET / Upgrade  (plain door, or TLS door with a client certificate)                       │
  │───────────────────────────▶│ TLS door: certificate registered? 403                       │
  │                            │ blocked address 403 · locked out 429                        │
  │                            │ agent or OBS down, or session limit 503                     │
  │◀──────── 101 ──────────────│                                     │                       │
  │◀─ Hello (real OBS versions, challenge + salt) ───────────────────│                       │
  │── Identify (authentication, rpcVersion, eventSubscriptions) ───▶ │                       │
  │                            │ verify password (4009 on failure)   │                       │
  │                            │── OpenSession ─────────────────────▶│── connect ───────────▶│
  │                            │                                     │◀─ Hello ──────────────│
  │                            │                                     │── Identify (OBS pw) ─▶│
  │                            │◀═ data channel ═════════════════════│◀─ Identified ─────────│
  │                            │◀─ SessionReady(negotiatedRpcVersion)│                       │
  │◀─ Identified ──────────────│                                     │                       │
  │◀══════════ frames passed through unchanged, both directions ═══════════════════════════▶│
```

Rules:

1. **Two doors.** The plain door serves `ws://` clients, who prove themselves with the password only. The TLS door serves `wss://` clients, who must present a certificate whose fingerprint is listed under `clients` and then also pass the password handshake. The plain door can be switched off.
2. **Refuse before upgrading.** The upgrade filter answers before the WebSocket exists: certificate missing or not registered 403 (TLS door); address not allowed 403; address locked out 429; agent offline, OBS unreachable or session limit reached 503 (F5); a request that offers only `obswebsocket.msgpack` 400 (a request that also offers `obswebsocket.json`, or offers nothing, is accepted, and no subprotocol header is returned). Lockout and the address allow-list apply to the client route only, never to the agent routes.
3. **Hello at once.** `obsStudioVersion`, `obsWebSocketVersion` and `rpcVersion` come from the agent's last OBS status report (F3, F7). The challenge is new for every connection.
4. **Identify.** Before Identified the client may send exactly one Identify. The codes are the ones OBS itself uses: a frame that is not a JSON object closes with 4002; an `op` that is missing or not an integer closes with 4006; a missing `d` closes with 4003 and a `d` that is not an object with 4004; an `op` other than 1 closes with 4007; a missing `rpcVersion` closes with 4003; a field of the wrong type closes with 4004; an `rpcVersion` other than 1 closes with 4010; a wrong `authentication` closes with 4009, and only that counts toward lockout. No Identify within the timeout closes with 1008. `authentication` may be absent, `null` or a string; `eventSubscriptions` may be absent. The password is checked before `rpcVersion`, as OBS does. A frame that arrives after Identify and before Identified is judged the same way (a second Identify closes with 4008, any other well-formed frame with 4007), and the upstream session being opened is ended.
5. **OBS only after authentication.** The upstream OBS session is opened only for an authenticated client. The agent identifies to OBS with the client's `rpcVersion` and `eventSubscriptions` and the OBS password it holds.
6. **Opaque after Identified.** The relay and the agent do not parse later frames. Request ids, batches, Reidentify, `eventIntent` and status codes pass byte-for-byte (F4). The one exception: a binary frame from a client closes its session with 4002 at any time, as OBS does on a JSON session; the data channel carries text only.
7. **One session, one OBS connection, one data channel.** A slow consumer blocks only its own session; a session that exceeds its buffer limit, or whose write stalls for `write_timeout_ms`, is ended with 1013 (a peer that has stopped reading sees only the connection drop, F19), and a message over the size limit closes its session with 1009. A session counts toward `max_sessions` from the 101 response until its socket closes; it is pending until Identified.
8. **Closing.** An OBS close code is forwarded to the client unchanged; an OBS connection lost without a close frame closes the client with 1012 (4.3 rule 9 says how the code reaches the relay). A client close ends the OBS connection. Loss of the agent's control channel and a relay shutdown close all sessions with 1012; switching the plain door off closes its sessions with 1012. Removing a client's certificate closes that client's sessions with 4011 within 5 s. Removing the agent's certificate closes its control and data channels with 1008 and all client sessions with 1012 within 5 s. The relay uses 4009, 4010 and 4011 only with their protocol meaning.
9. **Late failure.** If the upstream session cannot be opened within the budget after a successful Identify, the client is closed with 1011. Rule 2 makes this rare.

### 4.3 Agent tunnel

The agent makes outbound `wss://` connections to the TLS door and presents its certificate. The relay
accepts the agent routes only on the TLS door and only when the fingerprint is listed under `agent`.
A client certificate cannot open an agent route, and the agent certificate cannot open a client session.

| Channel | Path | Extra | Content |
| --- | --- | --- | --- |
| Control | `/agent/v1/control` | — | Small JSON control messages (below) and WebSocket pings. One at a time: a new control channel replaces the old one. |
| Data | `/agent/v1/data` | Header `X-Obsctl-Session: <sessionId>`; accepted only while that session is waiting for its channel | Raw OBS frames for one session. Text frames only. Close codes carry through. |

Control messages, protocol version 1:

| Direction | Message | Fields |
| --- | --- | --- |
| agent → relay | `AgentHello` | `protocolVersion`, `agentVersion`, `obs: ObsStatus` |
| agent → relay | `ObsStatusChanged` | `obs: ObsStatus` (`reachable`, `obsStudioVersion`, `obsWebSocketVersion`, `rpcVersion`) |
| agent → relay | `SessionReady` | `sessionId`, `negotiatedRpcVersion` |
| agent → relay | `SessionEnded` | `sessionId`, `code` (the close code OBS sent; absent when the OBS connection dropped without one), `reason` |
| agent → relay | `SessionFailed` | `sessionId`, `reason` (`ObsUnreachable`, `ObsAuthFailed`, `ObsRejected`, `Timeout`, `Internal`) |
| agent → relay | `TrustAck` | `gatewayCertificates` (the pin set the agent now holds) |
| agent → relay | `Heartbeat` | — |
| relay → agent | `Welcome` | `limits`, `gatewayCertificates` |
| relay → agent | `OpenSession` | `sessionId` (128 random bits), `rpcVersion`, `eventSubscriptions` (optional; a 64-bit integer, as in Identify) |
| relay → agent | `CancelSession` | `sessionId` |
| relay → agent | `TrustUpdate` | `gatewayCertificates` (the complete pin set the agent must hold) |
| relay → agent | `HeartbeatAck` | — |
| relay → agent | `Shutdown` | `reason` (`Draining`) |

An absent optional field may be written as `null` or left out; a reader treats both as absent. `Welcome.limits`
carries `pingIntervalMs`, `sessionOpenTimeoutMs` and `maxMessageBytes`, taken from the relay's `limits`; each must
be positive.

Rules both sides rely on:

1. The agent consumes OBS's `Hello` and `Identified`; it never forwards them.
2. The agent opens the data channel first, then sends `SessionReady`.
3. The relay sends its own `Identified` to the client before any frame from the data channel; frames that arrive earlier wait in the session's buffer.
4. If the client's Identify has no `eventSubscriptions`, `OpenSession` has none and the agent's Identify to OBS has none.
5. At connect the agent probes OBS once, so that `AgentHello.obs` is filled.
6. The agent applies a pin set from `Welcome` or `TrustUpdate` only if it is not empty and contains the fingerprint of the certificate on the connection that delivered it. Otherwise it keeps its own set, logs the refusal, and answers `TrustAck` with the set it holds.
7. Liveness of the control channel is ours, not Uni's (F20). The agent sends `Heartbeat` every `ping_interval_ms` (it learns the value from `Welcome.limits`) and the relay answers `HeartbeatAck`. After three intervals without an answer the agent treats the relay as lost, closes its channels and reconnects. After three intervals without a `Heartbeat` the relay treats the agent as lost and closes its sessions with 1012.
8. The relay answers `AgentHello` with `Welcome`; the agent counts as online from then on. A control frame the relay cannot read, a binary frame, a message before `AgentHello`, and an `AgentHello` with another `protocolVersion` close the channel with 1002. A control channel replaced by a newer one is closed with 1000. Where the agent has to refuse a frame, it closes with 1008, because the JDK WebSocket client cannot send 1002 or 1003.
9. When the OBS connection of a paired session ends, the agent sends `SessionEnded` with OBS's close code and then closes the data channel. The relay closes the client with that code, or with 1012 when there is none. The code travels in the message because the agent's WebSocket client can send only a few close codes itself. A data channel that closes without a `SessionEnded` closes the client with 1012. If OBS closes after its Identified but before `SessionReady`, the agent sends `SessionFailed(ObsUnreachable)` and closes the data channel if it was open.
10. The data route answers before the upgrade: 403 when the fingerprint is not the agent's (checked first, so that session ids cannot be probed), 400 for a missing, repeated or malformed `X-Obsctl-Session`, 404 when no session with that id is waiting for its channel.

One data channel per session, not one multiplexed socket: Uni's server writes are blocking and have no
backpressure API (F10), so separate sockets give per-session TCP backpressure and no head-of-line
blocking, at the cost of one TLS handshake per session.

The agent keeps one light monitor connection to OBS to know whether OBS is reachable and which versions
it runs, and reports changes. It reconnects to the relay and to OBS with capped exponential backoff and
jitter.

### 4.4 Doors, TLS and trust

| Door | Public address | Edge | Relay listener | Serves |
| --- | --- | --- | --- | --- |
| Plain | `ws://<ip>:4455/` | Forwards as is, adds the caller's address | Plain listener (internal port 8455) | Clients: password |
| TLS | `wss://<ip>:443/` | Terminates TLS, requires a client certificate, adds its fingerprint and the caller's address | TLS-side listener (internal port 8443) | Clients at `/`: certificate and password. Agent at `/agent/v1/*`: certificate |

- **Fingerprint.** SHA-256 over the DER certificate. Canonical text: `sha256:` followed by 64 lower-case hex digits. Files and commands also accept upper case and `:` separators and normalise them.
- **Certificate header.** The edge does not judge certificates. It requires one, which proves the caller holds the private key, and sets `X-Obsctl-Client-Cert` to the canonical fingerprint, replacing any value the caller sent. On the TLS-side listener the relay requires exactly one value of that form; anything else is 403. The relay decides by its lists.
- **Address header.** On both doors the edge sets `X-Obsctl-Client-Addr` to the caller's IP address, replacing any value the caller sent, and removes `X-Forwarded-For`. Lockout and the allow-list use it. Without the header the caller is keyed as `direct`, and is refused with 403 when `allowed_addresses` is not empty.
- Both relay listeners are reachable only from the edge, on the private container network. The plain listener never reads the certificate header and has no agent routes. The relay does not check the `Host` header, because the edge passes on the public address the caller used (F21).
- A fingerprint has exactly one holder: the relay (`gateway_certificates`), the agent, or one named client. A fingerprint listed for two holders, and two clients with the same name, are configuration errors.
- **Health.** `GET /healthz` on the TLS-side listener needs no fingerprint and answers 200 while every enabled listener is up. The edge answers `/healthz` with 404 on both doors and never forwards it.
- **Edge settings found by the spikes (F17, F22).** The TLS door sets `strict_sni_host insecure_off`, because clients dial an IP address and send no server name. The edge runs with its admin API off, reloads on `SIGUSR1`, and has the certificate directory mounted, not single files.

Who pins what:

| Party | Presents | Accepts only |
| --- | --- | --- |
| Relay (through the edge) | The relay certificate | Fingerprints in `agent.certificates` and `clients[].certificates` |
| Agent | Its certificate, from its identity file | Fingerprints in its pin set |
| TLS client | Its certificate | The relay fingerprints it was configured with |

Every list is a set, so the old and the new certificate can both be valid while one is being replaced.

### 4.5 Configuration

Relay, `relay.yml`:

```yaml
listen:
  host: 127.0.0.1                        # the Compose file sets 0.0.0.0 on the private network
  plain: { port: 8455, enabled: true }   # false switches ws:// off
  tls:   { port: 8443 }
password_file: /run/secrets/gateway_password
gateway_certificates:                    # the relay's own certificate; sent to the agent as its pin set
  - sha256:3f9a…
agent:
  certificates: [ "sha256:77c1…" ]
clients:
  - name: laptop
    certificates: [ "sha256:b21e…" ]
allowed_addresses: []                    # CIDR list for clients; empty allows every address
limits:
  max_sessions: 16
  max_pending_handshakes: 32
  max_message_bytes: 4194304
  identify_timeout_ms: 5000
  session_open_timeout_ms: 2000
  ping_interval_ms: 5000
  write_timeout_ms: 5000
  shutdown_timeout_ms: 5000
lockout: { failures: 5, window_s: 60, duration_s: 60 }
```

Agent, `config.yml`:

```yaml
gateway:
  host: 203.0.113.10
  port: 443
  certificates: [ "sha256:3f9a…" ]       # first pin set; used until the agent has stored one of its own
identity:
  file: agent.p12                        # the agent's certificate and private key (PKCS#12)
  password_file: agent.p12.pass
obs:
  url: ws://127.0.0.1:4455
  password_env: OBS_WEBSOCKET_PASSWORD
```

- The digests in the two examples are shortened; a real one has 64 hex digits. In `relay.yml`, `password_file`, `gateway_certificates`, `agent.certificates` and `clients` have no default (`clients` may be an empty list); every other key has the default shown. In the agent's `config.yml`, `gateway.host`, `gateway.certificates`, `identity.file`, `identity.password_file` and `obs.password_env` have no default; `gateway.port` defaults to 443 and `obs.url` to `ws://127.0.0.1:4455`.
- Unknown keys and missing required keys are errors that name the key. `YAML.fromYaml` does not report unknown keys (F21), so the loader compares the parsed document with the configuration type itself. Relative paths resolve against the directory of the configuration file.
- **Password file.** One trailing newline is stripped. A password shorter than 16 characters fails `check`, because a `ws://` handshake seen on the path allows offline guessing.
- **Live reload.** The relay compares a content hash of `relay.yml` and the password file every second. A change is validated and then applied as a whole within 5 seconds, without a restart. An invalid file is rejected with a logged reason and the running configuration stays. Restart-only keys: `listen.host`, the two ports, `limits.max_message_bytes`, `limits.ping_interval_ms` and `limits.write_timeout_ms`; a change to one is logged as needing a restart. Setting `listen.plain.enabled: false` stops the plain listener and closes its sessions. The `cert` commands write a temporary file and rename it, so the Compose file mounts the configuration directory, not the single file.
- **Agent pin set.** The agent keeps the pin set it currently trusts in `trust.yml` beside its configuration, mode 0600, written by temporary file and rename. `gateway.certificates` only seeds it: when `trust.yml` exists it wins, and the agent logs a warning if the two differ. A `TrustUpdate` (rule 6 of 4.3) or the `trust` command replaces it. A running agent picks up a changed `trust.yml` within 5 seconds, and every TLS handshake checks the set as it is at that moment.

Commands:

| Binary | Command | Does |
| --- | --- | --- |
| `obsctl-relay` | `run --config relay.yml` | Runs the relay. |
| | `check --config relay.yml` | Validates the file and prints what would be applied. |
| | `fingerprint <cert.pem>` | Prints the fingerprint and expiry date of a certificate. |
| | `cert list --config relay.yml` | Lists registered fingerprints by role and name. |
| | `cert add --client NAME \| --agent \| --gateway <cert.pem> --config relay.yml` | Adds a fingerprint to the file, keeping comments; the layout of the edited list may change. |
| | `cert remove <fingerprint> --config relay.yml` | Removes it. |
| `obsctl-agent` | `run --config config.yml` | Runs the agent. |
| | `trust [--replace] <fingerprint> --config config.yml` | Adds a relay fingerprint to the agent's pin set, or replaces the set. |

### 4.6 Rotation

Each procedure works because every trust list is a set and the relay reloads its file live.

| What | Steps | Effect |
| --- | --- | --- |
| A client certificate | Create the new certificate. `cert add --client NAME new.pem`. Switch the client to it. `cert remove <old>`. | No downtime. |
| Cut off a client | `cert remove <fingerprint>`. | Its sessions close with 4011 within 5 s; new attempts get 403. |
| The agent certificate | Create it on the OBS host. `cert add --agent new.pem`. Point the agent at the new identity file and restart it. `cert remove <old>`. | One agent reconnect. |
| The relay certificate, planned | Create it. `cert add --gateway new.pem`: the relay sends the agent a `TrustUpdate` and logs the `TrustAck` as one line, `trust_ack pins=<list>`. Give TLS clients the new fingerprint. Replace the edge's certificate files and reload the edge. `cert remove <old>`. | The reload closes every open session and the agent tunnel once (F22). The agent reconnects by itself; clients see 1001 and reconnect as they do after any drop. |
| The relay certificate, after a key leak | As above, at once, but re-pin the agent by hand with `obsctl-agent trust --replace <new>`: a `TrustUpdate` sent over a channel protected by the leaked key cannot be trusted. | The agent is offline until re-pinned. |
| The gateway password | Write the new password file. | New connections need the new password; open sessions stay. |

`deploy/certs/new-cert.sh` creates a key and self-signed certificate (and a PKCS#12 file) for any of the
three roles; for the relay it adds the IP address as subject alternative name.
`deploy/rotate-gateway-cert.sh` runs the planned relay rotation end to end; it waits up to 60 seconds for
the `trust_ack` line and stops before touching the edge if the line does not appear.

### 4.7 Code structure and patterns

The relay and the agent each follow ports and adapters inside one Mill module:

```
com.worxbend.obsctl.<relay|agent>
  domain        entities, value objects, error enums, ports (traits)
  application   use cases; depend on ports only
  adapter       WebSocket handlers, configuration file, OBS and tunnel clients
  Main          Launcher commands -> configuration -> Design (composition root) -> run
```

| Concern | Approach |
| --- | --- |
| Dependency injection | Uni `Design` is the only composition root; constructor injection; lifecycle hooks start and stop listeners. Tests override bindings. |
| Session handshake | An explicit state machine (`AwaitingIdentify → Opening → Releasing → Relaying → Closed`; `Releasing` is the moment Identified and the held frames go out) as a sealed ADT, pure and unit-tested without sockets. |
| Expected errors | `Either` with error enums in domain and application code, mapped once at the edge of the module to an HTTP status or a close code. |
| Protocol library | Wrapped in `protocol.obs` (anti-corruption layer). In main sources no other module imports `com.worxbend.obs.websocket.client` types; tests in `testkit` and `e2e` may use the client library. |
| Configuration | An immutable snapshot value. Reload builds a new snapshot and swaps it; components read the current snapshot through a port. |
| Trust decisions | One `TrustRegistry` built from the snapshot answers "which role, if any, has this fingerprint". Handlers never compare fingerprints themselves. |
| Resilience | Bounded queues; a slow connection is closed, never buffered without limit. The relay closes a stalled session from its own virtual thread, because `close` can wait for the write timeout (F19). The agent bounds what it queues towards the relay and OBS. Uni `Retry` for the agent's reconnects. |
| Secrets | `Sensitive[A]` redacts in `toString`; passwords and private keys never reach logs, errors or frames. |

## 5. Security

| Topic | Requirement |
| --- | --- |
| Password | Standard OBS challenge. The relay reads the password from a file readable only by its user (at least 16 characters), derives `base64(sha256(password + salt))` with a salt created at load, and keeps only that. The challenge is 32 random bytes per connection. Comparison is constant-time. Reference vector, computed independently from the protocol's formula: password `supersecretpassword`, salt `lM1GncleQOaCu9lT1yeUZhFYnqhsLLP1G5lAGo3ixaI=` and challenge `+IxH4CnCiqpX1rM9scsNynZzbOe4KhDeYcTNS3PDaeY=` give secret `H1IfVz1pSREUQzbFTVnX/Tyb+gMhMik5x7yUBCY0PTs=` and authentication `1Ct943GAT+6YQUUX47Ia/ncufilbe6+oD6lY+5kaCu4=`. |
| Client certificates | TLS door only. The fingerprint must be listed under `clients`; otherwise 403 before the upgrade. The password is required as well. |
| Agent certificate | The agent routes exist only on the TLS door and require a fingerprint listed under `agent`. |
| Relay certificate | Self-signed, with the IP address as subject alternative name. The agent and TLS clients accept only pinned fingerprints and refuse anything else. |
| Private keys | The relay's key is readable only by the edge. The agent's identity file and its password file are `0600`. Our code never creates or prints a key. |
| Fingerprint header | Only the edge can reach the relay's listeners. The edge always overwrites the header. The plain listener ignores it. A missing header on the TLS-side listener is a refusal, never a pass. |
| Lockout | 5 closes with 4009 for one address within 60 s refuse further client upgrades from it with 429 for 60 s. Both doors; never the agent routes. Configurable. |
| Address allow-list | Optional CIDR list for clients, checked before the upgrade. |
| OBS password | Stays on the OBS host, read by the agent from `OBS_WEBSOCKET_PASSWORD` (as the client family does) or a file. Never sent to the relay. |
| Plain `ws://` | Offered because today's clients have no TLS. The password is not exposed (challenge-response), but traffic can be read and altered on the path. Mitigations: lockout, allow-list, and switching the plain door off once the clients use `wss://`. |
| Limits | 4 MiB per message; 16 sessions; 32 pending handshakes; Identify within 5 s. All under `limits`. |
| Logging | No passwords, keys or frame contents. Fingerprints and client names may be logged. Refusals and authentication failures are logged with the caller's address. |

## 6. Tech stack

| Area | Choice | Verified |
| --- | --- | --- |
| Language | Scala 3 | Spike |
| Build | Mill with the `./mill` launcher, root `build.mill` plus one `package.mill` or `package.mill.yaml` per module | Spike |
| JDK | The newest Temurin, downloaded by Mill, for the build and the relay. Bytecode and API level 25 (`-release:25`) while the newest GraalVM is 25 | Spike |
| Library | Uni from `https://repo.wvlet.org/maven2`; Maven Central lags behind | Spike |
| Agent binary | GraalVM Community native image through Mill's `NativeImageModule`; Linux x86_64 and macOS arm64, each built on its own platform | Spike on Linux x86_64 |
| Edge | Caddy | Not yet |
| Deployment | Docker Compose on linux/arm64; the relay image is also built for linux/amd64 | Not yet |
| Tests | UniTest | Spike |
| Updates | Automated dependency update pull requests | Not yet |

Version numbers live in one place, `Versions` in `build.mill` (and the image tags under `deploy/`), so that
update pull requests keep them true. They follow requirement 8: look up the current stable release before
pinning anything.

Dependencies an agent may add without asking:

| Dependency | Where |
| --- | --- |
| `org.wvlet.uni::uni`, `org.wvlet.uni::uni-test` | Everywhere (already wired) |
| `com.worxbend::obs-websocket-client-protocol` | `protocol.obs` only |
| `com.worxbend::obs-websocket-client-sttp` | Tests in `testkit` and `e2e` |
| `org.testcontainers:testcontainers` | Tests in `e2e` |

Anything else is an "ask first" (section 11). Throwaway code under `spikes/` may use what it needs.

## 7. Commands

```sh
./mill __.compile                                              # compile every module
./mill __.test                                                 # all tests
./mill relay.test                                              # one module
./mill relay.test.testOnly 'com.worxbend.obsctl.relay.*'       # one package or suite
./mill relay.run run --config relay.yml                        # run the relay (also agent.run)
./mill agent.nativeImage                                       # build the agent binary
./mill mill.scalalib.scalafmt/checkFormatAll                   # format check
./mill mill.scalalib.scalafmt/                                 # reformat
./mill resolve __                                              # list modules and tasks
```

The three gates every change must pass are the first two commands and the format check.

## 8. Project structure

```
build.mill           shared conventions and versions (Scala DSL)
kernel/              com.worxbend.obsctl.kernel            Sensitive, configuration loading, fingerprints, client TLS
protocol/obs/        com.worxbend.obsctl.protocol.obs      OBS handshake types, password check, close codes
protocol/tunnel/     com.worxbend.obsctl.protocol.tunnel   agent <-> relay control messages
relay/               com.worxbend.obsctl.relay             the relay service and its commands
agent/               com.worxbend.obsctl.agent             the OBS host daemon, native image
testkit/             com.worxbend.obsctl.testkit           FakeObsServer, test certificates
e2e/                 com.worxbend.obsctl.e2e               end-to-end and stack tests
deploy/              Dockerfile, Compose file, Caddyfile, certificate and rotation scripts, service units
site/                project microsite for GitHub Pages
docs/decisions/      ADRs, one per decision in section 12
docs/spikes/         one note per spike with its findings
docs/checkpoints/    one report per checkpoint
docs/runbook.md      deployment and rotation procedures
spikes/              throwaway spike modules; deleted once their note is written
```

Module dependencies point one way:

```
kernel ◀─ protocol.obs ◀─┬─ relay
       ◀─ protocol.tunnel ◀┴─ agent
protocol.obs ◀─ testkit ◀─ tests of relay, agent, e2e
```

Small settings-only modules use `package.mill.yaml`; modules with extra dependencies or packaging use
`package.mill`. Sources live in `<module>/src`, tests in `<module>/test/src`.

## 9. Code style

Follows the owner's Scala conventions (obs-websocket-client, twitch-screen-relay) with Uni in place of Ox.

```scala
package com.worxbend.obsctl.relay.domain

enum HandshakeError:
  case NotIdentified
  case AuthenticationFailed
  case UnsupportedRpcVersion(requested: Int)

  def closeCode: ObsCloseCode = this match
    case NotIdentified            => ObsCloseCode.NotIdentified
    case AuthenticationFailed     => ObsCloseCode.AuthenticationFailed
    case UnsupportedRpcVersion(_) => ObsCloseCode.UnsupportedRpcVersion

trait TrustRegistry:
  def roleOf(fingerprint: CertificateFingerprint): Option[CallerRole]

final class VerifyIdentify(password: PasswordVerifier):
  def apply(identify: Identify, challenge: Challenge): Either[HandshakeError, IdentifiedClient] =
    for
      _ <- Either.cond(password.matches(identify.authentication, challenge), (), HandshakeError.AuthenticationFailed)
      _ <- Either.cond(identify.rpcVersion == 1, (), HandshakeError.UnsupportedRpcVersion(requested = identify.rpcVersion))
    yield IdentifiedClient(rpcVersion = identify.rpcVersion, eventSubscriptions = identify.eventSubscriptions)
```

- Root package `com.worxbend.obsctl`; one sub-package per module.
- Scala 3 indentation syntax, `enum`, `given`/`using`, `derives Weaver` for our own messages. Hand-written JSON only inside `protocol.obs`.
- `-Werror -Wunused:all -Wvalue-discard -Wnonunit-statement`. scalafmt, 120 columns, trailing commas.
- Named arguments at call sites of ordinary methods and constructors; parentheses on zero-argument methods that act.
- Expected failures are `Either` with an error enum. Exceptions only for defects.
- One composition root (`Design`) per executable. No service locators, no global mutable state.
- Classes are `final` unless designed for extension. Ports are small traits owned by the code that uses them.
- Comments say why, not what.

## 10. Testing strategy

| Level | Scope | Tools |
| --- | --- | --- |
| Unit | Handshake state machine, password check, codecs, trust registry, configuration validation, lockout | UniTest, no sockets |
| Component | Agent against `FakeObsServer`; relay against a scripted agent. Tests reach the relay's listeners directly and set the headers the edge would set | UniTest with `Design` fixtures, real loopback sockets |
| End-to-end | `obs-websocket-client-sttp` (a real client) → relay → agent → `FakeObsServer`, in one JVM | `e2e` module |
| Stack | The same through Caddy in a container: real TLS, real certificates, live reload, rotation | `e2e` module with Testcontainers; needs Docker |
| Compatibility | The client handshake fixtures below, replayed against the relay | Fixtures in `protocol.obs`, used by `relay` tests |
| Manual | The real clients against the deployed gateway and real OBS | Checklist, run by the owner |

Client handshake fixtures (from F1–F4), kept as `protocol/obs/test/resources/identify/<client>.json` with a
placeholder for `authentication`, which a test computes for the live challenge:

| Client | `rpcVersion` | `eventSubscriptions` | `authentication` when not challenged | Subprotocol requested |
| --- | --- | --- | --- | --- |
| obsctl | 1 | 65615 | absent | none |
| obsctl-rs | 1 | 65615 | `null` | none |
| obs-stats | 1 | 67583 | absent | none |
| SceneDeck | 1 | 69631 | absent | none |
| SceneDeck Android | 1 | 67583 | absent | `obswebsocket.json` |
| macropad-obs (parser fixture only) | 1 | 1118 | absent | none |

Tests bind port 0. Tests that need Docker, assert timing, or run longer than a few seconds run only when
`OBSCTL_SLOW=1` is set.

New behaviour starts with a failing test. Code that touches the wire is tested with real sockets on
loopback, not mocks. Test certificates are files under `testkit`, created by the helper script, with a
far expiry date.

## 11. Boundaries

- **Always:** pass the three gates before a commit; keep frames opaque after Identified; validate everything that arrives from a client, the agent, the edge or a file; keep secrets inside `Sensitive`; stay inside the paths the task owns.
- **Ask first** (stop the task and mark it blocked): a dependency not listed in section 6; a change to a requirement in section 2 or a decision in section 12; a change to the tunnel protocol after checkpoint 1 or to the configuration format after checkpoint 3; pushing to `main`, tags, releases, packages, creating a repository or touching the OCI host (pushing phase and task branches and opening pull requests is allowed once T0.8 is done); anything in the client repositories; acting on a real OBS (scene changes, starting a stream).
- **Never:** send the OBS password or the gateway password to another component or a log; parse or rewrite OBS frames after Identified; share one OBS connection between clients; accept a TLS-door caller without a registered fingerprint; create or log private keys; weaken or delete a failing test to make it pass.

## 12. Decisions

"Owner" means the owner stated it; "Proposed" means it awaits approval with this spec. Each becomes an
ADR in `docs/decisions/` once approved.

| Id | Decision | Source | Why | Rejected alternative |
| --- | --- | --- | --- | --- |
| D1 | The relay terminates the OBS handshake, then passes frames through unchanged. | Proposed | The relay can authenticate (G3, G4) with full wire fidelity afterwards (F4). | A fully transparent pipe: the OBS password travels and unauthenticated traffic reaches the OBS host. A full protocol proxy: 147 requests to model. |
| D2 | One OBS connection and one data channel per client session. | Proposed | Request ids collide across clients (F4); per-session backpressure with Uni's blocking writes (F10). | Multiplexing on one tunnel socket: head-of-line blocking and our own flow control. |
| D3 | One relay serves one OBS host: one agent, many clients, one plain port and one TLS port. | Owner | Requirement 1. | Profiles with a port pair each: withdrawn. |
| D4 | No API server, no UI, no database, no users. One configuration file per process; the relay applies changes live. | Owner | Requirement 2. | A control plane with a command-line client: withdrawn. |
| D5 | Trust is a pinned certificate fingerprint in both directions. Certificates are predefined and self-signed. A fingerprint has one role. | Owner | Requirement 3; nothing to operate beyond files. | A private certificate authority: revocation lists and issuing to run. |
| D6 | Caddy terminates TLS, requires a client certificate and forwards its fingerprint; the relay decides. Caddy also fronts the plain port. | Proposed | Uni has no TLS (F10, F14); one trust list in one place; the relay always learns the caller's address. | TLS inside the relay: our own TLS plumbing around Uni. Trust lists in Caddy: two places to rotate, and no way to tell agent from client by path. |
| D7 | Clients: `ws://` with the password and `wss://` with certificate and password. The plain door can be switched off. | Owner | Requirement 4; today's clients have no TLS (F1). | Certificates only: no current client could connect. |
| D8 | Every trust list is a set; the relay reloads its file live; it announces its own pin set to the agent; `cert` commands edit the file. | Proposed | Requirement 3: rotation in minutes with no downtime, revocation in seconds. | Restart to apply: sessions drop on every change. |
| D9 | The agent is JVM code shipped as a GraalVM native image; the relay stays a JVM service. | Proposed | Uni's Scala Native client has no TLS or DNS (F12); spike passed. | Scala Native: our own TLS WebSocket client. |
| D10 | Reuse `obs-websocket-client-protocol` behind an anti-corruption layer. | Proposed | The owner's own tested codec and password function (F13); a 0.4.0 break stays in one module. | Writing the codec again. |
| D11 | UniTest for tests. | Proposed | Uni advises one library per concern; `Design` fixtures. | MUnit, the default in the owner's Ox projects. |
| D12 | Always the latest stable release of everything, kept current by automated update pull requests. | Owner | Requirement 8. | The older pins of the sibling repositories. Pre-releases such as Mill 2.0.0-M2. |
| D13 | Agent for Linux x86_64 and macOS arm64; relay image for linux/arm64 and linux/amd64. | Owner | Requirements 5 and 6. | — |
| D14 | Public MIT repository with a designed README and a GitHub Pages microsite. | Owner | Requirement 9. | — |

## 13. Risks

| Id | Risk | Impact | Mitigation |
| --- | --- | --- | --- |
| R1 | Plain `ws://` on the public internet until the clients have TLS. | A session can be read or altered on the path. | Section 5; client work in plan phase 6; then switch the plain door off. |
| R2 | Closed by spike T0.4 (F18): SceneDeck Android's stack connects without a subprotocol echo. | — | The owner's run of the real app at CP1 is the last check. |
| R3 | Opening a session (a control message plus a new TLS data channel) takes longer than 2.5 s on a poor link. | obsctl and obs-stats time out and retry. | Measure in T2.7; keep a few data channels open in advance if needed. |
| R4 | Uni is young ("packages move without deprecated aliases") and its newest releases are only on the vendor's repository. | Upgrade churn; the build depends on one host. | Pin the version; keep Uni types out of the domain layer; cache artifacts in CI. |
| R5 | Uni has no backpressure API; meters arrive at 20 per second per client; Uni's client queues up to 16 MiB instead of blocking (F19). | Memory growth or stalls with slow clients. | One socket pair per session; the relay's write timeout; explicit bounds in the agent; a slow session is closed; soak test in T2.7. |
| R6 | Shown by spikes T0.3 and T0.7 on the JVM and in a native image on Linux x86_64 (F17). Still open: macOS arm64, and refusing a removed pin when the server resumes TLS sessions. | A removed relay pin could stay usable for one resumed session; the macOS binary could need flags. | T3.2 tests pin removal against a server that issues session tickets. T4.3 proves the macOS binary in CI. Fallback: the JDK WebSocket client behind `GatewayDialer`. |
| R7 | Shown by spikes T0.3 and T0.6 (F17, F22), with one cost: a Caddy reload closes every open WebSocket. | Replacing the relay certificate reconnects everyone once. | Accepted in 4.6 unless the owner decides otherwise at CP0. Alternative: a TLS front that swaps certificates without closing connections (for example HAProxy), which would need its own spike. |
| R8 | This repository is MIT. The reused protocol library's generated catalogue derives from a GPL-2.0 schema, and that repository's licence question is open. | A possible licence conflict in a distributed binary. | Settle it upstream before the first release. Fallback: our own codec for the three handshake messages, dropping the dependency. |
| R9 | The fingerprint header is the whole trust decision on the TLS door. | Anyone who can reach the relay's listeners directly can claim any certificate. | The listeners bind to the private network only; the Compose file publishes only the edge; a stack test tries to bypass the edge. |
| R10 | A relay certificate rotation after a key leak cannot use `TrustUpdate`. | The agent is cut off until re-pinned by hand. | Documented procedure; `obsctl-agent trust --replace`. |
| R11 | Certificates expire. | Connections start failing on a date. | `fingerprint` prints the expiry date. The agent logs a warning from 30 days before the expiry of the relay certificate it sees and of its own identity. The relay holds only fingerprints and cannot warn. |
| R12 | No real client can use `wss://` with a certificate until phase 6. | The certificate path is exercised only by tests at first. | The stack tests use a real client library with certificates. |
| R13 | The newest releases (a non-LTS JDK, the latest compiler) can be ahead of the ecosystem. | A dependency or tool may not support them yet. | CI on every update pull request; `-release:25`; step back one version only where a test proves the need, and record why. |

## 14. Success criteria

| Id | Criterion |
| --- | --- |
| S1 | `./mill e2e.test` passes a run where a real client library connects over the plain door through relay and agent to the fake OBS, authenticates with the gateway password, calls `GetVersion`, runs a RequestBatch, sends Reidentify and receives events. |
| S2 | The handshake fixture of each of obsctl, obsctl-rs, obs-stats, SceneDeck and SceneDeck Android (section 10), with `authentication` computed for the live challenge, is accepted. A wrong password is closed with 4009. A second Identify sent after Identified reaches OBS, and OBS's 4008 close reaches the client. |
| S3 | With the agent stopped, a client upgrade is refused with 503. When the agent returns, the next attempt succeeds with no operator action. |
| S4 | Killing OBS closes each client with OBS's code or 1012 within 5 s. Killing the agent closes its sessions within four ping intervals. |
| S5 | On loopback the gateway adds less than 10 ms p95 to a request round trip, Hello leaves within 100 ms of the upgrade, and Identified follows Identify within 500 ms. |
| S6 | Eight clients, each receiving 20 events per second, run for 30 minutes with flat memory and no dropped session. |
| S7 | Five wrong passwords from one address lock that address out for the configured time. Other addresses are unaffected. |
| S8 | No password or key material appears in logs during the end-to-end and stack runs (a test scans the captured logs). |
| S9 | Through the edge: a client with a registered certificate, the pinned relay certificate and the password connects on the TLS door. Refused: no certificate, an unregistered certificate, a wrong password. The client refuses a relay certificate that is not pinned. |
| S10 | Through the edge: only the registered agent certificate can open the agent routes; the agent refuses a relay certificate outside its pin set; a client certificate cannot open an agent route and the agent certificate cannot open a client session; a caller that reaches the relay around the edge gains nothing. |
| S11 | With the plain door switched off, `ws://` is refused while `wss://` keeps working. |
| S12 | Adding a client fingerprint and removing the old one takes effect within 5 s without a restart; sessions of the removed certificate close with 4011; an invalid configuration file is rejected and the running one stays. |
| S13 | Planned relay certificate rotation: after `cert add --gateway`, the agent holds the new pin without anyone touching the OBS host. When the edge reloads with the new certificate, open sessions end with 1001 and the agent reconnects by itself. `obsctl-agent trust --replace` restores an agent that missed it. |
| S14 | `./mill agent.nativeImage` produces one binary per target (Linux x86_64, macOS arm64) that runs on a clean host without a JDK. |
| S15 | The gateway starts with one Compose command on a linux/arm64 host, and only the edge's ports are reachable from outside. |
| S16 | Following only the README and the site, a newcomer deploys the relay, installs the agent, connects a client and rotates a certificate. Judged by the owner at checkpoint 5. |

## 15. Open questions

None. Assumptions A1–A3 in section 2 stand unless the owner corrects them.
