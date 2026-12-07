# Plan: obsctl-gateway

**Status: approved 2026-11-28. Phase 6 client TLS is in the five client repositories. The T4.5 test tag `v0.1.0-test.1` is published and is not the production release. Checkpoint 4 still needs the owner's OCI deploy. Checkpoint 5 stays open. Checkpoint 6 stays open until the plain door is switched off on that deploy. Checkpoint 3 was approved when the owner said resume (see `docs/checkpoints/CP3.md`). Checkpoint 2 passed 2026-12-04. Checkpoint 1 was approved 2026-11-30 without the live OBS check; R2 stays open until that check.**

[GOALS.md](GOALS.md) says why; [SPEC.md](SPEC.md) says what. This file says in which order, and how
agents work it. Task ids, spec section numbers (`SPEC 4.2`), findings (`F5`), decisions (`D6`), risks
(`R6`) and success criteria (`S9`) are stable names; cite them.

## 1. How to work this plan

### Roles

| Role | Who | Does |
| --- | --- | --- |
| Owner | The human | Approves the design, the owner checkpoints and every "ask first" item (SPEC 11). |
| Orchestrator | The main agent session | Picks ready tasks, starts implementers and reviewers, merges, ticks boxes, writes checkpoint reports. The only writer of `SPEC.md`, `PLANS.md`, `GOALS.md` and `CLAUDE.md`. |
| Implementer | One agent per task, fresh context | Builds exactly one task. |
| Reviewer | One agent per task, fresh context, read-only | Tries to show the task is not done. |

### Task states

`- [ ]` to do · `- [x]` done · `- [!]` blocked, with a `Blocked:` line saying what is needed and from whom.

### Branches

- All work lands on `main` directly: no phase branches and no pull requests. This is the owner's rule since 2026-11-28; phases 0 and 1 still used phase branches.
- Each task runs in its own git worktree on a local branch `<task id>-<slug>` cut from `main`. The branch is deleted after its merge.
- The orchestrator commits and pushes `main`; tags and releases are the owner's (SPEC 11).

### Picking work

A task is **ready** when its box is `[ ]`, everything in its `Depends` is `[x]`, and no running task
shares a path with its `Owns`. Start every ready task of the current phase at once.

### Implementer loop

1. Read your task entry, the spec parts and spike notes named in `Read`, and always SPEC 9 (style) and SPEC 11 (boundaries). That is all the required reading.
2. Write failing tests for every `Accept` line.
3. Make them pass, inside `Owns`.
4. Run `Verify`, then the three gates: `./mill __.compile`, `./mill __.test`, `./mill mill.scalalib.scalafmt/checkFormatAll`.
5. Commit on the task branch: subject `<task id>: <what changed>`, body with what and why.
6. Report: each `Accept` line with its evidence (test name or command output), the gate output, files changed, anything left undone. A line without evidence is not met.

If a gate fails, or a change is needed, outside `Owns`: stop and report the file and the reason. The
orchestrator widens `Owns` or opens a fix task.

### Review and merge

1. The reviewer gets the task entry and the diff. It runs `Verify`, reads the implementer's gate output, checks each `Accept` line against a test, and checks SPEC 9 and SPEC 11.
2. Reviewer output: first line `VERDICT: clean` or `VERDICT: changes`; then one line per `Accept` line, "met" or "not met" with the test name; then findings marked Critical, Required or Optional, each with file and line.
3. Critical and Required findings go back by resuming the same implementer. After two rounds without `VERDICT: clean` the task is blocked.
4. The orchestrator squash-merges the task branch onto `main`, runs the three gates there with `OBSCTL_SLOW=1`, ticks the box, pushes, and starts whatever became ready.

### When something is in the way

- **Blocked.** A task that needs an "ask first" item, an owner-only action, or a dependency that failed is marked `[!]`. Other ready tasks continue. An `Accept` line is never weakened to get around a blocker.
- **The spec is wrong.** Stop the task and report what is wrong and what the spec should say. The orchestrator changes `SPEC.md` and the affected tasks; a requirement (SPEC 2) or a decision (SPEC 12) changes only with the owner.
- **A spike says no.** Record it in the spike note with the fallback from SPEC 13. The orchestrator amends spec and plan at checkpoint 0.
- **A gate fails on `main` after a merge.** Fix it before starting anything else.

### Checkpoints

A checkpoint ends a phase. The orchestrator writes `docs/checkpoints/CP<n>.md` (tasks done, evidence for
each success criterion claimed, deviations from the spec, risks that changed, how to try the result) and
pushes it to `main`.

- An **owner** checkpoint stops the run until the owner approves; the orchestrator then ticks its box.
- A **report-only** checkpoint does not stop the run unless one of its criteria failed.

The run also stops when no task is ready.

### Efficiency rules

- Run a module's own tests while working; run the three gates once before committing.
- Tests bind port 0. Tests that need Docker, assert timing or run long are skipped unless `OBSCTL_SLOW=1` (SPEC 10); a task whose `Verify` shows that variable must run with it.
- Research is done: findings are in SPEC 3, spike results in `docs/spikes/`. A task that uses a spike result lists the note in `Read`.
- Look up a version only when adding or changing one (SPEC 6).
- A spike answers its listed questions and stops. Its note embeds the minimal working code and configuration, because `spikes/` is deleted at checkpoint 0.
- `build.mill` is shared: a task that changes it lists it in `Owns`, so such tasks never run together.

## 2. Phases at a glance

| Phase | Result | Checkpoint |
| --- | --- | --- |
| 0 | Repository published, CI running, five spikes answered | CP0, owner: reads the spike notes |
| 1 | One client session end to end over the plain door, against a fake OBS | CP1, owner: tries real obsctl against real OBS locally |
| 2 | The data plane survives failures, slow clients and abuse | CP2, report-only: soak numbers |
| 3 | Certificates, pinning, live reload and rotation, proven through Caddy | CP3, owner: rotates a certificate locally |
| 4 | Image, Compose file, agent binaries, runbook | CP4, owner: deploys on OCI and controls OBS remotely |
| 5 | README, site, observability, measurements, security review | CP5, owner: first release |
| 6 | TLS and client certificates in the client repositories | CP6, owner: plain door switched off |

Parallel lanes, as they follow from `Depends` and `Owns`:

