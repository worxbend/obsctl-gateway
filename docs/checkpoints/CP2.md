# Checkpoint 2: the data plane under failure, load and abuse

Date: 2026-12-04. Report-only. The criteria below passed, so phase 3 starts without waiting for an owner decision.

The live OBS check from checkpoint 1 was still not run. R2 stays open until it is.

## Tasks

T2.8 through T2.7 are on `main`. T3.1 and T3.2 landed during this phase because the plan allows them beside phase 2. Each task was built in its own worktree and checked by a separate reviewer.

| Task | What it added |
| --- | --- |
| T2.8 | One stop signal and one unknown-argument check in the kernel, used by relay and agent |
| T2.1 | OBS close codes reach the client; a lost OBS connection is 1012 |
| T2.2 | Identify timeout 1008; heartbeats; a silent peer closes within four ping intervals |
| T2.3 | Message size, session caps, write timeout; a slow session ends with 1009 or 1013 |
| T2.4 | Reconnect to the relay and to OBS; OBS status within 2 s; bounded queues |
| T2.5 | Lockout after 4009; address allow-list; `X-Obsctl-Client-Addr` |
| T2.6 | `Shutdown` on drain, client close 1012, `GET /healthz` with no fingerprint |
| T2.7 | Loopback latency and the soak harness |
| T3.1, T3.2 | Certificate script, test certificates, pinned client TLS in the kernel |

## Evidence

The three gates on `c2189b8`, before this report: `./mill __.compile`; `OBSCTL_SLOW=1 ./mill __.test` 971/971; `./mill mill.scalalib.scalafmt/checkFormatAll` 22/22.

| Claim | Evidence |
| --- | --- |
| S3. A stopped agent refuses the upgrade with 503. The next attempt succeeds when the agent returns. | `EndToEndTest`, "S3: a stopped agent refuses the client with 503, and the next attempt succeeds when it returns" (136 ms in the green suite). Restart without restarting the agent: "restarting the fake OBS is recovered without restarting the agent, within 2s" and `RelayControlTest`, "restarting the relay is recovered without restarting the agent". |
| S4. Killing OBS closes the client with OBS's code or 1012 within 5 s. Killing the agent closes its sessions within four ping intervals. | `EndToEndTest`, "S2: an OBS close code reaches the client unchanged, including 4008 after a second Identify" (63 ms) and "an OBS connection lost without a close frame closes the client with 1012" (53 ms). `LivenessTest`, "an agent that stops sending Heartbeat closes client sessions with 1012 within four intervals" (743 ms; the test interval is 200 ms, so four intervals is 800 ms). A silent client closes with 1011 in the same suite (613 ms). |
| S5. Loopback adds under 10 ms p95. Hello within 100 ms of the upgrade. Identified within 500 ms of Identify. | `LoadHarnessTest`, "S5: on loopback the gateway adds under 10 ms p95, Hello within 100 ms, Identified within 500 ms" (passed, 5.85 s). The 30-minute run below measured the same three: added p95 0.258 ms, Hello 0.283 ms, Identified 12.816 ms. |
| S6. Eight clients at 20 events/s for 30 minutes, flat memory, no dropped session. | The command below, 2026-12-04 20:34–21:04, exit 0. Also the 2-minute gate test "S6: eight clients at 20 events per second for 2 minutes drop no session and memory stays bounded" (120.81 s, 19200 events, fewest 2400, dropped 0, heap growth 28928 bytes). |
| S7. Five wrong passwords from one address lock it. Other addresses are unaffected. | `AbuseControlsTest`, "five closes with 4009 from one address get 429, and another address still upgrades". `ClientLockoutTest`, "five closes with 4009 within the window lock that address for the duration, and no other address". Allow-list 403, including a missing header, and agent routes left alone: the same `AbuseControlsTest` class. |

### 30-minute soak

```text
clients: 8
eventsPerSecond: 20
durationMillis: 1800000
addedLatencyP95Millis: 0.258
roundTripP95Millis: 0.997
directRoundTripP95Millis: 0.739
helloAfterUpgradeMaxMillis: 0.283
identifiedAfterIdentifyMaxMillis: 12.816
eventsReceived: 288000
fewestEvents: 36000
droppedSessions: 0
heapBeforeBytes: 12276632
heapAfterBytes: 12616784
rssBeforeBytes: 283750400
rssAfterBytes: 282841088
```

288000 events is 8 × 20 × 1800. The quietest client also received 36000, which is 20 × 1800. Heap grew 340152 bytes. RSS fell by 909312 bytes. No session dropped.

## How to try

About 31 minutes. It uses a fake OBS in this process. It does not touch a real OBS.

```sh
cd ~/Projects/obsctl-gateway && git switch main
./mill e2e.test.runMain com.worxbend.obsctl.e2e.LoadHarness \
  --clients 8 --events-per-second 20 --duration 30m
```

A shorter look at the same shape is `OBSCTL_SLOW=1 ./mill e2e.test` (the S5 check and a 2-minute S6 run).

## What is not there yet

- The client route is not on the TLS door, and the plain door cannot be switched off (T3.3).
- The agent still dials the relay inside the test JVM without presenting a certificate (T3.6).
- No Caddy, no image, no native agent, no release tag. The first tag is checkpoint 5.
- No client repository speaks mutual TLS. That is phase 6, and each of those edits needs the owner.

## Deviations

1. T2.3 had two reviews without a clean verdict. The owner said "resume" on 2026-12-04, which allowed a third round. That round was clean. `adopt()` can still lose the race with expiry; that finding was Optional and was left.
2. The first two full suites after the T2.7 merge failed while the 2-minute soak ran beside older tests. `LocalStackTest` was reading the banner at the connect line, before the trusted-network warning. `c2189b8` waits for the last banner line and allows 30 s for startup. The third suite was 971/971. One earlier failure in `RelayHeartbeatTest` and one in `ClientTlsTest` did not repeat and were not patched.
3. The 30-minute command was not part of the merge gate. It was run once, in-process, after T2.7 was on `main`. `--address` was not used.
4. Lockout tests drive a clock they inject. They do not wait 60 s of wall time. There is no IPv6 socket test; address blocks are parsed and checked in `AddressBlockTest`.

## Risks

- R2 stays open. The real obsctl check in `docs/checkpoints/CP1.md` was not run.
- R3 stays open. On loopback, Identified followed Identify in 12.816 ms during the soak. Nothing here measured a poor link, and no data channel is opened in advance.
- R5 did not show up on this soak: heap grew 332 KiB and RSS fell, with no dropped session. A client that stops reading is a different case. T2.3 closes that session. This run did not include one.

## Next

Phase 3: T3.3 (relay TLS door) and T3.6 (agent identity and pins) together. T3.4 waits for T3.3.
