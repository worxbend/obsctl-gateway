package com.worxbend.obsctl.e2e

import com.worxbend.obs.websocket.client.{ObsConfig, ObsError, ObsSession, PasswordProvider}
import com.worxbend.obs.websocket.client.protocol.requests.GetVersion
import com.worxbend.obs.websocket.client.transport.JdkClientOptions
import com.worxbend.obs.websocket.client.transport.sttp.SttpObsClient
import com.worxbend.obsctl.agent.Main as AgentMain
import com.worxbend.obsctl.agent.adapter.{TrustFile, TrustSnapshot}
import com.worxbend.obsctl.kernel.{
  CertificateFingerprint,
  ClientTls,
  PinnedTrustManager,
  Pkcs12Identity,
  Sensitive,
  StopSignal,
}
import com.worxbend.obsctl.protocol.obs.HandshakeCodec
import com.worxbend.obsctl.protocol.tunnel.TunnelProtocol
import com.worxbend.obsctl.relay.Main as RelayMain
import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardCopyOption}
import java.util.logging.{Handler, Level, Logger, LogRecord}
import javax.net.ssl.SSLContext
import scala.annotation.tailrec
import scala.collection.mutable.ListBuffer
import scala.concurrent.duration.DurationInt
import scala.util.Using
import scala.util.control.NonFatal
import wvlet.uni.test.*

/** S12, S13 and the stack half of S8. Docker is required. `OBSCTL_SLOW=1` runs them; without it they are skipped,
  * and a missing Docker engine fails them.
  */