- Phase 0: after T0.0, together: T0.2, T0.3, T0.4, T0.5. Then T0.6 and T0.7 (both need the T0.3 note). T0.1 follows T0.8.
- Phase 1: T1.1 → (T1.2 ∥ T1.4 ∥ T1.13) → (T1.3 ∥ T1.6 ∥ T1.14) → relay lane T1.7 → T1.10 → T1.11 ∥ agent lane T1.5 → T1.8 → T1.9; then T1.12, then T1.15.
- Phase 2: T2.8 → T2.1 → T2.2 → (T2.3 ∥ T2.4) → T2.5 → T2.6 → T2.7. T3.1 and T3.2 may run alongside.
- Phase 3: relay lane T3.3 → T3.4 → T3.5 ∥ agent lane T3.6 → T3.7 → T3.8.
- Phase 4: (T4.1 ∥ T4.3) → T4.2 → (T4.4 ∥ T4.5).
- Phase 5: T5.1, T5.2, T5.3 and T5.5 together; T5.4 and T5.6 after the deployment.
- Phase 6: all together, each after the owner's go-ahead.

## 3. Done so far

- Research of the client family, the OBS protocol and Uni: findings F1–F16.
- Spikes: Uni under Mill; a Uni WebSocket round trip with close code 4009, on the JVM and as a GraalVM native image; three Uni listeners in one process; the latest Scala and JDK with `-release:25`.
- Build skeleton with every module of SPEC 8 wired, including test modules and the `spikes/` group file; the three gates pass. `LICENSE` (MIT). No application code.
- An independent review of these documents; its 25 findings are applied.
- Phase 0: decision records and all five spikes; their results are in SPEC 3 (F17–F22) and summarised in `docs/checkpoints/CP0.md`. The repository is published and CI runs (T0.8, T0.1).
- Phase 1: all fifteen tasks are on `main`; relay and agent run together end to end against a fake OBS. See `docs/checkpoints/CP1.md`. Checkpoint 1 was approved 2026-11-30 without the live OBS check.

## 4. Tasks

Sizes: S = 1–2 files, M = 3–5 files. Every task is also done only when the three gates pass.

### Phase 0: Foundations and spikes

- [x] **T0.0 First commit** (S)
  - Do: change the status line of this file to `approved <date>`; commit the current tree to `main`; create `phase-0`.
  - Depends: the owner's approval of the spec and this plan.
  - Owns: git history.
  - Accept: `git status` is clean and `phase-0` exists.
- [x] **T0.1 Conventions and CI** (M)
  - Do: house scalafmt settings (120 columns, trailing commas); README skeleton; CI workflow running the three gates with `OBSCTL_SLOW=1`, Docker available and actions pinned by commit; configuration for automated dependency update pull requests from a tool that reads `build.mill`.
  - Read: SPEC 6, 7.
  - Depends: T0.8.
  - Owns: `.scalafmt.conf`, `.github/`, `README.md`; formatting-only changes to existing build files if the new settings require them.
  - Accept: CI is green on the pull request of this task (against `phase-0`). A mis-formatted file fails CI. The update tool's configuration passes the tool's own validation; its first real run can only happen once the workflow is on `main`, so it is checked after the checkpoint 0 pull request merges. Anything only the owner can enable is listed in the task report.
  - Verify: the three gates; links to the CI runs.
- [x] **T0.2 Decision records** (S)
  - Do: one ADR per decision D1–D14 (context, decision, alternatives, consequences) and an index.
  - Read: SPEC 12.
  - Depends: T0.0.
  - Owns: `docs/decisions/`.
  - Accept: fourteen ADRs, each stating the same decision as its row in SPEC 12.
- [x] **T0.3 Spike: mutual TLS through Caddy** (S) — needs Docker
  - Do: answer (a) Caddy can require a client certificate without verifying a chain and refuses a caller without one; (b) Caddy sets a header to `sha256:` plus the certificate's fingerprint in lower-case hex, replacing a caller-supplied value; (c) Uni's WebSocket client on the JVM connects by IP address with a PKCS#12 identity and a pin set installed once through the default `SSLContext`, and fails on a wrong pin; (d) a pin added after the first connection is honoured without a restart.
  - Read: SPEC 4.4, F14, R6, R7.
  - Depends: T0.0.
  - Owns: `spikes/t03/`, `docs/spikes/T0.3.md`.
  - Accept: the note answers (a)–(d) with the commands run and their output, embeds the working code and Caddyfile, and names the fallback for any "no".
  - Verify: `./mill spikes.t03.run`.
- [x] **T0.4 Spike: subprotocol request** (S)
  - Do: answer (a) a Ktor client on the OkHttp engine that requests `obswebsocket.json` connects to a Uni server that does not echo it; (b) if not, the edge adding the response header only when it was requested fixes it without affecting a client that requested nothing.
  - Read: F2, R2.
  - Depends: T0.0.
  - Owns: `spikes/t04/`, `docs/spikes/T0.4.md`.
  - Accept: the note answers (a) and, if needed, (b), with evidence and the working code.
  - Verify: `./mill spikes.t04.run`.
- [x] **T0.5 Spike: Uni behaviours the relay relies on** (M)
  - Do: answer (a) a per-route filter can answer 400, 403, 429 and 503 before the upgrade and the client sees that status; (b) filter and handler can read request headers; (c) two servers with different routes run in one process; (d) `send` may be called from another thread and keeps frame order; (e) what a `send` does when the peer stops reading, and after how long the connection ends; (f) the ping setting detects a dead peer and how fast; (g) what happens to a message over the size limit, and which close code the peer sees; (h) `YAML.parseDocument` with `set`, `remove` and `toYaml` keeps comments and flow lists, and how `YAML.fromYaml` reports an unknown key; (i) a 4 MiB text message passes Uni's client and server both ways; (j) a server bound to `0.0.0.0` accepts a request whose `Host` is a public IP address; (k) which server settings can change only at start.
  - Read: F10, F14, F16, SPEC 4.2 rules 2 and 7, 4.5.
  - Depends: T0.0.
  - Owns: `spikes/t05/`, `docs/spikes/T0.5.md`.
  - Accept: the note answers (a)–(k), each with a test or program embedded in the note.
  - Verify: `./mill spikes.t05.test`.
