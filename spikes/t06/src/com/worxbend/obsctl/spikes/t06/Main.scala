package com.worxbend.obsctl.spikes.t06

import java.net.InetAddress
import java.nio.file.{Files, Path}
import java.util.Comparator
import scala.collection.mutable.ListBuffer
import scala.jdk.StreamConverters.*
import scala.util.Using

/** Spike T0.6: answers (a) to (c) and exercises the Caddyfile of (d) against a
  * live Caddy edge; exits non-zero when a check fails.
  */
object Main:
  def main(args: Array[String]): Unit =
    val workDirectory = Files.createTempDirectory("obsctl-t06-")
    val outcomes =
      try runAgainstEdge(workDirectory)
      finally deleteRecursively(workDirectory)
    val checks = outcomes.filter(_.verdict != Verdict.Observed)
    val failed = checks.count(_.verdict == Verdict.Fail)
    println(s"\n${checks.size - failed} of ${checks.size} checks passed")
    if failed > 0 then sys.exit(1)

  private def runAgainstEdge(workDirectory: Path): Seq[Outcome] =
    val pki =
      SpikePki.create(Files.createDirectory(workDirectory.resolve("pki")))
    val plainSide = RelayStandIn.start(name = "plain-side")
    val tlsSide = RelayStandIn.start(name = "TLS-side")
    try
      val edge = CaddyEdge.start(
        workDirectory,
        initial = pki.relayA,
        plainUpstream = plainSide.port,
        tlsUpstream = tlsSide.port
      )
      try
        SpikeChecks(
          pki = pki,
          edge = edge,
          plainSide = plainSide,
          tlsSide = tlsSide
        ).runAll()
      finally edge.stop()
    finally
      plainSide.stop()
      tlsSide.stop()

  private def deleteRecursively(directory: Path): Unit =
    Using
      .resource(Files.walk(directory))(
        _.sorted(Comparator.reverseOrder()).toScala(List)
      )
      .foreach(Files.delete)

enum Verdict:
  case Pass, Fail, Observed

final case class Outcome(
    question: String,
    claim: String,
    verdict: Verdict,
    evidence: String
):
  override def toString: String =
    s"${verdict.toString.toUpperCase} ($question) $claim\n       $evidence"

/** The checks in the order they must run: (c) and (d) on the first certificate,
  * then the rotation of (a) with the WebSockets of (b) open across the reload.
  */
