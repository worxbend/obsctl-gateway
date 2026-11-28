# Checkpoint 0: foundations and spikes

Date: 2026-11-28. Branch: `phase-0`. Owner checkpoint.

**Owner's response (2026-11-28): "publish" and "resume".** The repository was published (T0.8) and the run
continues. The owner chose no alternative for the open point below, so the recommended option stands: a
relay certificate change reconnects everyone once. Say so if that is not what was meant.

## What the owner is asked to do

1. Decide the one open point below ("A relay certificate change reconnects everyone").
2. Give the go-ahead to publish the repository (T0.8), or say not yet. T0.1 (CI) waits for it.
3. Approve the spec and plan changes listed under "Changes made from the spike results".

## Tasks

| Task | State | Evidence |
| --- | --- | --- |
| T0.0 First commit | Done | `b48a514` on `main`; `phase-0` exists |
| T0.2 Decision records | Done | `docs/decisions/` has ADR-001 to ADR-014 and an index; reviewed clean |
| T0.3 Spike: mutual TLS through Caddy | Done | `docs/spikes/T0.3.md`; `./mill spikes.t03.run`: 8 of 8 checks; reviewed clean after one fix round |
| T0.4 Spike: subprotocol request | Done | `docs/spikes/T0.4.md`; `./mill spikes.t04.run`; reviewed clean |
| T0.5 Spike: Uni behaviours | Done | `docs/spikes/T0.5.md`; `OBSCTL_SLOW=1 ./mill spikes.t05.test`: 35 tests; reviewed clean after one fix round |
| T0.6 Spike: Caddy reload and forwarding | Done | `docs/spikes/T0.6.md`; `./mill spikes.t06.run`: 17 of 17 checks; one required wording fix applied (see Deviations) |
| T0.7 Spike: native image with client TLS | Done | `docs/spikes/T0.7.md`; native binary, 4 of 4 checks, no JDK on the path; reviewed clean |
| T0.8 Publish the repository | Done | https://github.com/worxbend/obsctl-gateway is public; `main` and `phase-0` are pushed; `main` takes changes through pull requests only |
| T0.1 Conventions and CI | Done | Pull request #1: CI green on the final commit, and red on a deliberately mis-formatted file; reviewed clean |

The three gates pass on `phase-0` after every merge.

## What the spikes showed

| Question | Answer | Where |
| --- | --- | --- |
| Can Caddy require a client certificate without a certificate authority and tell the relay which one it was? | Yes. It forwards `sha256:<hex>` in a header and replaces any value the caller sent. | T0.3 |
| Can the agent connect by IP address with its own certificate and a pinned relay certificate, through Uni? | Yes, on the JVM and as a native binary on Linux x86_64, with no extra build flags. A pin added at run time is honoured without a restart. | T0.3, T0.7 |
| Does SceneDeck Android's subprotocol request work against Uni? | Yes. No rule is needed at the edge. | T0.4 |
| Does Uni do what the relay needs: refuse upgrades with a status, read headers, run two listeners, keep frame order, carry 4 MiB messages, edit YAML in place? | Yes, with the differences listed below. | T0.5 |
| Does a Caddy reload pick up a replaced certificate? | Yes, on `SIGUSR1` with the admin API off. | T0.6 |
| Do open connections survive that reload? | **No.** Every open WebSocket on both doors is closed. | T0.6 |

Not covered by any spike: macOS arm64, an Android device, TLS 1.2, IPv6, and refusing a removed pin when
the server resumes TLS sessions. Each has a task that covers it (T4.3, CP1, T3.2).

## The open point: a relay certificate change reconnects everyone

A Caddy reload closes every open WebSocket: clients see close code 1001, and the agent tunnel drops too.
Replacing the relay's certificate needs a reload, so it interrupts every session once. The agent
reconnects by itself. obsctl, obsctl-rs, obs-stats and SceneDeck Android reconnect by themselves;
SceneDeck needs its Connect button.

This does not affect the other rotations. Adding or removing a client certificate, cutting a client off,
and changing the password are applied by the relay alone, with no reload and no interruption.

| Option | Cost |
| --- | --- |
| **Accept it (recommended, and what the spec now says).** | Everyone reconnects once on a relay certificate change, which is rare and planned. After a key leak, dropping every session is wanted anyway. |
| Use a TLS front that swaps certificates without closing connections, for example HAProxy. | A new spike before T3.7, a changed decision D6, and a different configuration language. |