- [x] **T0.6 Spike: Caddy reload and forwarding** (S) — needs Docker
  - Do: answer (a) after the certificate files are replaced, a reload makes new handshakes get the new certificate; (b) whether open WebSockets survive the reload; (c) a plain HTTP site forwards WebSocket upgrades, sets `X-Obsctl-Client-Addr` to the socket address, and a caller-sent `X-Obsctl-Client-Addr`, `X-Obsctl-Client-Cert` or `X-Forwarded-For` does not reach the relay; (d) the Caddyfile for both doors of SPEC 4.4, with `/healthz` not forwarded.
  - Read: SPEC 4.4, 4.6, R7, the T0.3 note.
  - Depends: T0.3.
  - Owns: `spikes/t06/`, `docs/spikes/T0.6.md`.
  - Accept: the note answers (a)–(c) with evidence and contains the Caddyfile for (d).
  - Verify: `./mill spikes.t06.run`.
- [x] **T0.7 Spike: native image with client TLS** (S)
  - Do: build the client of T0.3 (c) and (d) as a GraalVM native image and repeat both checks; record the flags and configuration needed.
  - Read: F12, R6, the T0.3 note.
  - Depends: T0.3.
  - Owns: `spikes/t07/`, `docs/spikes/T0.7.md`.
  - Accept: the note shows both checks passing from the native binary, or names the fallback.
  - Verify: `./mill spikes.t07.nativeImage`, then the binary.
- [x] **T0.8 Publish the repository** (S) — owner go-ahead given 2026-11-28
  - Do: create the public repository `worxbend/obsctl-gateway`; push `main` and `phase-0`; require pull requests on `main`.
  - Depends: T0.0.
  - Owns: the remote.
  - Accept: the remote `main` equals the local one.

- [x] **CP0** — owner checkpoint, approved 2026-11-28 ("publish" and "resume"). The owner reads `docs/checkpoints/CP0.md` and the five spike notes, decides the one open point in the report, and enables the update tool if needed. The spec and plan already carry the spike results. On approval the orchestrator deletes the spike modules (keeping `docs/spikes/`).

### Phase 1: Walking skeleton

One client session over the plain door, from a real client library to a fake OBS.

- [x] **T1.1 Kernel** (M)
  - Do: `Sensitive[A]`; `CertificateFingerprint` as a value type that parses, normalises and prints the canonical text; configuration loading from a YAML file into a case class, where an unknown or missing key is an error naming the key (the loader compares the parsed document with the configuration type itself, because `YAML.fromYaml` ignores unknown keys, F21) and relative paths resolve against the file's directory; `*_file` and `*_env` references resolved into `Sensitive` values.
  - Read: SPEC 4.4 (Fingerprint), 4.5, 4.7 (Configuration, Secrets), the T0.5 note (h).
  - Depends: CP0.
  - Owns: `kernel/`.
  - Accept: `Sensitive` never prints its value. A fingerprint in upper case or with `:` separators parses to the canonical text; anything else is an error. An unknown key and a missing required key each fail with a message naming the key. A missing secret file is a typed error.
  - Verify: `./mill kernel.test`.
- [x] **T1.13 Kernel: loader hardening** (S)
  - Do: the four findings the T1.1 reviewer left open: refuse a configuration type that is not a case class, as a defect, instead of quietly checking nothing; report a malformed fingerprint in a file with the path of its key; name the arguments at the remaining codec call sites; re-flow the `ConfigFile` comment.
  - Read: SPEC 4.5, 4.7 (Configuration).
  - Depends: T1.1.
  - Owns: `kernel/`.
  - Accept: Loading with a type that is not a case class fails loudly. A malformed fingerprint at `clients[1].certificates[0]` fails with an error that names that path.
  - Verify: `./mill kernel.test`.
- [x] **T1.2 OBS handshake protocol** (M)
  - Do: `Hello`, `Identify`, `Identified` types with codecs over `WireMessage`; `PasswordVerifier` (salt, challenge, derived secret, constant-time check); close-code enum; the client handshake fixtures of SPEC 10.
  - Read: SPEC 4.2 rules 3–4, 4.7 (Protocol library), 5 (Password), 10 (fixtures), F2, F3, F13.
  - Depends: T1.1.
  - Owns: `protocol/obs/`.
  - Accept: the reference vector of SPEC 5 passes, and the result equals the protocol library's `Authentication.compute` for random inputs. Every fixture decodes. Each malformed input of rule 4 maps to its close code. No `com.worxbend.obs.websocket.client` type appears in this module's public API.
  - Verify: `./mill protocol.obs.test`.
- [x] **T1.3 Fake OBS server** (M)
  - Do: `FakeObsServer` on a Uni server: password on or off, `GetVersion`, replies to requests and batches that echo their ids, scripted events, forced close codes, a record of what it received.
  - Read: SPEC 10, F3, F4, the T0.5 note.
  - Depends: T1.2.
  - Owns: `testkit/`.
  - Accept: `obs-websocket-client-sttp` connects and calls `GetVersion`. A wrong password is closed with 4009. A second Identify is closed with 4008. A scripted event reaches the client.
  - Verify: `./mill testkit.test`.
- [x] **T1.4 Tunnel protocol** (S)
  - Do: every control message of SPEC 4.3 as a sealed type with `Weaver` codecs; the protocol version constant; the route and header names of SPEC 4.3 and 4.4.
  - Read: SPEC 4.3, 4.4.
  - Depends: T1.1.
  - Owns: `protocol/tunnel/`.
  - Accept: every message round-trips, with and without its optional fields. An unknown message type is a decode error value, not an exception.
  - Verify: `./mill protocol.tunnel.test`.
- [x] **T1.14 Protocol hardening** (M)
  - Do: what the reviewers of T1.2 and T1.4 left open, and one spec correction. In `protocol.obs`: the close codes of malformed frames as amended in SPEC 4.2 rule 4 (4006 for a missing or non-numeric `op`, 4003 for a missing `d`, 4004 for a `d` that is not an object); `Identify` never prints its `authentication`; `obsStudioVersion` in Hello is optional when decoding; the public-API test walks sub-packages. In `protocol.tunnel`: a `limits` value that is zero or negative is a decode error; a deeply nested frame comes back as a decode error value, not a `StackOverflowError`; the codec's comment names the coercions Uni performs.
  - Read: SPEC 4.2 rule 4, 4.3, 5 (Logging).
  - Depends: T1.2, T1.4.
  - Owns: `protocol/obs/`, `protocol/tunnel/`.
  - Accept: each malformed frame of SPEC 4.2 rule 4 maps to its amended close code. Printing an `Identify` shows no authentication value. A `limits` with a zero or negative value fails to decode. A frame nested 100,000 levels deep returns a decode error. Nothing public is renamed or removed.
  - Verify: `./mill protocol.obs.test + protocol.tunnel.test`.
