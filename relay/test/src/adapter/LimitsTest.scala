package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.kernel.Sensitive
import com.worxbend.obsctl.protocol.obs.{HandshakeCodec, Hello, Identified, IdentifyFixture, ObsAuthentication}
import com.worxbend.obsctl.protocol.tunnel.{AgentMessage, ObsStatus, RelayMessage, TunnelProtocol}
import com.worxbend.obsctl.relay.RelayConfigFixture.{load, AgentText, LoopbackYaml, Password}
import com.worxbend.obsctl.relay.domain.{AgentPresence, AgentStatus, SessionCapacity, SessionOpener}
import com.worxbend.obsctl.relay.{RecordingOpener, RelayDesign}
import java.util.concurrent.atomic.AtomicInteger
import scala.annotation.tailrec
import scala.util.Using
import scala.util.control.NonFatal
import wvlet.uni.design.Design
import wvlet.uni.test.*

/** Message size, session caps and a slow reader, on loopback sockets (SPEC 4.2 rules 2 and 7). */
class LimitsTest extends UniTest:
  private val Client = TunnelProtocol.Routes.Client

  private val MessageLimit   = 8192
  private val WriteTimeoutMs = 500
  private val WriteMarginMs  = 2000
  private val ChunkBytes     = 65536
  private val FloodChunks    = 256
  // This host's loopback window took 27 frames. One more is the frame inside the blocked send.
  private val BoundChunks        = 28
  private val BoundBytes         = BoundChunks.toLong * ChunkBytes
  private val ReceiveBufferBytes = 4096

  private val obsUp = ObsStatus(
    reachable           = true,
    obsStudioVersion    = Some("31.0.2"),
    obsWebSocketVersion = Some("5.5.4"),
    rpcVersion          = Some(1),
  )

  final private case class Relay(
    plainPort: Int,
    tlsPort:   Int,
    presence:  AgentPresence,
    opener:    RecordingOpener,
    capacity:  SessionCapacity,
  )

  private def yaml(maxSessions: Int, maxPending: Int, maxMessageBytes: Int, writeTimeoutMs: Int, pingMs: Int): String =
    LoopbackYaml
      .replace("max_sessions: 16", s"max_sessions: $maxSessions")
      .replace("max_pending_handshakes: 32", s"max_pending_handshakes: $maxPending")
      .replace("max_message_bytes: 4194304", s"max_message_bytes: $maxMessageBytes")
      .replace("write_timeout_ms: 5000", s"write_timeout_ms: $writeTimeoutMs")
      .replace("ping_interval_ms: 5000", s"ping_interval_ms: $pingMs")

  private def withRelay[A](config: String)(body: Relay => A): A =
    val opener = RecordingOpener()
    (RelayDesign.of(config = load(yaml = config)) + Design.newDesign.bindInstance[SessionOpener](opener)).withSession {
      session =>
        val ports = session.build[RelayListeners].ports.getOrElse(throw AssertionError("the listeners did not start"))
        body(
          Relay(
            plainPort = ports.plain.getOrElse(throw AssertionError("the plain listener did not start")),
            tlsPort   = ports.tls,
            presence  = session.build[AgentPresence],
            opener    = opener,
            capacity  = session.build[SessionCapacity],
          )
        )
    }

  private def withAgent[A](relay: Relay)(body: ScriptedAgent => A): A =
    val agent = ScriptedAgent.connect(port = relay.tlsPort, certificate = AgentText)
    try
      agent.send(message =
        AgentMessage.AgentHello(protocolVersion = TunnelProtocol.Version, agentVersion = "0.1.0", obs = obsUp)
      )
      agent.nextMessage() shouldMatch { case _: RelayMessage.Welcome => }
      val deadline = System.nanoTime() + 5_000_000_000L
      while relay.presence.status != AgentStatus.Online(obs = obsUp) && System.nanoTime() < deadline do Thread.sleep(10)
      relay.presence.status shouldBe AgentStatus.Online(obs = obsUp)
      body(agent)
    finally agent.close()

  private def respond(hello: Hello): String =
    ObsAuthentication.respond(
      password   = Sensitive(Password),
      parameters = hello.authentication.getOrElse(throw AssertionError("the relay's Hello asks for no password")),
    )

  private def readHello(client: RawClient): Hello =
    HandshakeCodec.decodeHello(text = client.nextText()).fold(error => throw AssertionError(error.toString), identity)

  private def open(relay: Relay): RawClient =
    RawUpgrade.open(port = relay.plainPort, path = Client, headers = Seq.empty)

  private def openSlow(relay: Relay): RawClient =
    RawUpgrade.open(
      port               = relay.plainPort,
      path               = Client,
      headers            = Seq.empty,
      receiveBufferBytes = ReceiveBufferBytes,
    )

  /** Identify, then Identified, so later frames are no longer held. */
  private def identify(relay: Relay, client: RawClient): RecordingOpener.Opened =
    identify(relay = relay, client = client, hello = readHello(client = client))

  private def identify(relay: Relay, client: RawClient, hello: Hello): RecordingOpener.Opened =
    client.sendText(IdentifyFixture.all.head.frame(authentication = respond(hello = hello)))
    val opened = relay.opener.nextOpened()
    opened.session.ready(negotiatedRpcVersion = 1)
    HandshakeCodec.decodeIdentified(text = client.nextText()) shouldBe Right(Identified(negotiatedRpcVersion = 1))
    opened

  @tailrec
  private def awaitStatus(port: Int, expected: Int, attemptsLeft: Int): Int =
    val status = RawUpgrade.status(port = port, path = Client, headers = Seq.empty)
    if status == expected || attemptsLeft == 0 then status
    else
      Thread.sleep(10)
      awaitStatus(port = port, expected = expected, attemptsLeft = attemptsLeft - 1)

  /** Stable only while `sender` is still inside the blocked send. A finished flood is not a stall. */
  @tailrec
  private def awaitStalled(
    completed:     AtomicInteger,
    sender:        Thread,
    deadlineNanos: Long,
    last:          Int,
    sinceNanos:    Long,
  ): Int =
    if System.nanoTime() >= deadlineNanos then
      throw AssertionError(s"the send never stalled; ${completed.get()} chunks were accepted")
    else
      Thread.sleep(20)
      val now = completed.get()
      if !sender.isAlive || now != last then
        awaitStalled(completed, sender, deadlineNanos, now, System.nanoTime())
      else if now > 0 && System.nanoTime() - sinceNanos >= 200_000_000L then now
      else awaitStalled(completed, sender, deadlineNanos, last, sinceNanos)

  test("an oversized message ends only that session, with 1009") {
    val config =
      yaml(maxSessions = 16, maxPending = 32, maxMessageBytes = MessageLimit, writeTimeoutMs = 5000, pingMs = 5000)
    withRelay(config = config) { relay =>
      withAgent(relay = relay) { _ =>
        val other = open(relay = relay)
        Using.resource(open(relay = relay)) { oversized =>
          oversized.sendText("y" * (MessageLimit + 1))
          oversized.awaitClose() shouldBe Closed(code = 1009, reason = "message too big")
        }
        val opened = identify(relay = relay, client = other)
        opened.upstream.isClosed shouldBe false
        other.close()
      }
    }
  }

  test("a reader that stops reading ends only that session within the write timeout, and memory stays bounded") {
    val config =
      yaml(
        maxSessions     = 16,
        maxPending      = 32,
        maxMessageBytes = MessageLimit,
        writeTimeoutMs  = WriteTimeoutMs,
        pingMs          = 60000,
      )
    withRelay(config = config) { relay =>
      withAgent(relay = relay) { _ =>
        val slow    = openSlow(relay = relay)
        val healthy = open(relay = relay)
        try
          val slowSession    = identify(relay = relay, client = slow)
          val healthySession = identify(relay = relay, client = healthy)
          val completed      = AtomicInteger(0)
          val chunk          = "x" * ChunkBytes
          val sender         = Thread.ofVirtual().start { () =>
            def flood(sent: Int): Unit =
              if sent < FloodChunks then
                try
                  slowSession.session.deliver(frame = chunk)
                  completed.set(sent + 1)
                  flood(sent = sent + 1)
                catch case NonFatal(_) => ()
            flood(sent = 0)
          }
          val accepted = awaitStalled(
            completed     = completed,
            sender        = sender,
            deadlineNanos = System.nanoTime() + 3_000_000_000L,
            last          = -1,
            sinceNanos    = System.nanoTime(),
          )
          val acceptedBytes = accepted.toLong * ChunkBytes
          assert(
            acceptedBytes <= BoundBytes,
            s"accepted $acceptedBytes bytes of ${FloodChunks.toLong * ChunkBytes} before the send stalled",
          )
          val marker = """{"op":5,"d":{"eventType":"StillHere"}}"""
          healthySession.session.deliver(frame = marker)
          healthy.nextText() shouldBe marker
          // Reading now would drain the window and let the blocked send finish before the watchdog runs.
          val stalledAt = System.nanoTime()
          Thread.sleep(WriteTimeoutMs.toLong)
          slow.awaitEnd(timeoutMillis = WriteMarginMs)
          val elapsedMs = (System.nanoTime() - stalledAt) / 1_000_000L
          assert(elapsedMs <= WriteTimeoutMs + WriteMarginMs, s"the slow session was still open after ${elapsedMs}ms")
          slowSession.upstream.awaitClosed() shouldBe true
          healthySession.session.deliver(frame = marker)
          healthy.nextText() shouldBe marker
          healthySession.upstream.isClosed shouldBe false
          assert(sender.join(java.time.Duration.ofSeconds(5)), "the stalled send did not finish")
        finally
          slow.close()
          healthy.close()
      }
    }
  }

  test("a permit the upgrade never adopts is freed after the write timeout") {
    // status() can block for its 5s socket timeout, so the deadline has to outlast that 503 check.
    val holdMs = 8_000
    val config =
      yaml(
        maxSessions     = 1,
        maxPending      = 8,
        maxMessageBytes = MessageLimit,
        writeTimeoutMs  = holdMs,
        pingMs          = 60000,
      )
    withRelay(config = config) { relay =>
      withAgent(relay = relay) { _ =>
        relay.capacity.tryReserve().isRight shouldBe true
        RawUpgrade.status(port = relay.plainPort, path = Client, headers = Seq.empty) shouldBe 503
        Thread.sleep((holdMs + 200).toLong)
        RawUpgrade.status(port = relay.plainPort, path = Client, headers = Seq.empty) shouldBe 101
      }
    }
  }

  test("an upgrade beyond max_sessions gets 503 until that socket closes") {
    val config =
      yaml(maxSessions = 1, maxPending = 8, maxMessageBytes = MessageLimit, writeTimeoutMs = 5000, pingMs = 5000)
    withRelay(config = config) { relay =>
      withAgent(relay = relay) { agent =>
        val held = open(relay = relay)
        try
          held.status shouldBe 101
          RawUpgrade.status(port = relay.plainPort, path = Client, headers = Seq.empty) shouldBe 503
          agent.send(message = AgentMessage.Heartbeat)
          agent.nextMessage() shouldMatch { case RelayMessage.HeartbeatAck => }
        finally held.close()
        awaitStatus(port = relay.plainPort, expected = 101, attemptsLeft = 100) shouldBe 101
      }
    }
  }

  test("an upgrade beyond max_pending_handshakes gets 503 until the client is identified") {
    val config =
      yaml(maxSessions = 4, maxPending = 1, maxMessageBytes = MessageLimit, writeTimeoutMs = 5000, pingMs = 5000)
    withRelay(config = config) { relay =>
      withAgent(relay = relay) { _ =>
        val pending = open(relay = relay)
        try
          val hello = readHello(client = pending)
          RawUpgrade.status(port = relay.plainPort, path = Client, headers = Seq.empty) shouldBe 503
          val opened = identify(relay = relay, client = pending, hello = hello)
          RawUpgrade.status(port = relay.plainPort, path = Client, headers = Seq.empty) shouldBe 101
          opened.upstream.isClosed shouldBe false
        finally pending.close()
      }
    }
  }

  test("queuing more outbound frames than max_message_bytes ends that session with 1013") {
    val config =
      yaml(maxSessions = 4, maxPending = 4, maxMessageBytes = MessageLimit, writeTimeoutMs = 5000, pingMs = 60000)
    withRelay(config = config) { relay =>
      withAgent(relay = relay) { _ =>
        val client = open(relay = relay)
        val other  = open(relay = relay)
        try
          client.sendText(IdentifyFixture.all.head.frame(authentication = respond(hello = readHello(client = client))))
          val opened = relay.opener.nextOpened()
          val frame  = "z" * 1000
          (1 to 20).foreach(_ => opened.session.deliver(frame = frame))
          client.awaitClose() shouldBe Closed(code = 1013, reason = "buffer limit")
          opened.upstream.awaitClosed() shouldBe true
          val kept = identify(relay = relay, client = other)
          kept.upstream.isClosed shouldBe false
        finally
          client.close()
          other.close()
      }
    }
  }