Goal G5 and criterion S13 were reworded to say this plainly.

## Changes made from the spike results

Spec:

- **Findings F17–F22** added; F10 narrowed to the relay's server side.
- **Liveness (4.3 rule 7, new).** Uni's client does not tell the agent about a dead relay, and Uni's server needs about three ping intervals to notice a dead peer. The tunnel now has its own `Heartbeat` and `HeartbeatAck` messages. S4 changes from "two ping intervals" to "four". The default ping interval drops from 20 s to 5 s, so the bound is 20 s.
- **Slow consumers (4.2 rule 7, 4.7).** The relay sets a write timeout (`limits.write_timeout_ms`, new, restart-only) and closes a stalled session from a thread that may block. The agent bounds its own queues, because Uni's client never blocks on send.
- **Configuration (4.5).** Our loader checks for unknown keys itself, because Uni's YAML reader ignores them. `cert add` and `cert remove` keep comments; the layout of the edited list may change. `max_sessions` is enforced in the upgrade filter so that it stays live-reloadable.
- **Edge (4.4).** The TLS door sets `strict_sni_host insecure_off`; the address header carries the IP address only and `X-Forwarded-For` is removed; `/healthz` is answered by the edge with 404; the edge reloads on `SIGUSR1` and mounts the certificate directory.
- **Rotation (4.6), G5, S13.** A relay certificate change reconnects everyone once.
- **Risks.** R2 closed. R6 and R7 reduced to what is still unproven. R5 extended with the client-side queue.

Plan: T1.1, T1.7, T2.2, T2.3, T2.4, T3.2, T3.6, T3.7, T3.8 and T4.2 now name these facts in `Do`,
`Read` or `Accept`. ADR-006 gained one consequence line.

## Owner actions left from T0.1

None of these blocks the run.

1. **Let update pull requests trigger CI (recommended).** Create a GitHub App for Scala Steward (Settings > Developer settings > GitHub Apps > New GitHub App; webhook off; repository permissions Contents and Pull requests read and write, Metadata read-only), install it on this repository only, and add three repository secrets: `SCALA_STEWARD_APP_ID`, `SCALA_STEWARD_APP_INSTALLATION_ID` and `SCALA_STEWARD_APP_PRIVATE_KEY` (the whole `.pem` content). Without the App, Scala Steward opens pull requests as `github-actions[bot]` and CI does not start on them by itself.
2. **After this checkpoint's pull request is on `main`:** the update workflow gets its first run (`gh workflow run scala-steward.yml`), and Dependabot starts by itself. The orchestrator checks both.
3. **Optional:** set Settings > Actions > General > Workflow permissions to read-only. The workflows already declare their own permissions.

No tool updates the JDK and GraalVM pins or the Mill launcher script; the runbook (T4.4) gets a regular manual check for them.

## Deviations from the plan's own rules

1. **T0.0 was split.** The first commit is done; creating the public repository became T0.8 and waits for the owner.
2. **T0.6 and T0.7 started when T0.3 was reviewed clean but not yet merged.** They read the T0.3 note from its worktree. All three are merged now.
3. **One required review finding was fixed by the orchestrator, not the implementer, and not re-reviewed:** a sentence in the T0.6 note gave a wrong reason for a correct result. The reviewer had verified the correct reason; its wording was used.
4. **Optional review findings** (wording in notes and decision records) were applied by the orchestrator at merge time.
5. **The first workflow run was cut off by a session restart.** T0.3 and T0.5 were continued from the uncommitted work left in their worktrees.

## How to try the result

The spike modules were deleted when the owner said to resume. Each note under `docs/spikes/` embeds the
code and configuration that ran; to run a spike again, check out the commit before the deletion:

```sh
git switch --detach c2d5c0a
./mill spikes.t03.run                    # mutual TLS through Caddy; needs Docker
./mill spikes.t06.run                    # certificate reload, both doors, edge headers; needs Docker
OBSCTL_SLOW=1 ./mill spikes.t05.test     # Uni behaviours
./mill spikes.t07.nativeImage            # native agent-style client; the note says how to run the binary
```

## Next

T0.1, then the pull request from `phase-0` to `main`, then phase 1 (T1.1 first).