- [x] **T1.5 Agent: OBS connector** (M)
  - Do: open an OBS connection for given session parameters with the local OBS password, complete the handshake, and expose the connection as a frame pipe; a one-shot OBS probe that returns `ObsStatus` (an empty `obsStudioVersion` in Hello, `Hello.UnknownObsStudioVersion`, becomes an absent one). In `testkit`, the two fidelity findings the T1.3 reviewer left: the fake checks the password before `rpcVersion`, and after Identified it closes a frame without an integer `op` with 4006, both as OBS does.
  - Read: SPEC 4.2 rules 5–6, 4.3 (rules 1, 4, 5), 4.7, F3.
  - Depends: T1.2, T1.3, T1.14.
  - Owns: `agent/`, `testkit/`.
  - Accept: against `FakeObsServer` it returns the negotiated version. A wrong local password yields `ObsAuthFailed`. An unreachable OBS yields `ObsUnreachable` within the timeout. Frames written to the pipe arrive unchanged. An Identify without `eventSubscriptions` stays without it.
  - Verify: `./mill agent.test`.
- [x] **T1.6 Relay: configuration and trust** (M)
  - Do: the configuration snapshot for every key of `relay.yml`; its validation (one role per fingerprint, password length, known keys), with `Seq` for every list because the loader does not check the elements of a `Set`; `TrustRegistry`; `Main` with the `check` command; the `Design` that later tasks extend.
  - Read: SPEC 4.4, 4.5, 4.7, 5 (Password).
  - Depends: T1.1, T1.13.
  - Owns: `relay/`.
  - Accept: the example file of SPEC 4.5 loads. A fingerprint with two roles, a password under 16 characters and an unknown key each fail `check` with a message naming the problem. `TrustRegistry` answers client, agent or none.
  - Verify: `./mill relay.test`.
- [x] **T1.7 Relay: listeners and agent control route** (M)
  - Do: the four findings the T1.6 reviewer left (an unknown option or extra argument is a usage error, exit 2; so is no argument at all; a blank `listen.host` is refused; an address block with host bits set is refused); the `run` command; the two listeners on `listen.host`, accepting the `Host` values the edge passes on (F21); the control route on the TLS-side listener, which requires exactly one canonical fingerprint header belonging to the agent; presence of the one agent with its OBS status; `Welcome`.
  - Read: SPEC 4.1, 4.3, 4.4, the T0.5 note.
  - Depends: T1.4, T1.6, T1.14.
  - Owns: `relay/`.
  - Accept: the agent fingerprint is accepted. A missing, malformed, duplicated or different fingerprint header is refused with 403 before the upgrade. The plain listener has no agent route. A second control channel replaces the first. Presence goes offline on disconnect.
  - Verify: `./mill relay.test`.
- [x] **T1.8 Agent: skeleton and control channel** (M)
  - Do: the two findings the T1.5 reviewer left (the `ObsFrameSink` comment says which thread calls `closed` and that frames may follow it; an OBS close with 1001 during the handshake counts as `ObsUnreachable`); `Main` with `run`; the configuration of SPEC 4.5; the `GatewayDialer` port (no implementation ships yet: tests supply one that dials the relay's TLS-side listener and sets the edge's headers); the control channel with `AgentHello` filled from one OBS probe.
  - Read: SPEC 4.3, 4.5, 4.7.
  - Depends: T1.4, T1.5, T1.14.
  - Owns: `agent/`.
  - Accept: against a scripted relay and `FakeObsServer`, `AgentHello` carries the real OBS versions; with OBS down it says unreachable. The example file of SPEC 4.5 loads; an unknown key fails with its name.
  - Verify: `./mill agent.test`.
- [x] **T1.9 Agent: sessions** (M)
  - Do: the three findings the T1.8 reviewer left (`GatewayDialer.dial` takes request headers, which the data channel needs for `X-Obsctl-Session`; `GatewayFrameSink.closed` names the link that closed, and `RelayControl` clears its channel only if it still holds that link; a binary frame from OBS closes the OBS connection with 1008, a code the JDK client can send); on `OpenSession`, open OBS, then the data channel with the session header, then send `SessionReady`; on failure `SessionFailed`; on `CancelSession` close; bridge frames both ways.
  - Read: SPEC 4.2 rules 5–8, 4.3 (rules 1–4).
  - Depends: T1.8.
  - Owns: `agent/`.
  - Accept: against a scripted relay and `FakeObsServer`, frames flow both ways unchanged and OBS's `Hello` and `Identified` are not forwarded. `SessionReady` comes after the data channel is open. A failed OBS open reports the right reason. `CancelSession` closes the OBS connection.
  - Verify: `./mill agent.test`.
- [x] **T1.10 Relay: client handshake** (M)
  - Do: the three findings the T1.7 reviewer left (a listener that cannot bind ends `run` with one line naming host and port and its own exit code; the start line names the ports instead of printing a case class; the comment in `AgentControl` names T3.4 for `TrustAck`); on the plain door, the upgrade filter (503 when the agent or OBS is down, 400 for `obswebsocket.msgpack`), Hello on open, the handshake state machine, Identify verification.
  - Read: SPEC 4.2 rules 1–4, 4.7 (Session handshake), 5 (Password), 10 (fixtures), F2, F5, F7, the T0.5 note.
  - Depends: T1.2, T1.7, T1.14.
  - Owns: `relay/`.
  - Accept: state-machine unit tests cover every transition and every close code of rule 4. Each client fixture, with `authentication` computed for the live challenge, is accepted (S2, first sentence). An upgrade while the agent is offline gets 503. No `Sec-WebSocket-Protocol` header is sent.
  - Verify: `./mill relay.test`.