class StackRotationTest extends UniTest:
  private val ObsVersion          = "31.1.2"
  private val WrongPassword       = "not-the-gateway-password"
  private val EffectBoundNanos    = 5000000000L
  private val PollMillis          = 50L
  private val MissWindowMillis    = 5000L
  private val RequestTimeout      = 2.seconds
  private val ReconnectWaitMillis = 20000L
  private val StaysDown           = "the running configuration stays"
  private val RelayBanner         = "obsctl-relay is running"
  private val PrivateKey          = "(?s)-----BEGIN [A-Z ]*PRIVATE KEY-----".r
  private val Sentinels           = Seq(
    "the relay welcomed the agent; it is online",
    RelayBanner,
    "server running",
  )

  test("S12: adding a client fingerprint and removing the old one takes effect within 5 s without a restart") {
    runStack(secrets()) { (stack, transcript, _) =>
      val pins = Set(stack.material.relayFingerprint)
      val code = duringSession(stack = stack, file = stack.material.clientIdentity, pins = pins) { session =>
        requireOk(session)
        addClient(stack = stack, transcript = transcript)
        awaitClient(
          stack         = stack,
          file          = stack.material.clientBIdentity,
          pins          = pins,
          deadlineNanos = withinFiveSeconds(),
        )
        requireOk(session)
        removeFingerprint(
          stack       = stack,
          fingerprint = stack.material.clientFingerprint.canonical,
          transcript  = transcript,
        )
        awaitRemoved(session = session, deadlineNanos = withinFiveSeconds())
      }.fold(error => fail(s"the client session failed: $error"), identity)
      code shouldBe 4011
      refused(stack = stack, file = stack.material.clientIdentity, pins = pins)
      version(stack = stack, file = stack.material.clientBIdentity, pins = pins) shouldBe Right(ObsVersion)
      onceRunning(logs = controlOf(stack).relayLog)
    }
  }

  test("S12: an invalid configuration file is rejected and the running one stays") {
    runStack(secrets()) { (stack, _, _) =>
      val pins = Set(stack.material.relayFingerprint)
      val file = controlOf(stack).configFile
      duringSession(stack = stack, file = stack.material.clientIdentity, pins = pins) { session =>
        requireOk(session)
        corrupt(file).fold(problem => fail(problem), identity)
        awaitLog(read = controlOf(stack).relayLog, needle = StaysDown, deadlineNanos = withinFiveSeconds())
        requireOk(session)
      }.fold(error => fail(s"the client session failed: $error"), identity)
      refused(stack = stack, file = stack.material.strangerIdentity, pins = pins)
      version(stack = stack, file = stack.material.clientIdentity, pins = pins) shouldBe Right(ObsVersion)
      Files.readString(file) shouldContain "extra: 1"
      onceRunning(logs = controlOf(stack).relayLog)
    }
  }

  test("S13: after cert add --gateway, the agent holds the new pin without anyone touching the OBS host") {
    val scan = secrets()
    runStack(scan) { (stack, transcript, live) =>
      Using.resource(issue(scan)) { issued =>
        val url = obsUrl(stack)
        addGateway(stack = stack, issued = issued, transcript = transcript)
        awaitAck(stack   = stack, issued = issued, live       = live, deadlineNanos = withinFiveSeconds())
        obsStill(stack   = stack, url    = url)
      }
    }
  }

  test(
    "S13: when the edge reloads with the new certificate, open sessions end with 1001 and the agent reconnects by itself"
  ) {
    val scan = secrets()
    runStack(scan) { (stack, transcript, live) =>
      Using.resource(issue(scan)) { issued =>
        rotate(stack = stack, issued = issued, transcript = transcript, live = live)
      }
    }
  }

  test("S13: obsctl-agent trust --replace restores an agent that missed it") {
    val scan = secrets()
    runStack(scan) { (stack, transcript, live) =>
      Using.resource(issue(scan)) { issued =>
        restore(stack = stack, issued = issued, transcript = transcript, live = live)
      }
    }
  }

  test("S8: no password or key material appears in logs during the stack runs") {
    val scan = secrets()
    runStack(scan) { (stack, _, _) =>
      val pins = Set(stack.material.relayFingerprint)
      version(stack = stack, file = stack.material.clientIdentity, pins = pins) shouldBe Right(ObsVersion)
      versionPassword(stack = stack, file = stack.material.clientIdentity, pins = pins, password = WrongPassword) match
        case Left(ObsError.Authentication(_, Some(4009))) => ()
        case other                                        => fail(s"expected authentication close 4009, got $other")
      rememberTraffic(scan = scan, stack = stack)
    }
  }

  private def rotate(stack: EdgeStack.Fixture, issued: IssuedRelay, transcript: Transcript, live: LiveLog): Unit =
    val url           = obsUrl(stack)
    val oldPins       = Set(stack.material.relayFingerprint)
    val both          = oldPins + issued.fingerprint
    sees(stack       = stack, fingerprint = stack.material.relayFingerprint)
    addGateway(stack = stack, issued      = issued, transcript = transcript)
    awaitAck(stack   = stack, issued      = issued, live       = live, deadlineNanos = withinFiveSeconds())
    obsStill(stack   = stack, url         = url)
    install(stack    = stack, issued      = issued)
    sees(stack       = stack, fingerprint = stack.material.relayFingerprint)
    adminOff(stack)
    reloadCloses(stack      = stack, pins        = oldPins)
    sees(stack              = stack, fingerprint = issued.fingerprint)
    reconnects(stack        = stack, pins        = both)
    removeFingerprint(stack = stack, fingerprint = stack.material.relayFingerprint.canonical, transcript = transcript)
    reconnects(stack        = stack, pins        = Set(issued.fingerprint))

  private def restore(stack: EdgeStack.Fixture, issued: IssuedRelay, transcript: Transcript, live: LiveLog): Unit =
    val url        = obsUrl(stack)
    val oldPins    = Set(stack.material.relayFingerprint)
    val newPins    = Set(issued.fingerprint)
    sees(stack    = stack, fingerprint = stack.material.relayFingerprint)
    install(stack = stack, issued      = issued)
    sees(stack    = stack, fingerprint = stack.material.relayFingerprint)
    adminOff(stack)
    reloadCloses(stack = stack, pins                     = oldPins)
    sees(stack         = stack, fingerprint              = issued.fingerprint)
    missed(stack       = stack, fingerprint              = issued.fingerprint)
    staysDown(stack    = stack, pins                     = newPins, deadlineMillis                  = System.currentTimeMillis() + MissWindowMillis)
    sameObs(stack      = stack, url                      = url)
    val started                               = System.currentTimeMillis()
    agentTrust(config  = agentConfig(stack), fingerprint = issued.fingerprint.canonical, transcript = transcript)
    awaitReplaced(stack = stack, live = live, fingerprint = issued.fingerprint, deadlineNanos = withinFiveSeconds())
    awaitOnline(stack = stack, pins = newPins, deadlineMillis = started + ReconnectWaitMillis)

  private def runStack[A](scan: SecretScan)(body: (EdgeStack.Fixture, Transcript, LiveLog) => A): A =
    if !sys.env.get("OBSCTL_SLOW").contains("1") then skip("needs Docker; set OBSCTL_SLOW=1")
    val transcript = Transcript()
    val live       = LiveLog()
    val root       = Logger.getLogger("")
    LogCapture.attach(handler = live)
    try
      val (run, jvm) = LogCapture.during {
        EdgeStack.runLocal(plainEnabled = false) { stack =>
          scan.rememberKey(readKey(stack.material.relayKey))
          val answer = body(stack, transcript, live)
          val edge   = controlOf(stack)
          StackRun(answer = answer, logs = s"${edge.relayLog}\n${edge.edgeLog}\n${transcript.text}\n${live.text}")
        }.fold(problem => fail(problem), identity)
      }
      scan.check(logs = run.logs + "\n" + jvm.mkString("\n"))
      run.answer
    finally root.removeHandler(live)

  private def rememberTraffic(scan: SecretScan, stack: EdgeStack.Fixture): Unit =
    val fake = stack.fake.getOrElse(fail("the local stack has no OBS"))
    fake.received.map(_.text).foreach { text =>
      HandshakeCodec.decodeIdentify(text).foreach { identify =>
        identify.authentication.foreach(scan.rememberAuthentication)
        scan.rememberFrame(text)
      }
      if text.contains("\"requestType\"") then scan.rememberFrame(text)
    }

  private def secrets(): SecretScan =
    val scan = SecretScan()
    scan.rememberPassword(Sensitive(StackFiles.GatewayPassword))
    scan.rememberPassword(Sensitive(StackFiles.ObsPassword))
    scan.rememberPassword(StackFiles.IdentityPassword)
    scan

  private def issue(scan: SecretScan): IssuedRelay =
    val directory = Files.createTempDirectory("obsctl-issued")
    IssuedRelay.issue(directory = directory) match
      case Left(problem) =>
        StackFiles.deleteTree(directory = directory)
        fail(problem)
      case Right(issued) =>
        scan.rememberPassword(issued.pkcs12Password)
        scan.rememberKey(readKey(issued.key))
        issued

  private def addClient(stack: EdgeStack.Fixture, transcript: Transcript): Unit =
    relayCommand(
      transcript = transcript,
      args       = Seq(
        "cert",
        "add",
        "--client",
        "client-a",
        stack.material.clientBCertificate.toString,
        "--config",
        controlOf(stack).configFile.toString,
      ),
    )

  private def addGateway(stack: EdgeStack.Fixture, issued: IssuedRelay, transcript: Transcript): Unit =
    relayCommand(
      transcript = transcript,
      args       = Seq(
        "cert",
        "add",
        "--gateway",
        issued.certificate.toString,
        "--config",
        controlOf(stack).configFile.toString,
      ),
    )

  private def removeFingerprint(stack: EdgeStack.Fixture, fingerprint: String, transcript: Transcript): Unit =
    relayCommand(
      transcript = transcript,
      args       = Seq("cert", "remove", fingerprint, "--config", controlOf(stack).configFile.toString),
    )

  private def agentTrust(config: Path, fingerprint: String, transcript: Transcript): Unit =
    val _ = command(transcript) { (out, err) =>
      AgentMain.run(
        args        = Seq("trust", "--replace", fingerprint, "--config", config.toString),
        environment = Map(LocalStack.ObsPasswordVariable -> StackFiles.ObsPassword),
        out         = out,
        err         = err,
        stop        = StopSignal(),
      )
    }

  private def relayCommand(transcript: Transcript, args: Seq[String]): Unit =
    val _ = command(transcript) { (out, err) =>
      RelayMain.run(args = args, environment = Map.empty, out = out, err = err, stop = StopSignal())
    }

  private def command(transcript: Transcript)(invoke: (PrintStream, PrintStream) => Int): Int =
    val out     = ByteArrayOutputStream()
    val err     = ByteArrayOutputStream()
    val printed = PrintStream(out, true, UTF_8)
    val errors  = PrintStream(err, true, UTF_8)
    try
      val code = invoke(printed, errors)
      printed.flush()
      errors.flush()
      val text = out.toString(UTF_8) + err.toString(UTF_8)
      transcript.add(text)
      if code != 0 then fail(s"command exited $code: ${redact(text).take(500)}")
      code
    finally
      printed.close()
      errors.close()

  private def corrupt(file: Path): Either[String, Unit] =
    readText(file).flatMap(text => replaceText(file = file, text = text + "extra: 1\n"))

  private def readText(file: Path): Either[String, String] =
    try Right(Files.readString(file))
    catch case NonFatal(_) => Left(s"could not read ${file.getFileName}")

  private def replaceText(file: Path, text: String): Either[String, Unit] =
    val pending = file.resolveSibling(s".${file.getFileName}.next")
    try
      Files.writeString(pending, text)
      val _ = Files.move(pending, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
      Right(())
    catch
      case NonFatal(error) =>
        try Files.deleteIfExists(pending)
        catch case NonFatal(_) => ()
        Left(s"could not replace ${file.getFileName}: ${error.getClass.getSimpleName}")

  private def install(stack: EdgeStack.Fixture, issued: IssuedRelay): Unit =
    StackFiles
      .installRelay(directory = controlOf(stack).certificates, certificate = issued.certificate, key = issued.key)
      .fold(problem => fail(problem), identity)

  private def duringSession[A](
    stack: EdgeStack.Fixture,
    file:  Path,
    pins:  Set[CertificateFingerprint],
  )(use: ObsSession => A): Either[ObsError, A] =
    SttpObsClient.connect(
      config        = clientConfig(stack),
      clientOptions = JdkClientOptions(sslContext = Some(pinned(file = file, pins = pins))),
    )(use = use)

  private def version(stack: EdgeStack.Fixture, file: Path, pins: Set[CertificateFingerprint])
    : Either[ObsError, String] =
    duringSession(stack = stack, file = file, pins = pins) { session =>
      session.request(request = GetVersion()).map(_.obsVersion)
    }.flatten

  private def versionPassword(stack: EdgeStack.Fixture, file: Path, pins: Set[CertificateFingerprint], password: String)
    : Either[ObsError, String] =
    val config = clientConfig(stack).copy(passwordProvider = PasswordProvider.fixed(value = Some(password)))
    SttpObsClient.connect(
      config        = config,
      clientOptions = JdkClientOptions(sslContext = Some(pinned(file = file, pins = pins))),
    )(use = session => session.request(request = GetVersion()).map(_.obsVersion)).flatten

  private def clientConfig(stack: EdgeStack.Fixture): ObsConfig =
    ObsConfig(uri = stack.tlsUrl, passwordProvider = PasswordProvider.fixed(value = Some(stack.password.reveal)))
      .copy(requestTimeout = RequestTimeout)

  private def requireOk(session: ObsSession): Unit =
    session.request(request = GetVersion()) match
      case Right(reported) => reported.obsVersion shouldBe ObsVersion
      case Left(error)     => fail(s"GetVersion failed: $error")

  private def pinned(file: Path, pins: Set[CertificateFingerprint]): SSLContext =
    val loaded = Pkcs12Identity
      .load(file = file, password = StackFiles.IdentityPassword)
      .fold(error => fail(error.message), identity)
    ClientTls.context(identity = loaded, trust = PinnedTrustManager(pins = () => pins))

  private def refused(stack: EdgeStack.Fixture, file: Path, pins: Set[CertificateFingerprint]): Unit =
    TlsProbe.upgrade(
      host    = stack.host,
      port    = stack.tlsPort,
      context = pinned(file = file, pins = pins),
      path    = TunnelProtocol.Routes.Client,
      headers = Seq.empty,
    ) shouldBe Right(403)

  private def presented(stack: EdgeStack.Fixture): Either[String, CertificateFingerprint] =
    ProbeContext.fresh(file = stack.material.clientIdentity, password = StackFiles.IdentityPassword).flatMap {
      context =>
        TlsProbe.presented(host = stack.host, port = stack.tlsPort, context = context)
    }

  private def sees(stack: EdgeStack.Fixture, fingerprint: CertificateFingerprint): Unit =
    presented(stack).fold(problem => fail(problem), seen => seen shouldBe fingerprint)

  private def reloadCloses(stack: EdgeStack.Fixture, pins: Set[CertificateFingerprint]): Unit =
    val context = ProbeContext
      .fresh(file = stack.material.clientIdentity, password = StackFiles.IdentityPassword)
      .fold(problem => fail(problem), identity)
    val watch = EdgeSocket.open(host = stack.host, port = stack.tlsPort, context = context).fold(fail, identity)
    try
      val outcome = closeAfterReload(stack = stack, pins = pins)
      val code    = watch.awaitClose(timeoutMillis = EdgeSocket.TimeoutMillis).fold(problem => fail(problem), identity)
      code shouldBe 1001
      sessionEnded(outcome)
    finally watch.close()

  private def closeAfterReload(stack: EdgeStack.Fixture, pins: Set[CertificateFingerprint]): Either[ObsError, String] =
    duringSession(stack = stack, file = stack.material.clientIdentity, pins = pins) { session =>
      requireOk(session)
      val line = controlOf(stack).reload().fold(problem => fail(problem), identity)
      line shouldContain """"signal":"SIGUSR1""""
      session.request(request = GetVersion()).map(_.obsVersion)
    }.flatten

  /** The socket reader has the 1001 frame. The obs client can report the TCP close that follows it. */
  private def sessionEnded(outcome: Either[ObsError, String]): Unit =
    outcome match
      case Left(ObsError.Transport(_, Some(1001))) => ()
      case Left(ObsError.Transport(_, Some(1006))) => ()
      case Left(ObsError.Transport(_, None))       => ()
      case other => fail(s"the client session did not end when the edge reloaded: $other")

  private def reconnects(stack: EdgeStack.Fixture, pins: Set[CertificateFingerprint]): Unit =
    awaitOnline(stack = stack, pins = pins, deadlineMillis = System.currentTimeMillis() + ReconnectWaitMillis)

  @tailrec
  private def awaitOnline(stack: EdgeStack.Fixture, pins: Set[CertificateFingerprint], deadlineMillis: Long): Unit =
    version(stack = stack, file = stack.material.clientIdentity, pins = pins) match
      case Right(ObsVersion) if System.currentTimeMillis() <= deadlineMillis => ()
      case Right(ObsVersion)                                                 => fail("the agent did not reconnect")
      case Right(other)                                                      => fail(s"unexpected OBS version $other")
      case Left(_) if System.currentTimeMillis() > deadlineMillis            => fail("the agent did not reconnect")
      case Left(_)                                                           =>
        Thread.sleep(PollMillis)
        awaitOnline(stack = stack, pins = pins, deadlineMillis = deadlineMillis)

  @tailrec
  private def staysDown(stack: EdgeStack.Fixture, pins: Set[CertificateFingerprint], deadlineMillis: Long): Unit =
    if System.currentTimeMillis() >= deadlineMillis then ()
    else
      version(stack = stack, file = stack.material.clientIdentity, pins = pins) match
        case Right(_) => fail("the agent reached OBS before trust --replace")
        case Left(_)  =>
          Thread.sleep(PollMillis)
          staysDown(stack = stack, pins = pins, deadlineMillis = deadlineMillis)

  @tailrec
  private def awaitRemoved(session: ObsSession, deadlineNanos: Long): Int =
    session.request(request = GetVersion()) match
      case Left(ObsError.Transport(_, Some(code))) if System.nanoTime() <= deadlineNanos => code
      case Left(_) if System.nanoTime() > deadlineNanos                                  =>
        fail("the removed session did not close with 4011 within 5 s")
      case Right(_) if System.nanoTime() > deadlineNanos => fail("the removed session stayed open past 5 s")
      case _                                             =>
        Thread.sleep(PollMillis)
        awaitRemoved(session = session, deadlineNanos = deadlineNanos)

  @tailrec
  private def awaitClient(
    stack:         EdgeStack.Fixture,
    file:          Path,
    pins:          Set[CertificateFingerprint],
    deadlineNanos: Long,
  ): Unit =
    version(stack = stack, file = file, pins = pins) match
      case Right(ObsVersion) if System.nanoTime() <= deadlineNanos => ()
      case _ if System.nanoTime() > deadlineNanos => fail("the new fingerprint was not accepted within 5 s")
      case _                                      =>
        Thread.sleep(PollMillis)
        awaitClient(stack = stack, file = file, pins = pins, deadlineNanos = deadlineNanos)

  @tailrec
  private def awaitLog(read: => String, needle: String, deadlineNanos: Long): Unit =
    if read.contains(needle) then ()
    else if System.nanoTime() > deadlineNanos then fail(s"not within 5 s: $needle")
    else
      Thread.sleep(PollMillis)
      awaitLog(read = read, needle = needle, deadlineNanos = deadlineNanos)

  @tailrec
  private def awaitAck(stack: EdgeStack.Fixture, issued: IssuedRelay, live: LiveLog, deadlineNanos: Long): Unit =
    val expected = Seq(stack.material.relayFingerprint.canonical, issued.fingerprint.canonical).sorted
    val ack      = s"trust_ack pins=${expected.mkString(",")}"
    val memory   = s"the relay pin set is now ${expected.mkString(", ")}"
    val ready    = controlOf(stack).relayLog.contains(ack) && live.text.contains(memory) &&
      pinsMatch(stack, expected.toSet)
    if ready then ()
    else if System.nanoTime() > deadlineNanos then fail(s"the agent did not hold the new pin within 5 s: $ack")
    else
      Thread.sleep(PollMillis)
      awaitAck(stack = stack, issued = issued, live = live, deadlineNanos = deadlineNanos)

  @tailrec
  private def awaitReplaced(
    stack:         EdgeStack.Fixture,
    live:          LiveLog,
    fingerprint:   CertificateFingerprint,
    deadlineNanos: Long,
  ): Unit =
    val expected = s"trust.yml now pins ${fingerprint.canonical}"
    val logged   = live.text.split('\n').exists(_.trim == expected)
    if logged && pinsMatch(stack, Set(fingerprint.canonical)) then ()
    else if System.nanoTime() > deadlineNanos then fail(s"trust.yml was not picked up within 5 s: $expected")
    else
      Thread.sleep(PollMillis)
      awaitReplaced(stack = stack, live = live, fingerprint = fingerprint, deadlineNanos = deadlineNanos)

  private def missed(stack: EdgeStack.Fixture, fingerprint: CertificateFingerprint): Unit =
    TrustFile.load(file = TrustFile.location(controlOf(stack).agentDirectory)) match
      case Right(TrustSnapshot.Absent)                                          => ()
      case Right(TrustSnapshot.Present(pins, _)) if !pins.contains(fingerprint) => ()
      case Right(TrustSnapshot.Present(_, _))                                   =>
        fail("the agent stored the new pin without cert add --gateway")
      case Left(error) => fail(error.message)

  private def pinsMatch(stack: EdgeStack.Fixture, expected: Set[String]): Boolean =
    TrustFile.load(file = TrustFile.location(controlOf(stack).agentDirectory)) match
      case Right(TrustSnapshot.Present(pins, _)) => pins.map(_.canonical) == expected
      case _                                     => false

  private def obsStill(stack: EdgeStack.Fixture, url: String): Unit =
    sameObs(stack = stack, url = url)
    version(stack = stack, file = stack.material.clientIdentity, pins = Set(stack.material.relayFingerprint)) shouldBe
      Right(ObsVersion)

  private def sameObs(stack: EdgeStack.Fixture, url: String): Unit =
    stack.fake match
      case Some(fake) => fake.url shouldBe url
      case None       => fail("the local stack has no OBS")

  private def adminOff(stack: EdgeStack.Fixture): Unit =
    Files.readString(stack.material.caddyfile) shouldContain "admin off"

  private def onceRunning(logs: String): Unit =
    logs.split(RelayBanner, -1).length - 1 shouldBe 1

  private def obsUrl(stack: EdgeStack.Fixture): String =
    stack.fake match
      case Some(fake) => fake.url
      case None       => fail("the local stack has no OBS")

  private def controlOf(stack: EdgeStack.Fixture): EdgeStack.Control =
    stack.control.getOrElse(fail("the local stack has no control"))

  private def agentConfig(stack: EdgeStack.Fixture): Path =
    controlOf(stack).agentDirectory.resolve("config.yml")

  private def readKey(path: Path): String =
    try Files.readString(path)
    catch case NonFatal(_) => fail(s"could not read ${path.getFileName}")

  private def withinFiveSeconds(): Long = System.nanoTime() + EffectBoundNanos

  private def redact(text: String): String =
    text.replaceAll("(?s)-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----", "[redacted key]")

  final private class StackRun[A](val answer: A, val logs: String):
    override def toString: String = "StackRun(<redacted>)"

  final private class Transcript:
    private val lines = StringBuilder()

    def add(text: String): Unit =
      lines.append(text).append('\n'): Unit

    def text: String = lines.toString

    override def toString: String = "Transcript(<redacted>)"

  final private class LiveLog extends Handler:
    private val lines = StringBuilder()

    setLevel(Level.ALL)

    def text: String = lines.toString

    override def publish(record: LogRecord): Unit =
      lines.append(Option(record.getMessage).getOrElse("")).append('\n'): Unit

    override def flush(): Unit = ()

    override def close(): Unit = ()

    override def toString: String = "LiveLog(<redacted>)"

  final private class SecretScan:
    private val passwords       = ListBuffer.empty[String]
    private val keys            = ListBuffer.empty[String]
    private val authentications = ListBuffer.empty[String]
    private val frames          = ListBuffer.empty[String]

    def rememberPassword(secret: Sensitive[String]): Unit =
      passwords += secret.reveal: Unit

    def rememberKey(text: String): Unit =
      if text.nonEmpty then keys += text: Unit

    def rememberAuthentication(text: String): Unit =
      if text.nonEmpty then authentications += text: Unit

    def rememberFrame(text: String): Unit =
      if text.nonEmpty then frames += text: Unit

    def check(logs: String): Unit =
      Sentinels.foreach { marker =>
        if !logs.contains(marker) then fail(s"the stack logs are missing '$marker'")
      }
      passwords.foreach { password =>
        logs.contains(password) shouldBe false
      }
      authentications.foreach { authentication =>
        logs.contains(authentication) shouldBe false
      }
      frames.foreach { frame =>
        logs.contains(frame) shouldBe false
      }
      if PrivateKey.findFirstIn(logs).isDefined then fail("a private key appeared in the stack logs")
      keys.foreach { key =>
        if logs.contains(key) then fail("a private key appeared in the stack logs")
      }

    override def toString: String = "SecretScan(<redacted>)"
