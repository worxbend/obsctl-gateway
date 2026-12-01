package com.worxbend.obsctl.kernel

import java.io.{InputStream, OutputStream}
import java.net.{InetSocketAddress, Socket}
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import javax.net.ssl.{
  SSLContext,
  SSLEngine,
  SSLEngineResult,
  SSLException,
  SSLHandshakeException,
  SSLServerSocket,
  SSLSocket,
  TrustManager,
  X509ExtendedTrustManager,
}
import wvlet.uni.test.*

class ClientTlsTest extends UniTest:
  private val password      = Sensitive("spike")
  private val wrongPassword = "incorrect-identity-password"
  private val host          = "127.0.0.1"

  test("a pinned certificate completes the handshake and the client presents its identity") {
    val relay   = fingerprint(name = "relay.crt")
    val agent   = fingerprint(name = "agent.crt")
    val context = clientContext(pins = () => Set(relay))
    val server  = HandshakeServer(identity = load(name = "relay.p12"), needClientAuth = true)
    try
      val _ = requireOpened(exchange(context = context, port = server.port))
      server.clientFingerprint shouldBe Some(agent)
    finally server.close()
  }

  test("a server certificate that is not pinned is refused") {
    val relay  = fingerprint(name = "relay.crt")
    val server = HandshakeServer(identity = load(name = "stranger.p12"), needClientAuth = false)
    try
      val refused = exchange(context = clientContext(pins = () => Set(relay)), port = server.port)
      refused.isLeft shouldBe true
      refused.left.foreach(message => message shouldContain "not pinned")
    finally server.close()
  }

  test("a pin added to the supplier after the first handshake is honoured on the next connection") {
    val relay  = fingerprint(name = "relay.crt")
    val held   = AtomicReference(Set.empty[CertificateFingerprint])
    val server = HandshakeServer(identity = load(name = "relay.p12"), needClientAuth = false)
    try
      val context = clientContext(pins = () => held.get())
      exchange(context = context, port = server.port).isLeft shouldBe true
      val _ = held.set(Set(relay))
      val _ = requireOpened(exchange(context = context, port = server.port))
    finally server.close()
  }

  test("a removed pin is refused on the next connection when the server resumes sessions") {
    val relay   = fingerprint(name = "relay.crt")
    val held    = AtomicReference(Set(relay))
    val reads   = AtomicInteger(0)
    val context = clientContext(pins =
      () =>
        val _ = reads.incrementAndGet()
        held.get()
    )
    val server = HandshakeServer(identity = load(name = "relay.p12"), needClientAuth = false)
    try
      // The same server issues a ticket. A normal JDK client resumes it and does not ask the trust manager again.
      val controlReads      = AtomicInteger(0)
      val control           = resumableContext(reads = controlReads)
      val resumedFirst      = requireOpened(exchange(context = control, port = server.port))
      val readsAfterControl = controlReads.get()
      val resumedAgain      = requireOpened(exchange(context = control, port = server.port))
      resumedAgain.createdAtMillis shouldBe resumedFirst.createdAtMillis
      controlReads.get() shouldBe readsAfterControl

      val refused = refuseAfterLateTicket(context = context, port = server.port, held = held, reads = reads) { () =>
        openConnected(context = context, port = server.port)
      }
      refused.echo.isLeft shouldBe true
      (refused.supplierReadsAfter > refused.supplierReadsBefore) shouldBe true
      refused.echo.left.foreach { message =>
        message shouldContain "not pinned"
        message shouldNotContain wrongPassword
        message shouldNotContain "PRIVATE KEY"
      }
    finally server.close()
  }

  test("a removed pin is refused when the next socket is created with no arguments") {
    val relay   = fingerprint(name = "relay.crt")
    val held    = AtomicReference(Set(relay))
    val reads   = AtomicInteger(0)
    val context = clientContext(pins =
      () =>
        val _ = reads.incrementAndGet()
        held.get()
    )
    val server = HandshakeServer(identity = load(name = "relay.p12"), needClientAuth = false)
    try
      val refused = refuseAfterLateTicket(context = context, port = server.port, held = held, reads = reads) { () =>
        val socket = openBare(context = context)
        prepare(socket)
        socket.connect(InetSocketAddress(host, server.port), ConnectTimeoutMillis)
        socket
      }
      refused.echo.isLeft shouldBe true
      (refused.supplierReadsAfter > refused.supplierReadsBefore) shouldBe true
      refused.echo.left.foreach(message => message shouldContain "not pinned")
    finally server.close()
  }

  test("a removed pin is refused when the next handshake uses an SSLEngine") {
    val relay   = fingerprint(name = "relay.crt")
    val held    = AtomicReference(Set(relay))
    val reads   = AtomicInteger(0)
    val context = clientContext(pins =
      () =>
        val _ = reads.incrementAndGet()
        held.get()
    )
    val server = HandshakeServer(identity = load(name = "relay.p12"), needClientAuth = false)
    try
      val first = openConnected(context = context, port = server.port)
      try
        first.startHandshake()
        val readsBefore = reads.get()
        val engine      = context.createSSLEngine(host, server.port)
        held.set(Set.empty)
        val echoed = echoByte(first)
        echoed shouldBe 7
        val echo = engineEcho(engine = engine, port = server.port)
        echo.isLeft shouldBe true
        (reads.get() > readsBefore) shouldBe true
        echo.left.foreach { message =>
          message shouldContain "not pinned"
          message shouldNotContain wrongPassword
          message shouldNotContain "PRIVATE KEY"
        }
      finally first.close()
    finally server.close()
  }

  test("a wrong identity password is a typed error") {
    val file  = TestCertificates.file(name = "agent.p12")
    val error = Pkcs12Identity.load(file = file, password = Sensitive(wrongPassword))
    error shouldBe Left(IdentityError.WrongPassword(file = file))
    error.left.foreach(failure => failure.message shouldNotContain wrongPassword)
  }

  test("an identity cannot be printed") {
    val identity = load(name = "agent.p12")
    identity.toString shouldBe "Pkcs12Identity(<redacted>)"
    s"identity=$identity" shouldBe "identity=Pkcs12Identity(<redacted>)"
  }

  private def clientContext(pins: () => Set[CertificateFingerprint]): SSLContext =
    ClientTls.context(identity = load(name = "agent.p12"), trust = PinnedTrustManager(pins = pins))

  private def resumableContext(reads: AtomicInteger): SSLContext =
    val context = SSLContext.getInstance("TLS")
    context.init(
      load(name = "agent.p12").keyManagers,
      Array[TrustManager](CountingServerTrust(reads = reads)),
      SecureRandom(),
    )
    context

  private def fingerprint(name: String): CertificateFingerprint =
    PemCertificate.read(file = TestCertificates.file(name)) match
      case Right(certificate) => certificate.fingerprint
      case Left(error)        => throw IllegalStateException(error.message)

  private def load(name: String): Pkcs12Identity =
    Pkcs12Identity.load(file = TestCertificates.file(name), password = password) match
      case Right(identity) => identity
      case Left(error)     => throw IllegalStateException(error.message)

  final private case class Opened(createdAtMillis: Long)

  private def exchange(context: SSLContext, port: Int): Either[String, Opened] =
    val socket = context.getSocketFactory.createSocket(host, port) match
      case tls: SSLSocket => tls
      case other          => throw IllegalStateException(s"expected an SSLSocket, got ${other.getClass.getName}")
    try
      socket.setSoTimeout(5_000)
      socket.setEnabledProtocols(Array("TLSv1.3"))
      socket.startHandshake()
      socket.getOutputStream.write(7)
      socket.getOutputStream.flush()
      val echoed = socket.getInputStream.read()
      if echoed == 7 then Right(Opened(createdAtMillis = socket.getSession.getCreationTime))
      else Left(s"the server echoed $echoed")
    catch case error: SSLException => Left(failureText(error))
    finally socket.close()

  private def requireOpened(result: Either[String, Opened]): Opened =
    result match
      case Right(opened) => opened
      case Left(error)   => throw IllegalStateException(error)

  private val ConnectTimeoutMillis = 5_000

  final private case class LateRefusal(
    echo:                Either[String, Opened],
    supplierReadsBefore: Int,
    supplierReadsAfter:  Int,
  )

  /** Second socket exists before the first socket is read, so a ticket that arrives on that read is cached only
    * after createSocket has returned. A check that runs only inside createSocket cannot see it.
    */
  private def refuseAfterLateTicket(
    context: SSLContext,
    port:    Int,
    held:    AtomicReference[Set[CertificateFingerprint]],
    reads:   AtomicInteger,
  )(openSecond: () => SSLSocket): LateRefusal =
    val first = openConnected(context = context, port = port)
    try
      first.startHandshake()
      val readsBefore = reads.get()
      val second      = openSecond()
      try
        held.set(Set.empty)
        val echoed = echoByte(first)
        echoed shouldBe 7
        LateRefusal(
          echo                = handshakeEcho(second),
          supplierReadsBefore = readsBefore,
          supplierReadsAfter  = reads.get(),
        )
      finally second.close()
    finally first.close()

  private def openConnected(context: SSLContext, port: Int): SSLSocket =
    val socket = sslSocket(context.getSocketFactory.createSocket(host, port))
    prepare(socket)
    socket

  private def openBare(context: SSLContext): SSLSocket =
    sslSocket(context.getSocketFactory.createSocket())

  private def prepare(socket: SSLSocket): Unit =
    socket.setSoTimeout(ConnectTimeoutMillis)
    socket.setEnabledProtocols(Array("TLSv1.3"))

  private def sslSocket(socket: Socket): SSLSocket =
    socket match
      case tls: SSLSocket => tls
      case other          => throw IllegalStateException(s"expected an SSLSocket, got ${other.getClass.getName}")

  private def echoByte(socket: SSLSocket): Int =
    socket.getOutputStream.write(7)
    socket.getOutputStream.flush()
    socket.getInputStream.read()

  /** Plain TCP plus `SSLEngine`, the path JDK `HttpClient` uses. The handshake starts only after `engineEcho`. */
  private def engineEcho(engine: SSLEngine, port: Int): Either[String, Opened] =
    val socket = Socket()
    try
      socket.connect(InetSocketAddress(host, port), ConnectTimeoutMillis)
      socket.setSoTimeout(ConnectTimeoutMillis)
      engine.setUseClientMode(true)
      engine.setEnabledProtocols(Array("TLSv1.3"))
      val input  = socket.getInputStream
      val output = socket.getOutputStream
      val netIn  = ByteBuffer.allocate(engine.getSession.getPacketBufferSize)
      val netOut = ByteBuffer.allocate(engine.getSession.getPacketBufferSize)
      val appIn  = ByteBuffer.allocate(engine.getSession.getApplicationBufferSize)
      engine.beginHandshake()
      pumpHandshake(engine, input, output, netIn, netOut, appIn, steps = 0)
      val echoed = exchangeByte(engine, input, output, netOut, byte = 7)
      if echoed == 7 then Right(Opened(createdAtMillis = engine.getSession.getCreationTime))
      else Left(s"the server echoed $echoed")
    catch case error: SSLException => Left(failureText(error))
    finally socket.close()

  private def pumpHandshake(
    engine: SSLEngine,
    input:  InputStream,
    output: OutputStream,
    netIn:  ByteBuffer,
    netOut: ByteBuffer,
    appIn:  ByteBuffer,
    steps:  Int,
  ): Unit =
    if steps > 64 then throw SSLHandshakeException("handshake did not finish")
    else
      engine.getHandshakeStatus match
        case SSLEngineResult.HandshakeStatus.FINISHED | SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING => ()
        case SSLEngineResult.HandshakeStatus.NEED_TASK                                                  =>
          runDelegatedTasks(engine)
          pumpHandshake(engine, input, output, netIn, netOut, appIn, steps + 1)
        case SSLEngineResult.HandshakeStatus.NEED_WRAP =>
          netOut.clear()
          val result = engine.wrap(ByteBuffer.allocate(0), netOut)
          netOut.flip()
          if netOut.hasRemaining then writeFully(output, netOut)
          runDelegatedTasks(engine)
          result.getStatus match
            case SSLEngineResult.Status.CLOSED          => throw SSLHandshakeException("engine closed during handshake")
            case SSLEngineResult.Status.BUFFER_OVERFLOW =>
              throw SSLHandshakeException("network buffer too small")
            case SSLEngineResult.Status.OK | SSLEngineResult.Status.BUFFER_UNDERFLOW =>
              pumpHandshake(engine, input, output, netIn, netOut, appIn, steps + 1)
        case SSLEngineResult.HandshakeStatus.NEED_UNWRAP | SSLEngineResult.HandshakeStatus.NEED_UNWRAP_AGAIN =>
          if engine.getHandshakeStatus == SSLEngineResult.HandshakeStatus.NEED_UNWRAP && netIn.position == 0 then
            if readSome(input, netIn) < 0 then throw SSLHandshakeException("peer closed during handshake")
          netIn.flip()
          val result = engine.unwrap(netIn, appIn)
          netIn.compact()
          runDelegatedTasks(engine)
          result.getStatus match
            case SSLEngineResult.Status.BUFFER_UNDERFLOW =>
              if readSome(input, netIn) < 0 then throw SSLHandshakeException("peer closed during handshake")
              pumpHandshake(engine, input, output, netIn, netOut, appIn, steps + 1)
            case SSLEngineResult.Status.BUFFER_OVERFLOW =>
              throw SSLHandshakeException("application buffer too small")
            case SSLEngineResult.Status.CLOSED => throw SSLHandshakeException("engine closed during handshake")
            case SSLEngineResult.Status.OK     =>
              pumpHandshake(engine, input, output, netIn, netOut, appIn, steps + 1)

  private def exchangeByte(
    engine: SSLEngine,
    input:  InputStream,
    output: OutputStream,
    netOut: ByteBuffer,
    byte:   Int,
  ): Int =
    val application = ByteBuffer.wrap(Array(byte.toByte))
    netOut.clear()
    val wrapped = engine.wrap(application, netOut)
    if wrapped.getStatus != SSLEngineResult.Status.OK || application.hasRemaining then
      throw SSLHandshakeException(s"application byte was not sent: ${wrapped.getStatus}")
    netOut.flip()
    writeFully(output, netOut)
    val netIn = ByteBuffer.allocate(engine.getSession.getPacketBufferSize)
    val appIn = ByteBuffer.allocate(engine.getSession.getApplicationBufferSize)
    readEcho(engine, input, netIn, appIn, tries = 0)

  private def readEcho(engine: SSLEngine, input: InputStream, netIn: ByteBuffer, appIn: ByteBuffer, tries: Int): Int =
    if tries > 8 then throw SSLHandshakeException("the server sent no application data")
    else
      if readSome(input, netIn) < 0 then throw SSLHandshakeException("peer closed before the echo")
      netIn.flip()
      val unwrapped = engine.unwrap(netIn, appIn)
      netIn.compact()
      runDelegatedTasks(engine)
      unwrapped.getStatus match
        case SSLEngineResult.Status.BUFFER_UNDERFLOW => readEcho(engine, input, netIn, appIn, tries + 1)
        case SSLEngineResult.Status.OK               =>
          if appIn.position == 0 then readEcho(engine, input, netIn, appIn, tries + 1)
          else appIn.get(0) & 0xff
        case other => throw SSLHandshakeException(s"echo failed: $other")

  private def runDelegatedTasks(engine: SSLEngine): Unit =
    Iterator.continually(engine.getDelegatedTask).takeWhile(_ != null).foreach(_.run())

  private def writeFully(output: OutputStream, buffer: ByteBuffer): Unit =
    val bytes = Array.ofDim[Byte](buffer.remaining)
    buffer.get(bytes)
    output.write(bytes)
    output.flush()

  private def readSome(input: InputStream, buffer: ByteBuffer): Int =
    val space = Array.ofDim[Byte](buffer.remaining)
    val count = input.read(space)
    if count > 0 then
      val _ = buffer.put(space, 0, count)
    count

  private def handshakeEcho(socket: SSLSocket): Either[String, Opened] =
    try
      socket.startHandshake()
      val echoed = echoByte(socket)
      if echoed == 7 then Right(Opened(createdAtMillis = socket.getSession.getCreationTime))
      else Left(s"the server echoed $echoed")
    catch case error: SSLException => Left(failureText(error))

  private def failureText(error: Throwable): String =
    Iterator
      .iterate(error)(cause => cause.getCause)
      .takeWhile(_ != null)
      .take(8)
      .map(cause => Option(cause.getMessage).getOrElse(""))
      .mkString(" ")