- [x] **T1.11 Relay: session pairing** (M)
  - Do: the findings the T1.10 reviewer left (an upstream that finishes opening after its session was closed is closed, not leaked; `ClientSession` gains the way for the upstream to deliver frames and OBS's close code to the client; a request that offers `obswebsocket.json` together with `obswebsocket.msgpack` is accepted, SPEC 4.2 rule 2); after Identify, send `OpenSession`; the data route (the session header must name a waiting session, the fingerprint must be the agent's); pair the sockets; on `SessionReady` send Identified, then release buffered frames; pass frames through in both directions; close both sides when either closes.
  - Read: SPEC 4.2 rules 5–9, 4.3 (rules 2–4), the T0.5 note.
  - Depends: T1.10.
  - Owns: `relay/`.
  - Accept: frames arrive byte-identical in both directions, and none reaches the client before Identified. An unknown or already used session id is refused. Without `SessionReady` inside the budget the client is closed with 1011.
  - Verify: `./mill relay.test`.
- [x] **T1.12 End-to-end test** (M)
  - Do: two changes to `protocol.tunnel` that both sides asked for before the protocol freezes at CP1: `OpenSession.eventSubscriptions` becomes a 64-bit value like the one in Identify, and the `SessionEnded` message of SPEC 4.3 is added (codec and tests only; T2.1 uses it). Then, in `e2e` test sources, a `DirectGatewayDialer` and a runnable `LocalStack` (relay, agent and optionally `FakeObsServer` in one JVM, taking an OBS URL); tests driven by `obs-websocket-client-sttp`; a log capture that fails the test if the password appears.
  - Read: SPEC 10, S1, S8.
  - Depends: T1.9, T1.11.
  - Owns: `e2e/`, `protocol/tunnel/`; `relay/` and `agent/` for integration fixes.
  - Accept: S1. Three clients connected at once each get their own OBS connection. S8 for this run. `./mill e2e.test.runMain com.worxbend.obsctl.e2e.LocalStack` serves a client against a given OBS URL.
  - Verify: `./mill e2e.test`.
- [x] **T1.15 LocalStack for the checkpoint** (S)
  - Do: the three findings the T1.12 reviewer left: a `--host` option (default 127.0.0.1) so that a phone or another machine on the same network can reach the stack, with the printed address naming a host such a client can use; a gateway password the owner chose is not printed, only where it came from; the three-client test no longer depends on the total number of OBS connections, which the agent's monitor connection will change.
  - Read: SPEC 5 (Logging), R2.
  - Depends: T1.12.
  - Owns: `e2e/`.
  - Accept: With `--host` set to an address of this machine, a client connects through that address, and the printed address is that one. A gateway password taken from the environment does not appear in LocalStack's output. The three-client test passes with one more identified OBS connection open.
  - Verify: `./mill e2e.test`.

- [x] **CP1** — owner checkpoint, approved 2026-11-30 ("start phase 2"). The live obsctl check in `docs/checkpoints/CP1.md` was not run. R2 stays open until it is.

### Phase 2: Robust data plane

- [x] **T2.8 Shared command-line helpers** (S)
  - Do: move what the relay and the agent now hold as copies into the kernel: the stop signal and the check for unknown options and extra arguments. No behaviour changes.
  - Read: SPEC 4.7.
  - Depends: CP1.
  - Owns: `kernel/`, `relay/`, `agent/`, `e2e/`.
  - Accept: one implementation of each in the kernel, used by both executables; every existing test of `relay` and `agent` passes unchanged.
  - Verify: `./mill kernel.test + relay.test + agent.test`.
- [x] **T2.1 Close propagation** (M)
  - Do: SPEC 4.2 rule 8, except the two certificate removals and the plain-door switch, with `SessionEnded` carrying OBS's close code (SPEC 4.3 rule 9); a close the relay itself starts on a data channel, such as the 1003 for a binary frame, reaches the client as 1011, not as that code. From the T1.11 review: remove the unused test helpers and fix the test name that claims a timeout check.
  - Read: SPEC 4.2 rule 8, 4.3 (rule 9), S2, S4.
  - Depends: T1.12, T2.8.
  - Owns: `relay/`, `agent/`, `e2e/`.
  - Accept: an OBS close code reaches the client unchanged, including 4008 after a second Identify (S2). An OBS connection lost without a close frame closes the client with 1012. A client close ends the OBS connection. Losing the control channel closes every session with 1012.
  - Verify: `./mill e2e.test`.
- [x] **T2.2 Timeouts and liveness** (M)
  - Do: from the T1.11 review, the session-open timer starts before `OpenSession` is sent, so that a failed send cannot leave the session waiting for good; the Identify timeout; the session-open budget; `Heartbeat` and `HeartbeatAck` on the control channel; Uni's ping towards clients and on data channels; closing on a dead peer.
  - Read: SPEC 4.2 rules 4 and 9, 4.3 (rule 7), 4.5 (limits), F7, F8, F20, the T0.5 note.
  - Depends: T2.1.
  - Owns: `relay/`, `agent/`.
  - Accept: a client that never identifies is closed with 1008 after the timeout. A relay or an agent that stops answering is detected by heartbeat, and a silent client by ping, each within four ping intervals (S4).
  - Verify: `./mill relay.test + agent.test`.
- [x] **T2.3 Relay limits and slow consumers** (M)
  - Do: the message size limit; `max_sessions` and `max_pending_handshakes` enforced in the upgrade filter; `write_timeout_ms`; ending a stalled or overflowing session with 1013 from a thread that may block.
  - Read: SPEC 4.2 rules 2 and 7, 4.5 (limits), 4.7 (Resilience), 5 (Limits), F9, F10, F19, F21, R5, the T0.5 note.
  - Depends: T2.2.
  - Owns: `relay/`.
  - Accept: an oversized message ends only its own session, with 1009. A reader that stops reading has only its own session ended, within `write_timeout_ms` plus a margin, and memory stays bounded in the test. An upgrade beyond either limit gets 503.
  - Verify: `./mill relay.test`.
