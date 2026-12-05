package com.worxbend.obsctl.e2e

import com.worxbend.obs.websocket.client.{ObsConfig, ObsSession, PasswordProvider}
import com.worxbend.obs.websocket.client.protocol.requests.GetVersion
import com.worxbend.obs.websocket.client.transport.JdkClientOptions
import com.worxbend.obs.websocket.client.transport.sttp.SttpObsClient
import com.worxbend.obsctl.agent.adapter.{TrustFile, TrustSnapshot}
import com.worxbend.obsctl.kernel.{CertificateFingerprint, ClientTls, PinnedTrustManager, Pkcs12Identity}
import java.nio.file.{Files, Path}
import java.util.concurrent.{CompletableFuture, TimeUnit}
import javax.net.ssl.SSLContext
import scala.annotation.tailrec
import wvlet.uni.test.*

/** SPEC 4.6 against `deploy/compose.yaml`. Skipped unless `OBSCTL_SLOW=1` and `obsctl-relay:local` exist,
  * so the ordinary CI job can stay green before the image is built.
  */
class ComposeRotationTest extends UniTest:
  private val ObsVersion          = "31.1.2"
  private val CloseWaitMillis     = 180000
  private val ReconnectWaitMillis = 20000L
  private val PinWaitMillis       = 10000L
  private val PollMillis          = 200L
  private val EdgeUnchanged       = "edge certificate was not changed"

  test("rotation stops before the edge when trust_ack is missing") {
    withStack { stack =>
      val certificate = Files.readAllBytes(stack.certificateDirectory.resolve("relay.crt"))
      val key         = Files.readAllBytes(stack.certificateDirectory.resolve("relay.key"))
      val before      = reloadMarks(stack = stack)
      val rotated     = rotate(stack = stack)
      if rotated.exitCode == 0 then fail("rotation replaced the edge without trust_ack")
      rotated.stderr shouldContain EdgeUnchanged
      rotated.stdout.trim shouldBe ""
      Files.readAllBytes(stack.certificateDirectory.resolve("relay.crt")) shouldBe certificate
      Files.readAllBytes(stack.certificateDirectory.resolve("relay.key")) shouldBe key
      reloadMarks(stack = stack) shouldBe before
      noSecrets(rotated = rotated)
    }
  }

  test("rotation against the Compose stack stores the pin, closes with 1001, and the agent reconnects") {
    withStack { stack =>
      val address = EdgeAddress(host = stack.host, tlsPort = stack.tlsPort, plainPort = Some(stack.plainPort))
      EdgeStack.withAttached(address = address) { attached =>
        proveRotation(stack = stack, attached = attached)
      }.fold(problem => fail(problem), identity)
    }
  }

  private def proveRotation(stack: ComposeGateway.Stack, attached: EdgeStack.Attached): Unit =
    val context = probeContext(file = attached.material.clientIdentity)
    val watch   = EdgeSocket.open(
      host    = stack.host,
      port    = stack.tlsPort,
      context = context,
    ).fold(problem => fail(problem), identity)
    val closed = CompletableFuture.supplyAsync(() => watch.awaitClose(timeoutMillis = CloseWaitMillis))
    try
      val rotated     = rotate(stack = stack)
      val fingerprint = fingerprintOf(rotated = rotated)
      noSecrets(rotated = rotated)
      val code = closed.get(CloseWaitMillis.toLong, TimeUnit.MILLISECONDS).fold(problem => fail(problem), identity)
      code shouldBe 1001
      awaitPin(directory = attached.agentDirectory, fingerprint = fingerprint)
      awaitVersion(
        host        = stack.host,
        port        = stack.tlsPort,
        file        = attached.material.clientIdentity,
        fingerprint = fingerprint,
      )
      presented(host = stack.host, port = stack.tlsPort, file = attached.material.clientIdentity) shouldBe
        Right(fingerprint)
    finally watch.close()

  private def withStack(body: ComposeGateway.Stack => Unit): Unit =
    if !sys.env.get("OBSCTL_SLOW").contains("1") then skip("needs Docker; set OBSCTL_SLOW=1")
    if !ComposeGateway.imagePresent() then skip(s"needs the local image ${ComposeGateway.Image}")
    val material = StackFiles.load().fold(problem => fail(problem), identity)
    val stack    = ComposeGateway.start(material = material).fold(problem => fail(problem), identity)
    try body(stack)
    finally ComposeGateway.stop(stack = stack)

  private def rotate(stack: ComposeGateway.Stack): ComposeGateway.CommandResult =
    ComposeGateway.rotate(stack = stack).fold(problem => fail(problem), identity)

  private def fingerprintOf(rotated: ComposeGateway.CommandResult): CertificateFingerprint =
    if rotated.exitCode != 0 then fail(s"rotation exited ${rotated.exitCode}: ${excerpt(rotated = rotated)}")
    CertificateFingerprint
      .parse(text = rotated.stdout.trim)
      .fold(error => fail(error.message), identity)

  private def reloadMarks(stack: ComposeGateway.Stack): Int =
    ComposeGateway.reloadCount(stack = stack).fold(problem => fail(problem), identity)

  private def noSecrets(rotated: ComposeGateway.CommandResult): Unit =
    val text = rotated.stdout + rotated.stderr
    if text.contains("PRIVATE KEY") then fail("rotation output contained a private key")
    if text.contains(StackFiles.GatewayPassword) then fail("rotation output contained the gateway password")

  @tailrec
  private def awaitPin(directory: Path, fingerprint: CertificateFingerprint, deadlineMillis: Long): Unit =
    TrustFile.load(file = TrustFile.location(directory)) match
      case Right(TrustSnapshot.Present(pins, _)) if pins.contains(fingerprint) => ()
      case _ if System.currentTimeMillis() > deadlineMillis => fail("the agent did not store the new pin")
      case _                                                =>
        Thread.sleep(PollMillis)
        awaitPin(directory = directory, fingerprint = fingerprint, deadlineMillis = deadlineMillis)

  private def awaitPin(directory: Path, fingerprint: CertificateFingerprint): Unit =
    awaitPin(
      directory      = directory,
      fingerprint    = fingerprint,
      deadlineMillis = System.currentTimeMillis() + PinWaitMillis,
    )

  @tailrec
  private def awaitVersion(
    host:           String,
    port:           Int,
    file:           Path,
    fingerprint:    CertificateFingerprint,
    deadlineMillis: Long,
  ): Unit =
    version(host = host, port = port, file = file, fingerprint = fingerprint) match
      case Right(ObsVersion) if System.currentTimeMillis() <= deadlineMillis => ()
      case Right(ObsVersion)                                                 => fail("the agent did not reconnect")
      case _ if System.currentTimeMillis() > deadlineMillis                  => fail("the agent did not reconnect")
      case _                                                                 =>
        Thread.sleep(PollMillis)
        awaitVersion(
          host           = host,
          port           = port,
          file           = file,
          fingerprint    = fingerprint,
          deadlineMillis = deadlineMillis,
        )

  private def awaitVersion(host: String, port: Int, file: Path, fingerprint: CertificateFingerprint): Unit =
    awaitVersion(
      host           = host,
      port           = port,
      file           = file,
      fingerprint    = fingerprint,
      deadlineMillis = System.currentTimeMillis() + ReconnectWaitMillis,
    )

  private def version(
    host:        String,
    port:        Int,
    file:        Path,
    fingerprint: CertificateFingerprint,
  ): Either[String, String] =
    val context = clientContext(file = file, pins = Set(fingerprint))
    SttpObsClient.connect(
      config = ObsConfig(
        uri              = s"wss://$host:$port",
        passwordProvider = PasswordProvider.fixed(value = Some(StackFiles.GatewayPassword)),
      ),
      clientOptions = JdkClientOptions(sslContext = Some(context)),
    )(use =
      (session: ObsSession) => session.request(request = GetVersion()).map(_.obsVersion)
    ).flatten.left.map(_.toString)

  private def presented(host: String, port: Int, file: Path): Either[String, CertificateFingerprint] =
    ProbeContext.fresh(file = file, password = StackFiles.IdentityPassword).flatMap { context =>
      TlsProbe.presented(host = host, port = port, context = context)
    }

  private def probeContext(file: Path): SSLContext =
    ProbeContext.fresh(file = file, password = StackFiles.IdentityPassword).fold(problem => fail(problem), identity)

  private def clientContext(file: Path, pins: Set[CertificateFingerprint]): SSLContext =
    val loaded = Pkcs12Identity
      .load(file = file, password = StackFiles.IdentityPassword)
      .fold(error => fail(error.message), certificate => certificate)
    ClientTls.context(identity = loaded, trust = PinnedTrustManager(pins = () => pins))

  private def excerpt(rotated: ComposeGateway.CommandResult): String =
    redact(text = (rotated.stderr + rotated.stdout).take(500))

  private def redact(text: String): String =
    text.replace(StackFiles.GatewayPassword, "[redacted]")