/** A local TLS 1.3 server. It keeps sessions and sends application data so the JDK will issue a session ticket. */
final private class HandshakeServer(identity: Pkcs12Identity, needClientAuth: Boolean):
  private val seenClient  = AtomicReference[Option[CertificateFingerprint]](None)
  private val connections = ConcurrentLinkedQueue[Thread]()
  private val listener    = listen()
  private val acceptor    = start()

  def port: Int = listener.getLocalPort

  def clientFingerprint: Option[CertificateFingerprint] = seenClient.get()

  def close(): Unit =
    listener.close()
    acceptor.join(5_000)
    connections.forEach(connection => connection.join(5_000))

  private def listen(): SSLServerSocket =
    val context = SSLContext.getInstance("TLS")
    context.init(identity.keyManagers, Array[TrustManager](AcceptAnyClient()), SecureRandom())
    val sessions = context.getServerSessionContext
    sessions.setSessionCacheSize(32)
    sessions.setSessionTimeout(300)
    val socket = context.getServerSocketFactory.createServerSocket(0) match
      case server: SSLServerSocket => server
      case other => throw IllegalStateException(s"expected an SSLServerSocket, got ${other.getClass.getName}")
    socket.setEnabledProtocols(Array("TLSv1.3"))
    socket.setNeedClientAuth(needClientAuth)
    socket

  // The listener must already be bound. accept blocks, so it runs on its own thread.
  private def start(): Thread =
    val thread = Thread(() => acceptLoop(), "obsctl-tls-test")
    thread.setDaemon(true)
    thread.start()
    thread

  // A second connection has to be served while the first socket is still open. Otherwise the ticket cannot
  // arrive after the next socket exists, and close() of the first socket blocks the only acceptor.
  private def acceptLoop(): Unit =
    while !listener.isClosed do
      try
        val socket = listener.accept() match
          case tls: SSLSocket => tls
          case other          => throw IllegalStateException(s"expected an SSLSocket, got ${other.getClass.getName}")
        val connection = Thread(
          () =>
            try
              try serve(socket)
              finally socket.close()
            catch case _: java.io.IOException => (),
          "obsctl-tls-test-conn",
        )
        connection.setDaemon(true)
        val _ = connections.add(connection)
        connection.start()
      // close() unblocks accept. The next connection must still be taken.
      catch case _: java.io.IOException => ()

  private def serve(socket: SSLSocket): Unit =
    socket.setSoTimeout(5_000)
    socket.startHandshake()
    if needClientAuth then
      val peer = socket.getSession.getPeerCertificates.head.asInstanceOf[X509Certificate]
      seenClient.set(Some(CertificateFingerprint.of(peer)))
    val received = socket.getInputStream.read()
    if received >= 0 then
      socket.getOutputStream.write(received)
      socket.getOutputStream.flush()