- [x] **T2.4 Agent resilience** (M)
  - Do: from the T1.9 review: a defect after `SessionReady` no longer sends `SessionFailed`; tests for OBS closing between Identified and `SessionReady` and for `CancelSession` while a session is still opening; one synchronisation scheme in `BridgedSession`, not a lock and an atomic reference together. Then: reconnect to the relay and to OBS with capped backoff and jitter; the OBS monitor connection with `ObsStatusChanged`; an explicit bound on what it queues towards the relay and towards OBS, because Uni's client send never blocks; clean shutdown.
  - Read: SPEC 4.3 (last paragraph), 4.7 (Resilience), F19, S3.
  - Depends: T2.2.
  - Owns: `agent/`, `e2e/`.
  - Accept: S3. Restarting the fake OBS or the relay is recovered without restarting the agent. A status change reaches the relay within 2 s.
  - Verify: `./mill agent.test + e2e.test`.
- [x] **T2.5 Abuse controls** (M)
  - Do: lockout after closes with 4009; the address allow-list; the caller's address from `X-Obsctl-Client-Addr`.
  - Read: SPEC 4.2 rule 2, 4.4 (Address header), 5 (Lockout, Address allow-list), F6.
  - Depends: T2.3.
  - Owns: `relay/`.
  - Accept: S7. An address outside a non-empty allow-list gets 403 before the upgrade, and so does a caller without the address header. Neither lockout nor the allow-list touches the agent routes.
  - Verify: `./mill relay.test`.
- [x] **T2.6 Drain and health** (S)
  - Do: on shutdown, send `Shutdown`, close sessions with 1012 and stop within `shutdown_timeout_ms`; `GET /healthz`.
  - Read: SPEC 4.2 rule 8, 4.3, 4.4 (Health), 4.5.
  - Depends: T2.5.
  - Owns: `relay/`.
  - Accept: a termination signal closes every session with 1012 within the timeout. `/healthz` answers 200 without a fingerprint while every enabled listener is up.
  - Verify: `./mill relay.test`.
- [x] **T2.7 Load harness** (M)
  - Do: a harness with N simulated clients and a fake OBS emitting meter events, measuring added latency, handshake times and memory; usable against `LocalStack` or a given address.
  - Read: S5, S6, R3, R5.
  - Depends: T2.4, T2.6.
  - Owns: `e2e/`.
  - Accept: S5. A 2-minute run of the S6 scenario passes; the 30-minute run is one documented command.
  - Verify: `OBSCTL_SLOW=1 ./mill e2e.test`.

- [x] **CP2** — report-only checkpoint. S3–S7 with evidence; the 30-minute soak (S6) run and its numbers recorded. Passed 2026-12-04. See `docs/checkpoints/CP2.md`.

### Phase 3: Certificates and rotation

- [x] **T3.1 Certificate script and test certificates** (S) — may run alongside phase 2
  - Do: `deploy/certs/new-cert.sh`, which creates a key, a self-signed certificate and a PKCS#12 file for a relay (with the IP address as subject alternative name), an agent or a client; test certificates with a far expiry date for one relay, one agent, two clients and one stranger; ignore rules that keep key material outside the test directory out of git.
  - Read: SPEC 4.6 (last paragraph), 5 (Private keys), 10 (last paragraph).
  - Depends: CP1.
  - Owns: `deploy/certs/`, `testkit/resources/certs/`, `.gitignore`.
  - Accept: the script produces all three files for each role, and the relay certificate lists the IP address. The test certificates load with the JDK. A `.key` or `.p12` file elsewhere in the tree is ignored by git.
  - Verify: the script run, shown in the task report.
- [x] **T3.2 Kernel: certificate reading and client TLS** (M) — may run alongside phase 2
  - Do: compute a fingerprint from a PEM certificate and read its expiry date; load a PKCS#12 identity; a trust manager, extending `X509ExtendedTrustManager`, that reads the current pin set from a supplier at every handshake; an `SSLContext` built from identity and trust manager.
  - Read: SPEC 4.4, 4.5 (Agent pin set), 5 (Private keys), F14, F17, R6, the T0.3 note.
  - Depends: T1.1, T3.1.
  - Owns: `kernel/`.
  - Accept: the fingerprint of a test certificate equals `openssl x509 -fingerprint -sha256` after normalisation. A TLS handshake with a local test server succeeds with a pinned certificate and fails with another. A pin added to the supplier after the first handshake is honoured, and a pin removed from it is refused on the next connection even when the server resumes TLS sessions (R6). A wrong identity password is a typed error. No key material can be printed.
  - Verify: `./mill kernel.test`.
- [x] **T3.3 Relay: TLS door for clients and the plain-door switch** (M)
  - Do: the client route on the TLS-side listener, which requires a fingerprint listed under `clients` and then the password handshake; `listen.plain.enabled`.
  - Read: SPEC 4.2 rules 1–2, 4.4, 5 (Client certificates, Fingerprint header).
  - Depends: T2.6.
  - Owns: `relay/`.
  - Accept: a registered fingerprint with the right password gets a session. A missing or unregistered fingerprint gets 403. The agent's fingerprint cannot open a client session. With the plain door off its listener is closed while the TLS door works (S11, without the edge).
  - Verify: `./mill relay.test`.
- [x] **T3.4 Relay: live reload** (M)
  - Do: compare a content hash of `relay.yml` and the password file every second; validate; swap the snapshot; apply rule 8 of SPEC 4.2 for removed certificates and for switching the plain door off; send `TrustUpdate` when `gateway_certificates` changes and log each `TrustAck` as `trust_ack pins=<list>`.
  - Read: SPEC 4.2 rule 8, 4.3 (TrustUpdate, TrustAck), 4.5 (Live reload, Password file), 4.6, 4.7 (Configuration).
  - Depends: T3.3.
  - Owns: `relay/`.
  - Accept: S12 without the edge. Removing the agent's fingerprint closes its channels with 1008 and client sessions with 1012 within 5 s. Switching the plain door off closes its sessions with 1012. A new password file applies to new connections and leaves open sessions alone. A changed restart-only key is logged as needing a restart.
  - Verify: `./mill relay.test`.
- [x] **T3.5 Relay: certificate commands** (M)
  - Do: `fingerprint`, `cert list`, `cert add`, `cert remove`, writing through a temporary file and a rename.
  - Read: SPEC 4.5 (Commands, Live reload), 4.6, the T0.5 note (h).
  - Depends: T3.4, T3.2.
  - Owns: `relay/`.
  - Accept: `fingerprint` prints the canonical fingerprint and the expiry date. `cert add` and `cert remove` change only the intended entries and keep comments. A running relay applies the change. Adding a fingerprint that already has another role fails with a clear message.
  - Verify: `./mill relay.test`.
