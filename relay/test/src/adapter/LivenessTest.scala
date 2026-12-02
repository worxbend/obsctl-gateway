package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.kernel.Sensitive
import com.worxbend.obsctl.protocol.obs.{HandshakeCodec, ObsAuthentication}
import com.worxbend.obsctl.protocol.tunnel.{AgentMessage, ObsStatus, RelayMessage, TunnelProtocol}
import com.worxbend.obsctl.relay.RelayConfigFixture.{load, AgentText, LoopbackYaml, Password}
import com.worxbend.obsctl.relay.domain.SessionOpener
import com.worxbend.obsctl.relay.{RecordingOpener, RelayDesign}
import java.util.concurrent.{CompletableFuture, LinkedBlockingQueue, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean
import scala.util.control.NonFatal
import wvlet.uni.design.Design
import wvlet.uni.http.{Http, Request, WebSocketContext, WebSocketHandler}
import wvlet.uni.test.*

/** Identify timeout, control-channel heartbeat and Uni ping, on loopback sockets (SPEC 4.2 rules 4 and 9, 4.3 rule 7). */
class LivenessTest extends UniTest:
  private val IntervalMillis = 200
  private val FourIntervals  = 4L * IntervalMillis

  private val obsUp = ObsStatus(
    reachable           = true,
    obsStudioVersion    = Some("31.0.2"),
    obsWebSocketVersion = Some("5.5.4"),
    rpcVersion          = Some(1),
  )

  private def limits(identifyMs: Int, sessionOpenMs: Int, pingMs: Int): String =
    LoopbackYaml
      .replace("identify_timeout_ms: 5000", s"identify_timeout_ms: $identifyMs")
      .replace("session_open_timeout_ms: 2000", s"session_open_timeout_ms: $sessionOpenMs")
      .replace("ping_interval_ms: 5000", s"ping_interval_ms: $pingMs")

  private def millisSince(startNanos: Long): Long = (System.nanoTime() - startNanos) / 1_000_000L

  final private case class Relay(plainPort: Int, tlsPort: Int)

  private def withRelay[A](yaml: String)(body: Relay => A): A =
    RelayDesign.of(config = load(yaml = yaml)).withSession { session =>
      val ports = session.build[RelayListeners].ports.getOrElse(throw AssertionError("the listeners did not start"))
      body(
        Relay(
          plainPort = ports.plain.getOrElse(throw AssertionError("the plain listener did not start")),
          tlsPort   = ports.tls,
        )
      )
    }

  /** A greeted agent. `body` starts after `Welcome`, which is when the relay's heartbeat clock starts. */
  private def withAgent[A](yaml: String)(body: (Relay, ScriptedAgent) => A): A =
    withRelay(yaml = yaml) { relay =>
      val agent = ScriptedAgent.connect(port = relay.tlsPort, certificate = AgentText)
      try
        agent.send(message =
          AgentMessage.AgentHello(protocolVersion = TunnelProtocol.Version, agentVersion = "0.1.0", obs = obsUp)
        )
        agent.nextMessage() shouldMatch { case _: RelayMessage.Welcome => }
        body(relay, agent)
      finally agent.close()
    }

  /** Keeps the relay's heartbeat clock from firing while a test watches some other timeout. */
  final private class HeartbeatPump(agent: ScriptedAgent) extends AutoCloseable:
    private val running = AtomicBoolean(true)
    private val thread  = Thread.ofVirtual().start { () =>
      try
        while running.get() do
          agent.send(message = AgentMessage.Heartbeat)
          Thread.sleep(IntervalMillis.toLong)
      catch case NonFatal(_) => ()
    }

    def close(): Unit =
      running.set(false)
      val _ = thread.join(1000)

  private def nextOpen(agent: ScriptedAgent): RelayMessage.OpenSession =
    agent.nextMessage() match
      case open: RelayMessage.OpenSession => open
      case RelayMessage.HeartbeatAck      => nextOpen(agent = agent)
      case other                          => throw AssertionError(s"expected OpenSession, got $other")

  test("a client that never identifies is closed with 1008 and a later frame does not open a session") {
    val opener = RecordingOpener()
    val yaml   = limits(identifyMs = IntervalMillis, sessionOpenMs = 2000, pingMs = 5000)
    (RelayDesign.of(config = load(yaml = yaml)) + Design.newDesign.bindInstance[SessionOpener](opener)).withSession {
      session =>
        val ports = session.build[RelayListeners].ports.getOrElse(throw AssertionError("the listeners did not start"))
        val plain = ports.plain.getOrElse(throw AssertionError("the plain listener did not start"))
        val agent = ScriptedAgent.connect(port = ports.tls, certificate = AgentText)
        try
          agent.send(message =
            AgentMessage.AgentHello(protocolVersion = TunnelProtocol.Version, agentVersion = "0.1.0", obs = obsUp)
          )
          agent.nextMessage() shouldMatch { case _: RelayMessage.Welcome => }
          val client = RawUpgrade.open(port = plain, path = TunnelProtocol.Routes.Client, headers = Seq.empty)
          try
            val hello = HandshakeCodec
              .decodeHello(text = client.nextText())
              .fold(error => throw AssertionError(error.toString), identity)
            val response = ObsAuthentication.respond(
              password   = Sensitive(Password),
              parameters = hello.authentication.getOrElse(throw AssertionError("Hello asks for no password")),
            )
            Thread.sleep(IntervalMillis.toLong * 3)
            scala.util.Try(
              client.sendText(s"""{"op":1,"d":{"rpcVersion":1,"authentication":"$response","eventSubscriptions":33}}""")
            ): Unit
            client.awaitClose() shouldBe Closed(code = 1008, reason = "no Identify in time")
            opener.hasOpened shouldBe false
          finally client.close()
        finally agent.close()
    }
  }

  test("an agent that stops sending Heartbeat closes client sessions with 1012 within four intervals") {
    withAgent(yaml = limits(identifyMs = 5000, sessionOpenMs = 2000, pingMs = IntervalMillis)) { (relay, agent) =>
      val started = System.nanoTime()
      val client  = IdleClient.connect(port = relay.plainPort)
      try
        val _       = client.nextText()
        val closed  = client.awaitClose(timeoutMillis = 1000)
        val elapsed = millisSince(startNanos = started)
        closed shouldBe Closed(code = 1012, reason = "the agent's control channel closed")
        if elapsed >= FourIntervals then fail(s"client closed after $elapsed ms; limit is $FourIntervals ms")
        if elapsed < IntervalMillis * 2L then fail(s"client closed after $elapsed ms, before two intervals")
        agent.awaitClose().code shouldBe 1001
      finally client.close()
    }
  }

  test("an agent that keeps sending Heartbeat is not dropped") {
    withAgent(yaml = limits(identifyMs = 5000, sessionOpenMs = 2000, pingMs = IntervalMillis)) { (relay, agent) =>
      val client = IdleClient.connect(port = relay.plainPort)
      try
        val _ = client.nextText()
        (1 to 5) foreach { _ =>
          agent.send(message = AgentMessage.Heartbeat)
          agent.nextMessage() shouldBe RelayMessage.HeartbeatAck
          Thread.sleep(IntervalMillis.toLong)
        }
        client.isClosed shouldBe false
      finally client.close()
    }
  }

  test("a silent client is closed by ping with 1011 within four intervals") {
    withAgent(yaml = limits(identifyMs = 5000, sessionOpenMs = 5000, pingMs = IntervalMillis)) { (relay, agent) =>
      val pump = HeartbeatPump(agent = agent)
      try
        val started = System.nanoTime()
        val client  = RawUpgrade.open(port = relay.plainPort, path = TunnelProtocol.Routes.Client, headers = Seq.empty)
        try
          val closed  = client.awaitClose()
          val elapsed = millisSince(startNanos = started)
          closed shouldBe Closed(code = 1011, reason = "ping timeout")
          if elapsed >= FourIntervals then fail(s"silent client closed after $elapsed ms; limit is $FourIntervals ms")
        finally client.close()
      finally pump.close()
    }
  }

  test("a silent data channel is closed by ping with 1011 within four intervals") {
    withAgent(yaml = limits(identifyMs = 5000, sessionOpenMs = 5000, pingMs = IntervalMillis)) { (relay, agent) =>
      val pump = HeartbeatPump(agent = agent)
      try
        val client = RawUpgrade.open(port = relay.plainPort, path = TunnelProtocol.Routes.Client, headers = Seq.empty)
        try
          val hello = HandshakeCodec
            .decodeHello(text = client.nextText())
            .fold(error => throw AssertionError(error.toString), identity)
          val response = ObsAuthentication.respond(
            password   = Sensitive(Password),
            parameters = hello.authentication.getOrElse(throw AssertionError("Hello asks for no password")),
          )
          client.sendText(s"""{"op":1,"d":{"rpcVersion":1,"authentication":"$response"}}""")
          val open = nextOpen(agent = agent)
          val data = RawUpgrade.open(
            port    = relay.tlsPort,
            path    = TunnelProtocol.Routes.Data,
            headers = Seq(
              TunnelProtocol.Headers.ClientCert -> AgentText,
              TunnelProtocol.Headers.Session    -> open.sessionId.text,
            ),
          )
          try
            data.status shouldBe 101
            val started = System.nanoTime()
            val closed  = data.awaitClose()
            val elapsed = millisSince(startNanos = started)
            closed shouldBe Closed(code = 1011, reason = "ping timeout")
            if elapsed >= FourIntervals then
              fail(s"silent data channel closed after $elapsed ms; limit is $FourIntervals ms")
          finally data.close()
        finally client.close()
      finally pump.close()
    }
  }

/** An OBS client on Uni, so it answers WebSocket pings by itself. The test sends nothing after Hello. */
final private class IdleClient private (
  socket: WebSocketContext,
  texts:  LinkedBlockingQueue[String],
  closed: CompletableFuture[Closed],
):
  def nextText(): String =
    Option(texts.poll(2000, TimeUnit.MILLISECONDS)).getOrElse(throw AssertionError("no text frame came"))

  def isClosed: Boolean = closed.isDone

  def awaitClose(timeoutMillis: Long): Closed = closed.get(timeoutMillis, TimeUnit.MILLISECONDS)

  def close(): Unit = socket.close()

private object IdleClient:
  def connect(port: Int): IdleClient =
    val texts   = LinkedBlockingQueue[String]()
    val closed  = CompletableFuture[Closed]()
    val handler = new WebSocketHandler:
      override def onTextMessage(ctx: WebSocketContext, message: String): Unit = texts.put(message)

      override def onClose(ctx: WebSocketContext, statusCode: Int, reason: String): Unit =
        val _ = closed.complete(Closed(code = statusCode, reason = reason))
    val socket = Http.webSocketClient.connect(Request.get(s"ws://127.0.0.1:$port/"), handler).await
    IdleClient(socket = socket, texts = texts, closed = closed)
