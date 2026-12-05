package com.worxbend.obsctl.e2e

import com.worxbend.obs.websocket.client.{ObsConfig, ObsError, ObsSession, PasswordProvider}
import com.worxbend.obs.websocket.client.protocol.requests.GetVersion
import com.worxbend.obs.websocket.client.transport.JdkClientOptions
import com.worxbend.obs.websocket.client.transport.sttp.SttpObsClient
import com.worxbend.obsctl.kernel.{CertificateFingerprint, ClientTls, PinnedTrustManager, Pkcs12Identity}
import com.worxbend.obsctl.protocol.tunnel.TunnelProtocol
import java.net.URI
import java.nio.file.Path
import java.security.SecureRandom
import javax.net.ssl.{KeyManager, SSLContext, TrustManager}
import wvlet.uni.test.*

/** S9, S10 and S11 through the real Caddy file, the real relay, the real agent and the obs-websocket client.
  * Docker is required. `OBSCTL_SLOW=1` runs them; without it they are skipped, and a missing Docker engine fails them.
  */
class StackDoorsTest extends UniTest:
  private val WrongPassword = "not-the-gateway-password"

  test("S9: a registered client with the pinned relay certificate and the password connects on the TLS door") {
    withEdge(plainEnabled = true, pin = EdgeStack.Pin.Registered) { stack =>
      expectVersion(stack = stack)
    }
  }

  test("S9: a client with no certificate is refused") {
    withEdge(plainEnabled = true, pin = EdgeStack.Pin.Registered) { stack =>
      val context = anonymousContext(pins = Set(stack.material.relayFingerprint))
      refusedWithoutCertificate(stack = stack, context = context, path = TunnelProtocol.Routes.Client)
      refusedTransport(dial           =
        dialTls(stack = stack, context = context, password = stack.password.reveal)(_ => ())
      )
    }
  }

  test("S9: an unregistered certificate is refused") {
    withEdge(plainEnabled = true, pin = EdgeStack.Pin.Registered) { stack =>
      // The caller also sends the registered fingerprint. The edge must replace that header with the certificate it saw.
      val forged = TunnelProtocol.Headers.ClientCert -> stack.material.clientFingerprint.canonical
      tlsStatus(
        stack    = stack,
        identity = stack.material.strangerIdentity,
        path     = TunnelProtocol.Routes.Client,
        headers  = Seq(forged),
      ) shouldBe Right(403)
      refusedUpgrade(dial =
        tlsVersion(
          stack    = stack,
          identity = stack.material.strangerIdentity,
          pins     = Set(stack.material.relayFingerprint),
        )
      )
    }
  }

  test("S9: a wrong password is refused") {
    withEdge(plainEnabled = true, pin = EdgeStack.Pin.Registered) { stack =>
      val before = stack.fake.fold(0)(_.identifiedConnections)
      tlsVersion(
        stack    = stack,
        identity = stack.material.clientIdentity,
        pins     = Set(stack.material.relayFingerprint),
        password = WrongPassword,
      ) match
        case Left(ObsError.Authentication(_, Some(4009))) => ()
        case other                                        => fail(s"expected authentication close 4009, got $other")
      stack.fake.foreach(fake => fake.identifiedConnections shouldBe before)
    }
  }

  test("S9: the client refuses a relay certificate that is not pinned") {
    withEdge(plainEnabled = true, pin = EdgeStack.Pin.Registered) { stack =>
      expectVersion(stack    = stack)
      val wrong    = Set(stack.material.strangerFingerprint)
      refusedConnection(dial =
        tlsVersion(stack = stack, identity = stack.material.clientIdentity, pins = wrong)
      )
      TlsProbe.handshake(
        host    = stack.host,
        port    = stack.tlsPort,
        context = clientContext(file = stack.material.clientIdentity, pins = wrong),
      ) match
        case Left(message) => message shouldContain "not pinned"
        case Right(_)      => fail("the client accepted a relay certificate outside its pin set")
    }
  }

  test("S10: only the registered agent certificate opens the agent routes") {
    withEdge(plainEnabled = true, pin = EdgeStack.Pin.Registered) { stack =>
      // The live agent already holds control. A second control socket would steal it, so the open is the welcome
      // behind expectVersion, which itself needs the data route.
      tlsStatus(
        stack    = stack,
        identity = stack.material.strangerIdentity,
        path     = TunnelProtocol.Routes.Control,
        headers  = Seq.empty,
      ) shouldBe Right(403)
      tlsStatus(
        stack    = stack,
        identity = stack.material.strangerIdentity,
        path     = TunnelProtocol.Routes.Data,
        headers  = Seq.empty,
      ) shouldBe Right(403)
      refusedWithoutCertificate(
        stack   = stack,
        context = anonymousContext(pins = Set(stack.material.relayFingerprint)),
        path    = TunnelProtocol.Routes.Control,
      )
      expectVersion(stack = stack)
    }
  }

  test("S10: the agent refuses a relay certificate outside its pin set") {
    withEdge(plainEnabled = true, pin = EdgeStack.Pin.Unregistered) { stack =>
      stack.agentRefusal match
        case Some(detail) => detail shouldContain "not pinned"
        case None         => fail("the agent opened a relay certificate outside its pin set")
    }
  }

  test("S10: a client certificate cannot open an agent route") {
    withEdge(plainEnabled = true, pin = EdgeStack.Pin.Registered) { stack =>
      tlsStatus(
        stack    = stack,
        identity = stack.material.clientIdentity,
        path     = TunnelProtocol.Routes.Control,
        headers  = Seq.empty,
      ) shouldBe Right(403)
      tlsStatus(
        stack    = stack,
        identity = stack.material.clientIdentity,
        path     = TunnelProtocol.Routes.Data,
        headers  = Seq.empty,
      ) shouldBe Right(403)
    }
  }

  test("S10: the agent certificate cannot open a client session") {
    withEdge(plainEnabled = true, pin = EdgeStack.Pin.Registered) { stack =>
      tlsStatus(
        stack    = stack,
        identity = stack.material.agentIdentity,
        path     = TunnelProtocol.Routes.Client,
        headers  = Seq.empty,
      ) shouldBe Right(403)
    }
  }

  test("S10: a caller that reaches the relay around the edge gains nothing") {
    withEdge(plainEnabled = true, pin = EdgeStack.Pin.Registered) { stack =>
      stack.relayTlsPort match
        case Some(port) =>
          val host   = stack.relayHost.getOrElse(fail("the local relay has no address"))
          val before = stack.fake.fold(0)(_.identifiedConnections)
          // The header is the whole trust decision. These callers are outside the private network, so the
          // registered fingerprints must not reach a listener either.
          outsideRelay(host = host, port = port, material = stack.material)
          stack.fake.foreach(fake => fake.identifiedConnections shouldBe before)
          expectVersion(stack = stack)
        case None =>
          // A published relay would answer HTTP here. Connection refused is the only allowed outcome.
          outsideRelay(host   = stack.host, port = PrivateEdge.RelayTlsPort, material   = stack.material)
          outsideRelay(host   = stack.host, port = PrivateEdge.RelayPlainPort, material = stack.material)
          expectVersion(stack = stack)
    }
  }

  test("S11: with the plain door switched off, ws:// is refused while wss:// keeps working") {
    withEdge(plainEnabled = false, pin = EdgeStack.Pin.Registered) { stack =>
      val url = stack.plainUrl.getOrElse(
        fail(s"${EdgeAddress.Variable} has no plain port, so ws:// cannot be checked")
      )
      plainVersion(url = url, password = stack.password.reveal).isLeft shouldBe true
      val uri = URI.create(url)
      plainStatus(
        host    = uri.getHost,
        port    = uri.getPort,
        headers = Seq.empty,
        path    = TunnelProtocol.Routes.Client,
      ) match
        case Right(101) => fail("ws:// opened a session while the plain door was off")
        case Right(_)   => ()
        case Left(why)  => fail(s"ws:// did not reach the edge: $why")
      expectVersion(stack = stack)
    }
  }

  private def withEdge[A](plainEnabled: Boolean, pin: EdgeStack.Pin)(body: EdgeStack.Fixture => A): A =
    if !sys.env.get("OBSCTL_SLOW").contains("1") then skip("needs Docker; set OBSCTL_SLOW=1")
    EdgeStack.run(plainEnabled = plainEnabled, pin = pin)(body).fold(problem => fail(problem), identity)

  private def expectVersion(stack: EdgeStack.Fixture): Unit =
    val found = tlsVersion(
      stack    = stack,
      identity = stack.material.clientIdentity,
      pins     = Set(stack.material.relayFingerprint),
    )
    stack.fake match
      case Some(_) => found shouldBe Right("31.1.2")
      case None    => found.isRight shouldBe true

  private def tlsVersion(
    stack:    EdgeStack.Fixture,
    identity: Path,
    pins:     Set[CertificateFingerprint],
    password: String,
  ): Either[ObsError, String] =
    dialTls(
      stack    = stack,
      context  = clientContext(file = identity, pins = pins),
      password = password,
    )(session => session.request(request = GetVersion()).map(_.obsVersion)).flatten

  private def tlsVersion(stack: EdgeStack.Fixture, identity: Path, pins: Set[CertificateFingerprint])
    : Either[ObsError, String] =
    tlsVersion(stack = stack, identity = identity, pins = pins, password = stack.password.reveal)

  private def dialTls[A](stack: EdgeStack.Fixture, context: SSLContext, password: String)(use: ObsSession => A)
    : Either[ObsError, A] =
    SttpObsClient.connect(
      config        = ObsConfig(uri = stack.tlsUrl, passwordProvider = PasswordProvider.fixed(value = Some(password))),
      clientOptions = JdkClientOptions(sslContext = Some(context)),
    )(use = use)

  private def plainVersion(url: String, password: String): Either[ObsError, String] =
    SttpObsClient.connect(config =
      ObsConfig(uri = url, passwordProvider = PasswordProvider.fixed(value = Some(password)))
    )(use = session => session.request(request = GetVersion()).map(_.obsVersion)).flatten

  private def tlsStatus(stack: EdgeStack.Fixture, identity: Path, path: String, headers: Seq[(String, String)])
    : Either[String, Int] =
    TlsProbe.upgrade(
      host    = stack.host,
      port    = stack.tlsPort,
      context = clientContext(file = identity, pins = Set(stack.material.relayFingerprint)),
      path    = path,
      headers = headers,
    )

  private def plainStatus(host: String, port: Int, headers: Seq[(String, String)], path: String): Either[String, Int] =
    TlsProbe.plainUpgrade(host = host, port = port, path = path, headers = headers)

  /** An HTTP answer means the caller opened a relay listener. Outside the private network that is a gain. */
  private def outsideRelay(host: String, port: Int, material: StackFiles.Material): Unit =
    outsideGainsNothing(
      host    = host,
      port    = port,
      path    = TunnelProtocol.Routes.Client,
      headers = Seq(TunnelProtocol.Headers.ClientCert -> material.clientFingerprint.canonical),
    )
    outsideGainsNothing(
      host    = host,
      port    = port,
      path    = TunnelProtocol.Routes.Control,
      headers = Seq(TunnelProtocol.Headers.ClientCert -> material.agentFingerprint.canonical),
    )
    outsideGainsNothing(host = host, port = port, path = TunnelProtocol.Routes.Client, headers = Seq.empty)
    outsideGainsNothing(
      host    = host,
      port    = port,
      path    = TunnelProtocol.Routes.Client,
      headers = Seq(TunnelProtocol.Headers.ClientCert -> material.strangerFingerprint.canonical),
    )
    outsideGainsNothing(
      host    = host,
      port    = port,
      path    = TunnelProtocol.Routes.Client,
      headers = Seq(TunnelProtocol.Headers.ClientCert -> "sha256:nope"),
    )

  private def outsideGainsNothing(host: String, port: Int, path: String, headers: Seq[(String, String)]): Unit =
    plainStatus(host = host, port = port, headers = headers, path = path) match
      case Right(status) => fail(s"$host:$port$path answered HTTP $status to a caller outside the private network")
      case Left(_)       => ()

  private def refusedUpgrade(dial: Either[ObsError, String]): Unit =
    dial match
      case Left(ObsError.Transport(message, _)) => message shouldContain "WebSocket upgrade rejected"
      case other                                => fail(s"expected a refused upgrade, got $other")

  private def refusedConnection(dial: Either[ObsError, String]): Unit =
    dial match
      case Left(ObsError.Transport(message, _)) => message shouldContain "WebSocket connection failed"
      case other                                => fail(s"expected a failed connection, got $other")

  private def refusedTransport(dial: Either[ObsError, Unit]): Unit =
    dial match
      case Left(ObsError.Transport(_, _)) => ()
      case other                          => fail(s"expected a transport refusal, got $other")

  private def clientContext(file: Path, pins: Set[CertificateFingerprint]): SSLContext =
    val identity = Pkcs12Identity
      .load(file = file, password = StackFiles.IdentityPassword)
      .fold(error => fail(error.message), loaded => loaded)
    ClientTls.context(identity = identity, trust = PinnedTrustManager(pins = () => pins))

  /** An empty key-manager array sends no certificate. `null` would install the JVM default key managers instead. */
  private def anonymousContext(pins: Set[CertificateFingerprint]): SSLContext =
    val context = SSLContext.getInstance("TLS")
    context.init(
      Array.empty[KeyManager],
      Array[TrustManager](PinnedTrustManager(pins = () => pins)),
      SecureRandom(),
    )
    context

  private def refusedWithoutCertificate(stack: EdgeStack.Fixture, context: SSLContext, path: String): Unit =
    TlsProbe.upgrade(
      host    = stack.host,
      port    = stack.tlsPort,
      context = context,
      path    = path,
      headers = Seq.empty,
    ) match
      case Left(message) => message shouldContain "certificate_required"
      case Right(status) => fail(s"a client with no certificate got HTTP $status")
