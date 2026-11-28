# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

obsctl-gateway relays obs-websocket 5.x sessions from several clients to one OBS Studio on a private
host: `clients → relay ← agent → OBS`. To a client the relay is an ordinary OBS WebSocket server. Trust
between the parts is a pinned certificate fingerprint in both directions. There is no API server, no UI,
no database and no user accounts: each process has one configuration file.

The first lines of `PLANS.md` say whether the owner has approved the design and which phase is current.

## Where to look, and when

- **Working a task from `PLANS.md`:** read its section 1 ("How to work this plan"), your task entry, the spec parts the entry names under `Read`, and always `SPEC.md` sections 9 (style) and 11 (boundaries).
- **Unsure whether something is allowed:** `SPEC.md` section 11 (boundaries). When in doubt, stop and mark the task blocked.
- **Adding or changing a dependency or a version:** `SPEC.md` section 6 lists what may be added without asking.
- **Why a design choice was made:** `SPEC.md` sections 3 (findings) and 12 (decisions).

`SPEC.md`, `PLANS.md`, `GOALS.md` and this file are edited only by the orchestrating session.

## Commands

Mill through the committed `./mill` launcher. Mill downloads the JDK and GraalVM itself; no system JDK is
needed. Versions are in `Versions` in `build.mill` and nowhere else.

```sh
./mill __.compile                                          # gate 1
./mill __.test                                             # gate 2
./mill mill.scalalib.scalafmt/checkFormatAll               # gate 3 (./mill mill.scalalib.scalafmt/ reformats)
./mill relay.test                                          # one module
./mill relay.test.testOnly 'com.worxbend.obsctl.relay.*'   # one package or suite (UniTest)
./mill agent.nativeImage                                   # agent binary
OBSCTL_SLOW=1 ./mill e2e.test                              # also the Docker, timing and soak tests
./mill relay.test + agent.test                             # several tasks: join them with +
./mill resolve __                                          # list modules and tasks
```

Quote Mill selectors containing `[`, `{` or `*` in zsh.

## Build layout

- `build.mill` (Scala DSL) holds only shared conventions: `Versions` and `ObsctlScalaModule` (Scala version, JDK, `-release:25`, `-Werror` warning flags, the Uni dependency, the wvlet Maven repository, the inner `UniTests` trait). Change versions and flags there.
- Every module folder has its own definition: `package.mill.yaml` for settings and `moduleDeps` only; `package.mill` (`package build.<path>`, ``object `package` extends build.ObsctlScalaModule``) when it adds dependencies or packaging.
- A grouping folder (`protocol/`) holds a one-line `package.mill`; Mill needs it to find the modules below.
- In YAML a test module is declared inline: `object test:` with `extends: build.<module path>.UniTests`.
- Sources in `<module>/src`, tests in `<module>/test/src`. Scala package per module: `com.worxbend.obsctl.<module path>`.
- Modules: `kernel`, `protocol.obs`, `protocol.tunnel`, `relay`, `agent`, `testkit`, `e2e`; throwaway spike modules go under `spikes/<id>/`. Dependencies point one way: `kernel ← protocol.* ← relay / agent`.

## Invariants

- After the OBS `Identified` message, frames pass through byte-for-byte. Each client session has its own OBS connection.
- Send a `Sec-WebSocket-Protocol` header only when the client requested one.
- When the agent or OBS is unavailable, answer the HTTP upgrade with 503; the WebSocket is never opened.
- On the TLS door a caller is accepted only with a registered fingerprint; a missing fingerprint header is a refusal. Fingerprint decisions go through `TrustRegistry`.
- The OBS password stays on the OBS host. Passwords and private keys live in `Sensitive` and never reach logs, errors or `toString`.
- In main sources only `protocol.obs` imports `com.worxbend.obs.websocket.client` types; tests in `testkit` and `e2e` may use the client library.
- Uni specifics: WebSocket routes match the exact path; server-level filters do not run on upgrades, so use the per-route filter; `import wvlet.uni.test.*` for UniTest matchers.
- Acting on a real OBS instance (scene changes, starting a stream) needs the owner's explicit permission each time.

## Versions

The owner's rule: always the latest stable release of every library, the JDK, GraalVM and tools. Look the
current release up before pinning (Maven Central, the project's release page, the coursier JVM index);
a pin copied from a sibling repository or from memory is out of date. `-release:25` stays while the newest
GraalVM is 25, because the agent's native image uses the shared modules.
