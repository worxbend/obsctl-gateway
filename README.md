# obsctl-gateway

A small public relay that makes one private OBS Studio reachable from anywhere. To a client the relay is an
ordinary obs-websocket 5.x server: host, port, password. An agent on the OBS host opens an outbound tunnel
to the relay, so the OBS host needs no public address, port forward or VPN. Trust between the parts is a
pinned certificate in both directions.

```
 client machines              public network (OCI)            OBS host (private, behind NAT)

 ┌────────────┐  ws / wss    ┌──────────────────┐    wss     ┌─────────┐   ws      ┌────────────┐
 │ OBSCTL     │ ───────────▶ │  obsctl-gateway  │ ◀───────── │  agent  │ ────────▶ │ OBS Studio │
 │ clients    │  OBS WS 5.x  │  relay           │  outbound  │ daemon  │ 127.0.0.1 │ websocket  │
 └────────────┘              └──────────────────┘  tunnel    └─────────┘  :4455     └────────────┘
```

## State

Early development: nothing runnable yet. [PLANS.md](PLANS.md) names the current phase.

## Documents

- [GOALS.md](GOALS.md): why, and what success looks like.
- [SPEC.md](SPEC.md): what is built.
- [PLANS.md](PLANS.md): in which order.

## Licence

[MIT](LICENSE)