final class SpikeChecks(
    pki: SpikePki,
    edge: CaddyEdge,
    plainSide: RelayStandIn,
    tlsSide: RelayStandIn
):
  private val relayA = Fingerprint.of(pki.relayA.load())
  private val relayB = Fingerprint.of(pki.relayB.load())
  private val client = Fingerprint.of(pki.client.load())
  private val trust = PinnedServerTrust(pins = Set(relayA, relayB))
  private val plainDoor = Door.plain(port = edge.plainPort)
  private val tlsDoor = Door.tls(
    port = edge.tlsPort,
    keyManagers = pki.clientKeyManagers,
    trust = trust
  )
  // Any loopback address other than 127.0.0.1, so the address header cannot be right by coincidence.
  private val caller = InetAddress.getByName("127.0.0.2")
  private val forgedHeaders = Seq(
    "X-Obsctl-Client-Addr" -> "203.0.113.7",
    "x-obsctl-client-addr" -> "203.0.113.8",
    "X-Obsctl-Client-Cert" -> s"$relayA",
    "x-obsctl-client-cert" -> "sha256:forged",
    "X-Forwarded-For" -> "198.51.100.9",
    "x-forwarded-for" -> "198.51.100.10"
  )
  private val outcomes = ListBuffer.empty[Outcome]

  def runAll(): Seq[Outcome] =
    println(
      s"Caddy ${CaddyEdge.Image}: plain door ${edge.plainPort} -> plain-side stand-in ${plainSide.port}"
    )
    println(
      s"                           TLS door   ${edge.tlsPort} -> TLS-side stand-in ${tlsSide.port}"
    )
    println(
      s"relay A $relayA\nrelay B $relayB\nclient  $client\ncaller source address ${caller.getHostAddress}"
    )
    println(
      s"caller-sent headers on every upgrade: ${forgedHeaders.map((n, v) => s"$n: $v").mkString("; ")}\n"
    )
    checkEdgeHeaders(
      question = "c",
      door = plainDoor,
      expected =
        s"X-Obsctl-Client-Addr=[${caller.getHostAddress}] X-Obsctl-Client-Cert=[] X-Forwarded-For=[]"
    )
    checkEdgeHeaders(
      question = "d",
      door = tlsDoor,
      expected =
        s"X-Obsctl-Client-Addr=[${caller.getHostAddress}] X-Obsctl-Client-Cert=[$client] X-Forwarded-For=[]"
    )
    checkRefusalWithoutCertificate()
    Seq(plainDoor, tlsDoor).foreach(checkHealthNotForwarded)
    checkRotation()
    outcomes.toList

  private def checkEdgeHeaders(
      question: String,
      door: Door,
      expected: String
  ): Unit =
    val opened =
      RawWebSocket.open(door = door, source = caller, headers = forgedHeaders)
    val report = opened.map { (socket, statusLine) =>
      try s"$statusLine; first message: ${socket.await(waitMillis = 5000)}"
      finally socket.close()
    }
    record(
      question = question,
      claim =
        s"the ${door.name} forwards the upgrade; the relay sees only the edge's headers",
      passed = report.exists(r =>
        r.contains(" 101 ") && r.endsWith(s"Message($expected)")
      ),
      evidence = s"expected $expected\n       ${show(report)}"
    )

  private def checkRefusalWithoutCertificate(): Unit =
    val anonymous =
      Door.tls(port = edge.tlsPort, keyManagers = Array.empty, trust = trust)
    val answer = EdgeClient.get(door = anonymous, source = caller, target = "/")
    record(
      question = "d",
      claim = "the TLS door refuses a caller without a client certificate",
      passed = answer.left.exists(_.contains("certificate_required")),
      evidence = show(answer)
    )

  private def checkHealthNotForwarded(door: Door): Unit =
    Seq("/healthz", "/HEALTHZ", "/%68ealthz", "/healthz?probe=1").foreach {
      target =>
        val answer =
          EdgeClient.get(door = door, source = caller, target = target)
        record(
          question = "d",
          claim = s"the ${door.name} answers GET $target itself with 404",
          passed = answer.exists(a =>
            a.statusLine.contains(" 404 ") && !a.body.contains("relay")
          ),
          evidence = show(answer)
        )
    }
    val contrast =
      EdgeClient.get(door = door, source = caller, target = "/other")
    record(
      question = "d",
      claim = s"(contrast) the ${door.name} forwards GET /other to the relay",
      passed = contrast.exists(_.body.contains("answered /other")),
      evidence = show(contrast)
    )
    observe(
      question = "d",
      claim =
        s"the ${door.name} on GET /healthz/ (not the relay's exact route)",
      evidence =
        show(EdgeClient.get(door = door, source = caller, target = "/healthz/"))
    )

  private def checkRotation(): Unit =
    val before =
      EdgeClient.presentedCertificate(door = tlsDoor, source = caller)
    record(
      question = "a",
      claim = "the TLS door presents relay A at the start",
      passed = before == Right(relayA),
      evidence = show(before)
    )
    val open = Seq(plainDoor -> plainSide, tlsDoor -> tlsSide).map(
      (door, side) => (door, side, openQuietly(door))
    )
    edge.replaceRelayCertificate(pki.relayB)
    val unreloaded =
      EdgeClient.presentedCertificate(door = tlsDoor, source = caller)
    observe(
      question = "a",
      claim =
        "files replaced with relay B, no reload yet: a new handshake gets",
      evidence = show(unreloaded)
    )
    println(s"       reload: ${edge.reload()}")
    val reloaded = System.nanoTime()
    val after = EdgeClient.presentedCertificate(door = tlsDoor, source = caller)
    record(
      question = "a",
      claim = "after the reload a new handshake gets relay B",
      passed = after == Right(relayB),
      evidence = show(after)
    )
    open.foreach((door, side, socket) =>
      observeAcrossReload(
        door = door,
        side = side,
        socket = socket,
        reloaded = reloaded
      )
    )
    Seq(plainDoor, tlsDoor).foreach { door =>
      val reopened =
        RawWebSocket.open(door = door, source = caller, headers = Seq.empty)
      reopened.foreach((socket, _) => socket.close())
      record(
        question = "b",
        claim = s"a new WebSocket on the ${door.name} opens after the reload",
        passed = reopened.isRight,
        evidence = show(reopened.map(_._2))
      )
    }

  private def openQuietly(door: Door): Either[String, RawWebSocket] =
    RawWebSocket.open(door = door, source = caller, headers = Seq.empty).map {
      (socket, _) =>
        val _ = socket.await(waitMillis = 5000) // the stand-in's report
        socket
    }

  private def observeAcrossReload(
      door: Door,
      side: RelayStandIn,
      socket: Either[String, RawWebSocket],
      reloaded: Long
  ): Unit =
    socket match
      case Left(failure) =>
        record(
          question = "b",
          claim = s"a WebSocket opened on the ${door.name} before the reload",
          passed = false,
          evidence = failure
        )
      case Right(ws) =>
        try
          val first = ws.await(waitMillis = 5000)
          val readAtMillis = (System.nanoTime() - reloaded) / 1_000_000
          val probe = first match
            case PeerObservation.Silence(_) =>
              ws.sendText("still there?")
              s"; then sent 'still there?' and read: ${ws.await(waitMillis = 3000)}"
            case _ => ""
          observe(
            question = "b",
            claim =
              s"client on the ${door.name}, open across the reload, reads",
            evidence =
              s"$first$probe (read done $readAtMillis ms after the reload was logged)"
          )
          observe(
            question = "b",
            claim = s"relay ${side.name} stand-in sees that WebSocket end with",
            evidence = side
              .nextEnding(timeoutMillis = 3000)
              .getOrElse("nothing within 3000 ms")
          )
        finally ws.close()

  private def show[A](result: Either[String, A]): String =
    result.fold(failure => s"failed: $failure", answer => s"answered: $answer")

  private def record(
      question: String,
      claim: String,
      passed: Boolean,
      evidence: String
  ): Unit =
    add(
      Outcome(
        question,
        claim,
        if passed then Verdict.Pass else Verdict.Fail,
        evidence
      )
    )

  private def observe(question: String, claim: String, evidence: String): Unit =
    add(Outcome(question, claim, Verdict.Observed, evidence))

  private def add(outcome: Outcome): Unit =
    println(outcome)
    outcomes += outcome
