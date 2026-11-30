# Checkpoint 1: walking skeleton

Date: 2026-11-28. Owner checkpoint: approved 2026-11-30.

The owner asked on 2026-11-28 for all commits to go directly to `main`, so phase 1 is on `main` already and
the pull request that carried it is closed. On 2026-11-30 the owner said to start phase 2. The live check
below was not run. R2 stays open until it is.

## What the owner is asked to do

1. Run the check below: real obsctl, through the local stack, against the real OBS.
2. Say whether phase 2 may start, or what to change.

The tunnel protocol between agent and relay is frozen once this checkpoint is approved: later changes to
it need the owner (SPEC 11).

## The check

It takes about five minutes. Nothing here changes OBS unless a step says so.

1. Start OBS with its WebSocket server on (Tools > WebSocket Server Settings).
2. In one terminal, start the stack against that OBS. `OBS_WEBSOCKET_PASSWORD` is the password OBS shows in that settings window:

   ```sh
   cd ~/Projects/obsctl-gateway && git switch main
   OBS_WEBSOCKET_PASSWORD='<the OBS password>' \
     ./mill e2e.test.runMain com.worxbend.obsctl.e2e.LocalStack --obs-url ws://127.0.0.1:4455
   ```

   It prints the address for clients (`ws://127.0.0.1:8455`) and a gateway password generated for this run.
3. In a second terminal, point obsctl at the stack with a throwaway configuration, so that the usual one stays untouched. Here `OBS_WEBSOCKET_PASSWORD` is the **gateway** password the stack printed, not the OBS one:

   ```sh
   printf 'connection:\n  host: 127.0.0.1\n  port: 8455\n' > /tmp/obsctl-gateway-check.yml
   OBSCTL_CONFIG=/tmp/obsctl-gateway-check.yml OBS_WEBSOCKET_PASSWORD='<the gateway password>' obsctl
   ```

4. Look for:
   - obsctl connects and shows the real scenes, inputs and stream state.
   - The audio meters move.
   - A second client at the same time (obsctl-rs or obs-stats, same host, port and password) also works.
   - With a wrong gateway password, the client is refused.
   - Optional, and this one changes OBS: switch a scene from obsctl and see OBS follow.
5. Stop the stack with Ctrl-C. It prints `LocalStack stopped`; Mill then reports `Subprocess failed`, which is only the signal's exit status. obsctl should show the connection as lost.

To try SceneDeck Android as well, start the stack with `--host <this machine's LAN address>` and use that
address in the app. The stack then warns that the agent route is open to that network: use a trusted
network only. This is also the last check for risk R2 (the app requests a subprotocol the relay does not echo).

`LocalStack` options: `--obs-url ws://host:port` (default: a fake OBS), `--host ADDRESS` (default
127.0.0.1), `--port N` (default 8455). `OBSCTL_GATEWAY_PASSWORD` chooses the gateway password (at least
16 characters); a chosen password is not printed.

## Tasks

All fifteen are merged on `phase-1`. Each was built by one agent and checked by a separate reviewer;
five needed one fix round.

| Task | What it added |
| --- | --- |
| T1.1, T1.13 | Kernel: the secret wrapper, the fingerprint type, the configuration loader that names the key of every error |
| T1.2, T1.14 | OBS handshake messages in both directions, the password check, OBS's own close codes |
| T1.3 | A fake OBS server for tests |
| T1.4 | The tunnel's control messages and codec |
| T1.5, T1.8, T1.9 | Agent: OBS connector, configuration, `run`, control channel, sessions |
| T1.6, T1.7, T1.10, T1.11 | Relay: configuration and `check`, trust registry, listeners, agent routes, client handshake, session pairing |
| T1.12, T1.15 | End-to-end tests with a real client library, and `LocalStack` |

## Evidence

| Claim | Evidence |
| --- | --- |
| The three gates pass on `phase-1` | `./mill __.compile`; `OBSCTL_SLOW=1 ./mill __.test`: 450 tests, 450 passed; the format check. CI is green on every push. |
| S1: a real client works through relay and agent | `EndToEndTest`, "S1: a real client connects through relay and agent, runs requests, a batch, Reidentify and receives events" |
| Several clients at once, each with its own OBS connection | `EndToEndTest`, "three clients connected at once each get their own OBS connection, beside another identified one" |
| S8, for the runs so far: no password in the logs | `EndToEndTest`, "S8: neither password appears in anything the stack logs during a run" |
| S2, first sentence: the handshakes of the five clients are accepted | `relay.test`, the client fixtures replayed against the plain door |
| A wrong password closes with 4009 | `relay.test` and `EndToEndTest` |
| `LocalStack` serves a client against a given OBS URL | `LocalStackTest`; also run by hand against the fake OBS |

## What is not there yet

Each of these has a task; none is a defect of this phase.

- **No TLS and no certificates.** `LocalStack` connects relay and agent inside one JVM. The shipped agent binary cannot dial the relay yet and says so (phase 3).
- **No timeouts, limits, lockout or reconnects** (phase 2). The agent does not reconnect when the relay or OBS restarts; restart the stack.
- **OBS's close codes are not yet forwarded exactly.** The agent's WebSocket client can send only a few codes, so most arrive as 1001 for now (T2.1 carries the real code in a message).
- **Messages over 1 MiB close the session**, because Uni's default limit is still in place (T2.3). SceneDeck Android's screenshots can exceed that.
- **The OBS versions in Hello come from one probe at start.** There is no monitor yet (T2.4).

## Changes to spec and plan during this phase

Every change came from an implementer or reviewer report and was made by the orchestrator between waves.

Spec:

- **Close codes follow OBS's own source** (SPEC 4.2 rule 4): 4006 for an `op` that is missing or not an integer, 4003 for a missing `d`, 4004 for a `d` that is not an object. The password is checked before the version. A binary client frame closes with 4002.
- **A request that offers JSON next to MessagePack is accepted**; only MessagePack alone is refused (rule 2).
- **Tunnel rules 8 to 10 are new** (SPEC 4.3): Welcome answers AgentHello; unreadable frames close the channel; a replaced control channel closes with 1000; OBS's close code travels in a new `SessionEnded` message; the data route's refusal statuses are named.
- **The agent refuses frames with 1008**, because the JDK WebSocket client under Uni cannot send 1002 or 1003.
- **`OpenSession` carries the event mask as a 64-bit value**, as Identify does.
- **Each fingerprint has one holder**: the relay, the agent, or one named client. `clients` may be empty. The agent's configuration defaults are listed.
- **The relay does not check the `Host` header**; only the edge can reach it.

Plan: four tasks were added from review findings (T1.13, T1.14, T1.15, and T2.8 at the start of phase 2),
and smaller findings were written into the next task of the same module.

## Deviations from the plan's own rules

1. **Leftover optional findings were not sent back for another round.** They became follow-up tasks or lines in the next task's `Do`.
2. **Worktrees were cut from an older commit** by the tooling in two waves; the agents rebuilt their branches on the phase branch, and the wave script now says so.

## Next

After approval: start phase 2 on `main` with T2.8, then T2.1.