final private class AcceptAnyClient extends X509ExtendedTrustManager:
  override def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit                 = ()
  override def checkClientTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit = ()
  override def checkClientTrusted(
    chain:    Array[X509Certificate],
    authType: String,
    engine:   javax.net.ssl.SSLEngine,
  ): Unit =
    ()
  override def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit                 = ()
  override def checkServerTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit = ()
  override def checkServerTrusted(
    chain:    Array[X509Certificate],
    authType: String,
    engine:   javax.net.ssl.SSLEngine,
  ): Unit =
    ()
  override def getAcceptedIssuers: Array[X509Certificate] = Array.empty

final private class CountingServerTrust(reads: AtomicInteger) extends X509ExtendedTrustManager:
  private def counted(): Unit =
    val _ = reads.incrementAndGet()

  override def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit =
    counted()
  override def checkServerTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit =
    counted()
  override def checkServerTrusted(
    chain:    Array[X509Certificate],
    authType: String,
    engine:   javax.net.ssl.SSLEngine,
  ): Unit =
    counted()
  override def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit                 = ()
  override def checkClientTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit = ()
  override def checkClientTrusted(
    chain:    Array[X509Certificate],
    authType: String,
    engine:   javax.net.ssl.SSLEngine,
  ): Unit =
    ()
  override def getAcceptedIssuers: Array[X509Certificate] = Array.empty
