package com.worxbend.obsctl.testkit

import com.worxbend.obsctl.protocol.obs.{AuthenticationParameters, Challenge, Hello, PasswordVerifier, Salt}
import java.security.SecureRandom
import java.util.concurrent.{ConcurrentHashMap, ConcurrentLinkedQueue}
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters.*
import wvlet.uni.http.{Http, HttpServer}

/** A stand-in for OBS Studio's obs-websocket 5.x server, on loopback, for the tests of agent, relay and e2e. It runs
  * the OBS handshake (with or without a password), answers requests and batches, sends events the test emits, closes
  * connections with any code, and keeps every frame it received.
  *
  * Restarting OBS is `stop()`, then `FakeObsServer.start(settings = fake.settings.copy(port = fake.port))`.
  */
final class FakeObsServer private (val settings: FakeObsSettings, random: SecureRandom) extends AutoCloseable:
  private val salt        = Salt.random(random = random)
  private val verifier    = settings.password.map(password => PasswordVerifier(password = password, salt = salt))
  private val connections = ConcurrentHashMap[Int, FakeObsConnection]()
  private val frames      = ConcurrentLinkedQueue[ReceivedFrame]()
  private val lastId      = AtomicInteger(0)

  private val owner = new FakeObsConnection.Server:
    def received(frame: ReceivedFrame): Unit = frames.add(frame): Unit

    def closed(connection: FakeObsConnection): Unit = connections.remove(connection.id): Unit

    def replyTo(requestType: Option[String]): FakeObsReply =
      FakeObsReply.to(requestType = requestType, settings = settings)

  private val server: HttpServer = Http.server
    .withName("fake-obs")
    .withHost(FakeObsServer.Host)
    .withPort(settings.port)
    .withShutdownTimeoutMillis(0)
    .withWebSocketMaxFrameSize(FakeObsServer.MaxMessageBytes)
    .withWebSocketRoute("/")(_ => connect())
    .start()

  def port: Int = server.localPort

  /** The address an OBS client dials. */
  def url: String = s"ws://${FakeObsServer.Host}:${port}"

  /** Every frame received so far, Identify included, in arrival order. */
  def received: Vector[ReceivedFrame] = frames.asScala.toVector

  def openConnections: Int = connections.size

  def identifiedConnections: Int = connections.values.asScala.count(_.isIdentified)

  /** Sends an event to each identified connection subscribed to a bit of `eventIntent`, as OBS does; returns how many
    * connections it went to. `eventData` is JSON object text.
    */
  def emit(eventType: String, eventIntent: Long, eventData: String): Int =
    val event = FakeObsWire.event(
      eventType   = eventType,
      eventIntent = eventIntent,
      eventData   = FakeObsWire
        .parseObject(text = eventData)
        .fold(_ => throw IllegalArgumentException("eventData must be a JSON object"), identity),
    )
    connections.values.asScala.count(_.deliver(eventIntent = eventIntent, event = event))

  /** Closes every open connection with `code`, as OBS would on its own errors; the server keeps listening. */
  def closeConnections(code: Int, reason: String): Unit =
    connections.values.asScala.foreach(_.close(code = code, reason = reason))

  /** OBS quitting: each connection is closed with 1001, then the port is released. */
  def stop(): Unit =
    closeConnections(code = FakeObsServer.GoingAway, reason = "Server stopping.")
    server.stop()

  /** OBS crashing: the port is released and every connection drops without a close frame. */
  def kill(): Unit = server.stop()

  override def close(): Unit = stop()

  private def connect(): FakeObsConnection =
    val connection = FakeObsConnection(
      id       = lastId.incrementAndGet(),
      hello    = hello(),
      verifier = verifier,
      server   = owner,
    )
    connections.put(connection.id, connection): Unit
    connection

  /** A new challenge for every connection; the salt stays for the server's lifetime, as OBS keeps it. */
  private def hello(): Hello =
    Hello(
      obsStudioVersion    = settings.obsStudioVersion,
      obsWebSocketVersion = settings.obsWebSocketVersion,
      rpcVersion          = 1,
      authentication      = verifier.map(_ =>
        AuthenticationParameters(challenge = Challenge.random(random = random), salt = salt)
      ),
    )

object FakeObsServer:
  private val Host      = "127.0.0.1"
  private val GoingAway = 1001

  /** Above any limit the relay may set, so the fake is never the narrowest link. */
  private val MaxMessageBytes = 16 * 1024 * 1024

  def start(settings: FakeObsSettings): FakeObsServer = new FakeObsServer(settings = settings, random = SecureRandom())
