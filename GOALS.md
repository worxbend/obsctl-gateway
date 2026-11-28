# Goals

[SPEC.md](SPEC.md) says what is built. [PLANS.md](PLANS.md) says in which order, how agents work it, and
whether the owner has approved it.

## Problem

OBS Studio's WebSocket server only listens on the machine it runs on. The OBSCTL clients (obsctl,
obsctl-rs, obs-stats, SceneDeck, SceneDeck Android) can therefore control OBS only on the same host or
LAN. When the OBS host is behind NAT with no public address, the client docs can only say "use SSH or a
VPN".

## Vision

One small public relay that makes one private OBS Studio reachable from anywhere, without opening an
inbound port on the OBS host and without changing how a client connects.

```
 client machines              public network (OCI)            OBS host (private, behind NAT)

 ┌────────────┐  ws / wss    ┌──────────────────┐    wss     ┌─────────┐   ws      ┌────────────┐
 │ OBSCTL     │ ───────────▶ │  obsctl-gateway  │ ◀───────── │  agent  │ ────────▶ │ OBS Studio │
 │ clients    │  OBS WS 5.x  │  relay           │  outbound  │ daemon  │ 127.0.0.1 │ websocket  │
 └────────────┘              └──────────────────┘  tunnel    └─────────┘  :4455     └────────────┘
```

To a client the gateway looks like an ordinary obs-websocket 5.x server: host, port, password.
Trust between the parts rests on predefined certificates that each side pins.

## Actors

| Actor | What they do |
| --- | --- |
| Operator | Runs the relay on OCI and the agent on the OBS host, creates and rotates the certificates. One person: the owner. |
| Client | An obs-websocket 5.x client. Several connect at once. First-class: obsctl, obsctl-rs, obs-stats, SceneDeck, SceneDeck Android. |

## Goals

| Id | Goal |
| --- | --- |
| G1 | **Drop-in compatibility.** Unmodified OBSCTL clients connect with host, port and password over `ws://` and work as they do against a local OBS. Several clients can be connected at the same time. |
| G2 | **No inbound access to the OBS host.** The agent only makes outbound connections; the OBS host needs no public address, port forward or VPN. |
| G3 | **The OBS password never leaves the OBS host.** Clients use a separate gateway password. |
| G4 | **Predefined certificates, pinned in both directions.** The relay expects known certificates from the agent and from TLS clients; the agent and TLS clients accept only the relay's known certificate. No certificate authority, no user accounts. |
| G5 | **Quick rotation.** Any certificate, and the password, can be replaced in minutes. Client certificates and the password change without interrupting anyone; replacing the agent's certificate costs one agent reconnect; replacing the relay's certificate reconnects the agent and every client once. A leaked certificate can be cut off in seconds. |
| G6 | **Both `ws://` and `wss://` for clients.** `ws://` with the password serves today's clients. `wss://` adds a client certificate. `ws://` can be switched off once the clients use TLS. |
| G7 | **Small footprint.** One relay process behind a TLS front on the server; one self-contained native agent binary (Linux x86_64, macOS arm64) on the OBS host. One configuration file each. |
| G8 | **Runs on one OCI arm64 instance with only an IP address.** No domain. One `docker compose up`. |
| G9 | **Maintainable code.** Scala 3 and Uni, dependency injection with `Design`, ports and adapters, a multi-module Mill build, tests at every boundary. |
| G10 | **Current technology.** Always the latest stable language, libraries, JDK and GraalVM, kept current automatically. |
| G11 | **Open and presentable.** A public MIT repository with a designed README and a GitHub Pages microsite. |

## Non-goals

- More than one OBS host per relay. A second OBS host gets a second relay.
- User accounts, sign-in, roles, or an identity service.
- An API server, a web UI, or a database. Configuration is a file.
- Changing the OBS protocol or adding gateway-specific requests.
- Video or audio transport.
- The MessagePack subprotocol (`obswebsocket.msgpack`). No first-class client uses it.
- A domain name or public certificates.
- macropad-obs. Its firmware only dials private IPv4 addresses.

## Constraints found in research

Details and sources are in SPEC.md section 3.

1. Every first-class client today dials only `ws://host:port/`: no TLS, no URL path, no custom headers. The password is the only credential it can send. Certificates on the client side need work in the client repositories.
2. Clients have short budgets: Hello within about 2.5 s of connecting, each request answered within 2.5–10 s.
3. All clients subscribe to the high-volume `InputVolumeMeters` event (about 20 messages per second).
4. Uni's WebSocket server has no TLS and cannot echo a subprotocol. Uni's Scala Native WebSocket client has no TLS and no DNS, so the agent is JVM code compiled with GraalVM.

## How we will know it worked

- obsctl on one network controls OBS on another with nothing configured beyond host, port and password.
- Several clients are connected at once, each with its own OBS session.
- A TLS client connects only with a registered certificate and only to the pinned relay certificate.
- Removing a client certificate from the relay's configuration cuts that client off within seconds.
- The relay's own certificate is replaced without touching the OBS host.
- Stopping the agent or OBS makes clients fail fast; they reconnect cleanly when it returns.

## Glossary

| Term | Meaning |
| --- | --- |
| Relay | The public process clients and the agent connect to. It moves frames; it does not interpret them. |
| Agent | The daemon on the OBS host that dials out to the relay and bridges to local OBS. |
| Session | One client connection paired with one OBS connection. |
| Tunnel | The agent's outbound connections to the relay: one control channel plus one data channel per session. |
| Edge | Caddy in front of the relay: terminates TLS and tells the relay which certificate the caller presented. |
| Fingerprint | SHA-256 of a certificate, written `sha256:<hex>`. The unit of trust. |
| Pin set | The list of fingerprints a party accepts. It holds two entries while a certificate is being rotated. |