- [x] **T3.6 Agent: identity, pinning and trust updates** (M)
  - Do: the real `GatewayDialer` using the identity file and the pin set, with the default `SSLContext` installed once at start, before the first connection (F17); `trust.yml`; `Welcome` and `TrustUpdate` handled by rule 6 of SPEC 4.3, answered with `TrustAck`; the `trust` command; the expiry warnings of R11.
  - Read: SPEC 4.3 (rule 6), 4.4, 4.5 (Agent pin set), 4.6, R6, R10, R11, the T0.3 and T0.7 notes.
  - Depends: T2.4, T3.2.
  - Owns: `agent/`.
  - Accept: against a local TLS test server the agent connects only when the server certificate is in its pin set, and presents its identity. A valid `TrustUpdate` is stored, acknowledged and survives a restart; an empty one, or one without the current connection's certificate, is refused and acknowledged with the old set. `trust` adds a pin; `trust --replace` replaces the set; a running agent follows a changed `trust.yml` within 5 s.
  - Verify: `./mill agent.test`.
- [x] **T3.7 Stack test: doors and trust** (M) — needs Docker
  - Do: the Caddyfile for both doors, starting from the one in the T0.6 note; a stack fixture that runs Caddy in a container in front of the relay, with the agent and a real client library using certificates, and that targets an already running stack when `OBSCTL_STACK_ADDRESS` is set.
  - Read: SPEC 4.4, 10 (Stack), S9–S11, R9, the T0.3, T0.4 and T0.6 notes.
  - Depends: T3.5, T3.6.
  - Owns: `e2e/`, `deploy/caddy/`, `build.mill`; `relay/` and `agent/` for integration fixes.
  - Accept: S9, S10, S11.
  - Verify: `OBSCTL_SLOW=1 ./mill e2e.test`.
- [x] **T3.8 Stack test: reload and rotation** (M) — needs Docker
  - Do: stack tests for certificate changes and the planned relay certificate rotation, each relay-certificate probe on a new `SSLContext` and the 1001 close at an edge reload asserted (F22); the log scan of S8 for the stack runs.
  - Read: SPEC 4.5 (Live reload), 4.6, S8, S12, S13, the T0.6 note.
  - Depends: T3.7.
  - Owns: `e2e/`; `relay/` and `agent/` for integration fixes.
  - Accept: S12, S13, and S8 for the stack runs.
  - Verify: `OBSCTL_SLOW=1 ./mill e2e.test`.

- [x] **CP3** — owner checkpoint. The owner runs the local stack and rotates a client certificate and the relay certificate with the documented commands. Approved when the owner said resume. See `docs/checkpoints/CP3.md`.

### Phase 4: Packaging and deployment

- [x] **T4.1 Relay image** (S)
  - Do: a Dockerfile for the relay on a pinned Temurin base, non-root, with a health check on `/healthz`, built for linux/arm64 and linux/amd64; `obsctl-relay` as the entry point so its commands run in the container.
  - Read: SPEC 4.4 (Health), 4.5, 6, D13.
  - Depends: CP3.
  - Owns: `deploy/relay/`, `relay/package.mill`.
  - Accept: both images build and start. `docker run … obsctl-relay check` validates a mounted configuration directory.
  - Verify: the build commands, shown in the task report.
- [x] **T4.2 Compose, edge and rotation script** (M) — needs Docker
  - Do: `compose.yaml` with the edge and the relay, publishing only the edge's two ports and mounting the configuration directory; an example `relay.yml`; `deploy/rotate-gateway-cert.sh` for the planned relay rotation; the edge mounts the certificate directory and is reloaded with `SIGUSR1`.
  - Read: SPEC 4.4, 4.5 (Live reload), 4.6, 5, F22, S13, S15, R9, the T0.6 note.
  - Depends: T4.1.
  - Owns: `deploy/compose.yaml`, `deploy/relay.example.yml`, `deploy/rotate-gateway-cert.sh`, `deploy/caddy/`, `e2e/`, `.github/workflows/stack.yml`.
  - Accept: S15 with the linux/amd64 image locally and with the linux/arm64 image on an arm64 CI runner. The rotation script completes S13 against the Compose stack and stops before touching the edge when the `trust_ack` line is missing.
  - Verify: `OBSCTL_SLOW=1 OBSCTL_STACK_ADDRESS=<address> ./mill e2e.test`; link to the arm64 CI run.
- [x] **T4.3 Agent release** (M)
  - Do: the agent's version comes from the build, replacing the constant in `AgentRelease`; native images built in CI on Linux x86_64 and macOS arm64 runners; a systemd user unit and a launchd agent; an example `config.yml`.
  - Read: SPEC 4.5, 6, S14, the T0.7 note.
  - Depends: CP3.
  - Owns: `agent/package.mill`, `deploy/agent/`, `.github/workflows/agent.yml`.
  - Accept: S14, with each binary proven by a CI run that starts it and runs `trust`.
  - Verify: `./mill agent.nativeImage`; links to the CI runs.
- [x] **T4.4 Runbook** (S)
  - Do: instance and OCI security list (ports 443 and 4455); creating the certificates; first start; installing the agent; connecting each client; every procedure of SPEC 4.6; upgrading; a regular check of the pins no update tool covers (the JDK, GraalVM and the Mill launcher).
  - Read: SPEC 4.4–4.6, 5.
  - Depends: T4.2, T4.3.
  - Owns: `docs/runbook.md`.
  - Accept: every step is a command or a file edit. Each of the six rotation procedures is one numbered list.
- [x] **T4.5 Release workflow** (S) — owner go-ahead needed
  - Do: on a version tag, build and publish the multi-architecture image, the two agent binaries and their checksums; keep a changelog.
  - Depends: T4.1, T4.3.
  - Owns: `.github/workflows/release.yml`, `CHANGELOG.md`.
  - Accept: a test tag produces all artefacts.
  - Verify: link to the workflow run.

- [ ] **CP4** — owner checkpoint and owner action. The owner deploys on OCI with the runbook; real obsctl controls the owner's OBS from another network.

### Phase 5: First release

