# Checkpoint 3: certificates through Caddy

Date: 2026-12-05. Owner checkpoint. Approved when the owner said resume. Phase 4 starts.

The live OBS check from checkpoint 1 was still not run. R2 stays open until it is.

## What the owner is asked to do

1. Read the evidence below.
2. Optionally rerun the stack. It needs Docker, takes about three minutes, and uses a fake OBS. It does not touch a real OBS:

   ```sh
   cd ~/Projects/obsctl-gateway && git switch main
   OBSCTL_SLOW=1 ./mill e2e.test
   ```

3. Say whether phase 4 may start, or what to change.

`deploy/rotate-gateway-cert.sh` and the Compose file are phase 4 (T4.2). They are not on `main`. The rotation the suite runs uses `deploy/certs/new-cert.sh`, `obsctl-relay cert add` / `cert remove`, and a Caddy reload with `SIGUSR1`.

## Tasks

T3.1 through T3.8 are on `main`. T3.4 had two reviews without a clean verdict; the owner allowed a third round, and that round was clean. T3.7 had one review that required a fix; the second review was clean.

| Task | What it added |
| --- | --- |
| T3.1 | `deploy/certs/new-cert.sh` and test certificates |
| T3.2 | Pinned client TLS in the kernel |
| T3.3 | Client route on the TLS door, and the plain door can be left unbound |
| T3.4 | Live reload of `relay.yml` and the password file |
| T3.5 | `fingerprint`, `cert list`, `cert add`, `cert remove` |
| T3.6 | Agent identity, `trust.yml`, `TrustUpdate`, and `trust --replace` |
| T3.7 | Caddy in front of the relay; S9–S11 |
| T3.8 | Client certificate changes and relay certificate rotation through that edge; S12, S13, S8 |

## Evidence

The three gates on `160e295`, before this report: `./mill __.compile` 717/717; `OBSCTL_SLOW=1 ./mill __.test` 971/971; `./mill mill.scalalib.scalafmt/checkFormatAll` 22/22.

| Claim | Evidence |
| --- | --- |
| S9. A registered client with the pinned relay certificate and the password connects through the edge. No certificate, an unregistered certificate, and a wrong password are refused. The client refuses an unpinned relay certificate. | `StackDoorsTest`, the five tests whose names start with `S9:`. |
| S10. Only the agent certificate opens the agent routes. The agent refuses an unpinned relay certificate. A client certificate cannot open an agent route, and the agent certificate cannot open a client session. A caller that reaches the relay around the edge gains nothing. | `StackDoorsTest`, the five tests whose names start with `S10:`. The bypass test sends the registered client fingerprint and the registered agent fingerprint from outside the private network. Any HTTP status fails. `GetVersion` still works through Caddy. Docker publishes only ports 443 and 4455. |
| S11. With the plain door off, `ws://` is refused and `wss://` still works. | `StackDoorsTest`, `S11: with the plain door switched off, ws:// is refused while wss:// keeps working`. |
| S12. A client fingerprint change takes effect within 5 s. The removed session closes with 4011. An invalid file is rejected and the running configuration stays. | `StackRotationTest`, `S12: adding a client fingerprint and removing the old one takes effect within 5 s without a restart` (4011, deadline 5 s) and `S12: an invalid configuration file is rejected and the running one stays`. |
| S13. After `cert add --gateway` the agent holds the new pin. The edge reload ends open sessions with 1001 and the agent reconnects. `trust --replace` restores an agent that missed the pin. | `StackRotationTest`, the three tests whose names start with `S13:`. Each relay-certificate probe uses a new `SSLContext`. The reload is `SIGUSR1`. |
| S8. The stack logs contain no password and no private key. | `StackRotationTest`, `S8: no password or key material appears in logs during the stack runs`. |

## How the suite rotates

These are the SPEC 4.6 steps the tests run. They are not a Compose deployment.

1. `deploy/certs/new-cert.sh` writes a key, a certificate, and a PKCS#12 file. The PKCS#12 password is not printed.
2. `cert add --client NAME <cert.pem> --config relay.yml`, then `cert remove <old fingerprint> --config relay.yml`. The relay reloads the file. The old session closes with 4011 within 5 s.
3. `cert add --gateway <cert.pem> --config relay.yml`. The agent stores the new pin. The OBS host is not touched.
4. The edge certificate files are replaced and Caddy is reloaded with `SIGUSR1`. Open sessions end with 1001. The agent reconnects.
5. An agent that did not take the pin is restored with `trust --replace`.

## What is not there yet

- No Compose file, no relay image, no `deploy/rotate-gateway-cert.sh`. Those are T4.1 and T4.2.
- No runbook, no release tag. The first tag is checkpoint 5.
- No client repository speaks mutual TLS. That is phase 6.
- `OBSCTL_STACK_ADDRESS` is parsed and was not run against an already running stack. On that path a status other than 101 still counts as a closed bypass.

## Deviations

1. T3.4's second review found that a late `onOpen` replaced the held agent channel and closed the live one with 1000, so the revocation never ran. The third round closed that socket with 1008 and left the held channel in place.
2. T3.7's first review found that the bypass test never sent a registered fingerprint. The fix binds the relay on the private network and publishes only the edge.
3. After `trust --replace` in the rotation test, the agent logs that the offered pin set lacks the new connection certificate and keeps the pin it just stored. That is SPEC 4.3 rule 6. The session comes back, and `trust.yml` has the new pin. `relay/` and `agent/` were not changed for that log line.

## Risks

- R2 stays open. The real obsctl check in `docs/checkpoints/CP1.md` was not run.
- R3 stays open. Nothing in this phase measured a poor link.
- R9 is the reason the relay is unpublished. The stack test shows a direct caller with a registered fingerprint gets no session. A caller who can reach the relay listener can still claim any certificate, because the header is the trust decision.
- R10 stays open for a leaked relay key. `trust --replace` is the recovery, and the suite uses it. A `TrustUpdate` on a channel protected by the leaked key is not trusted.

## Next

Phase 4 starts when the owner approves this checkpoint. The first task is T4.1, the relay image.