- [x] **T5.1 README** (S)
  - Do: what it is, the topology diagram, a five-minute quick start with the local Compose stack, the security model in ten lines, links to the site.
  - Depends: T4.4.
  - Owns: `README.md`, `.github/workflows/readme.yml`.
  - Accept: every quick-start command runs in a fresh container in CI.
  - Verify: link to the CI run.
- [x] **T5.2 Project site** (M)
  - Do: a GitHub Pages microsite in the style of the sibling project sites, with a Pages workflow: overview, deploy, agent install, connecting each client, certificates and rotation, security model.
  - Read: `docs/runbook.md`.
  - Depends: T4.4.
  - Owns: `site/`, `.github/workflows/pages.yml`.
  - Accept: the site builds in CI and has the six pages. S16 is judged by the owner at CP5.
  - Verify: link to the CI run.
- [x] **T5.3 Observability** (M)
  - Do: one-line structured logs carrying a session id; counters for sessions, frames, bytes and refusals by reason, logged at session end and at an interval. No new dependency.
  - Read: SPEC 5 (Logging).
  - Depends: T4.4.
  - Owns: `relay/`, `agent/`.
  - Accept: one session can be followed through relay and agent logs by its id. S8 still holds.
  - Verify: `OBSCTL_SLOW=1 ./mill __.test`.
- [ ] **T5.4 Measurements on the deployment** (S) — needs the owner's OCI instance
  - Do: run the load harness of T2.7 against the deployed gateway from another network; record S5 and S6 numbers and the session-open time (R3).
  - Depends: CP4.
  - Owns: `docs/checkpoints/measurements.md`.
  - Accept: the numbers are recorded, and any miss has a follow-up task.
- [x] **T5.5 Security review** (M)
  - Do: a read-only review of the four boundaries (plain door, TLS door, agent tunnel, configuration file and commands) against SPEC 5; each finding becomes a task.
  - Read: SPEC 4.4, 5, 13.
  - Depends: T4.4.
  - Owns: `docs/checkpoints/security-review.md`.
  - Accept: every requirement of SPEC 5 is marked met with the test that shows it, or has a finding.
- [ ] **T5.6 Client compatibility run** (M) — owner action
  - Do: obsctl, obsctl-rs, obs-stats, SceneDeck and SceneDeck Android against the deployed gateway over `ws://`: connect, read state, change a scene, receive events, reconnect after an agent restart.
  - Depends: CP4.
  - Owns: `docs/checkpoints/compatibility.md`.
  - Accept: a result per client and per step; any failure has a follow-up task.
- [x] **T5.7 Owner-only secret files** (M)
  - Do: refuse a gateway password file, an agent identity file, and an identity password file when group or other permission bits are set. 0600 and 0400 load. The error names the path and not the secret. A test shows the relay service does not mount the certificate directory.
  - Read: SPEC 5 (Password, Private keys), `docs/checkpoints/security-review.md` F1 and F2, `agent/src/adapter/TrustFile.scala`.
  - Depends: T5.5.
  - Owns: `kernel/`, `relay/`, `agent/`, `e2e/`, `docs/checkpoints/security-review.md`.
  - Accept: F1 and F2 are met by tests. A wider mode is refused. The relay service still has no certificate volume.
  - Verify: `OBSCTL_SLOW=1 ./mill __.test`.
- [x] **T5.8 SPEC 5 test gaps** (S)
  - Do: the tests named by F3 through F7. No new config key. The 1006 drop test waits 15 seconds on its own.
  - Depends: T5.5, T5.7.
  - Owns: the tests and `docs/checkpoints/security-review.md`.
  - Accept: F3 through F7 are met by tests.
  - Verify: `OBSCTL_SLOW=1 ./mill __.test` on `bbdc246`.

- [ ] **CP5** — owner checkpoint. Every success criterion is met or has an accepted follow-up; the owner judges S16. First release tagged.

### Phase 6: TLS in the clients

Each task changes another repository and needs the owner's go-ahead. Each client keeps `ws://` and gains
`wss://` with: a list of relay fingerprints to pin, and a client certificate with its key.

- [x] **T6.1 obsctl** (Crystal) (M) — owner go-ahead needed
- [x] **T6.2 obsctl-rs** (M) — owner go-ahead needed. Same keys in the shared `config.yml`; `native-tls` is already compiled in.
- [x] **T6.3 obs-stats** (M) — owner go-ahead needed. Needs a TLS feature of its WebSocket crate.
- [x] **T6.4 SceneDeck** (M) — owner go-ahead needed. Needs the `tls` feature of `obws`; reverses its recorded "skip TLS" decision.
- [x] **T6.5 SceneDeck Android** (M) — owner go-ahead needed. Certificate and key imported into the Android keystore.
  - Accept (each): the client connects to the TLS door with its certificate and the pinned relay fingerprint, refuses another relay certificate, and still connects over `ws://` to a local OBS.

- [ ] **CP6** — owner checkpoint. All five clients use `wss://`; the plain door is switched off on the owner's gateway.

## 5. Where each success criterion is proven

| Criterion | Task | Criterion | Task |
| --- | --- | --- | --- |
| S1 | T1.12 | S9 | T3.7 |
| S2 | T1.10, T2.1 | S10 | T3.7 |
| S3 | T2.4 | S11 | T3.3, T3.7 |
| S4 | T2.1, T2.2 | S12 | T3.4, T3.8 |
| S5 | T2.7, T5.4 | S13 | T3.8, T4.2 |
| S6 | T2.7, T5.4 | S14 | T4.3 |
| S7 | T2.5 | S15 | T4.2 |
| S8 | T1.12, T3.8 | S16 | T5.1, T5.2, CP5 |

## 6. Risks that change this plan

The full list is SPEC 13.

| Risk | If it happens |
| --- | --- |
| R3 session-open time | A new task after T2.7: a small pool of data channels opened in advance. |
| R6 client TLS through Uni | T3.6 uses the JDK WebSocket client behind `GatewayDialer`; if the native image is the problem, T4.3 ships a JAR with a runtime image. |
| R7 a Caddy reload closes every session | Accepted in SPEC 4.6. If the owner wants no interruption on a relay certificate change: a spike of another TLS front before T3.7. |
| R8 licence of the protocol library | A new task before T4.5: our own codec for the three handshake messages. |
