package com.worxbend.obsctl.spikes.t07

import java.nio.file.{Files, Path}
import java.util.Comparator
import javax.net.ssl.SSLContext
import scala.collection.mutable.ListBuffer
import scala.jdk.StreamConverters.*
import scala.util.Using

/** Spike T0.7: repeats checks (c) and (d) of T0.3 against a live Caddy edge,
  * meant to run as a native image, and exits non-zero when a check fails.
  */
object Main:
  def main(args: Array[String]): Unit =
    // "runtime" inside a native image, null on a JVM.
    println(
      s"image code: ${System.getProperty("org.graalvm.nativeimage.imagecode")}"
    )
    val workDirectory = Files.createTempDirectory("obsctl-t07-")
    val outcomes =
      try runAgainstEdge(workDirectory)
      finally deleteRecursively(workDirectory)
    val failed = outcomes.filterNot(_.passed)
    println(
      s"\n${outcomes.size - failed.size} of ${outcomes.size} checks passed"
    )
    if failed.nonEmpty then sys.exit(1)

  private def runAgainstEdge(workDirectory: Path): Seq[Outcome] =
    val pki = SpikePki.create(workDirectory)
    val server = HeaderReportServer.start()
    try
      val edge = CaddyEdge.start(
        workDirectory = workDirectory,
        upstreamPort = server.localPort
      )
      try SpikeChecks(pki = pki, edge = edge).runAll()
      finally edge.stop()
    finally server.stop()

  private def deleteRecursively(directory: Path): Unit =
    Using
      .resource(Files.walk(directory))(
        _.sorted(Comparator.reverseOrder()).toScala(List)
      )
      .foreach(Files.delete)

final case class Outcome(
    question: String,
    claim: String,
    passed: Boolean,
    evidence: String
):
  override def toString: String =
    s"${if passed then "PASS" else "FAIL"} ($question) $claim\n       $evidence"

/** The checks in the order they must run: the default `SSLContext` is installed
  * once, before the first `wss://` connection, because Uni's shared
  * `HttpClient` captures it then (T0.3 (c)).
  */
final class SpikeChecks(pki: SpikePki, edge: CaddyEdge):
  private val pinA = Fingerprint.of(pki.relayA)
  private val pinB = Fingerprint.of(pki.relayB)
  private val clientFingerprint = Fingerprint.of(pki.client)
  private val outcomes = ListBuffer.empty[Outcome]

  def runAll(): Seq[Outcome] =
    println(
      s"Caddy ${CaddyEdge.Image}: port A ${edge.portA} (relay A), port B ${edge.portB} (relay B)"
    )
    println(s"relay A $pinA\nrelay B $pinB\nclient  $clientFingerprint\n")
    val pins = PinningTrustManager(initialPins = Set(pinA))
    installDefaultContext(pins)
    checkPinnedConnectionByIp(pins)
    checkWrongPin(pins)
    checkPinAddedLater(pins)
    observePinRemoved(pins)
    outcomes.toList

  private def installDefaultContext(pins: PinningTrustManager): Unit =
    val context = SSLContext.getInstance("TLS")
    context.init(pki.clientKeyManagers, Array(pins), null)
    SSLContext.setDefault(context)

  // Caddy forwards the fingerprint of the certificate the client presented, so the report proves the identity too.
  private def checkPinnedConnectionByIp(pins: PinningTrustManager): Unit =
    val report = RelayClient.fetchReport(relayUri(edge.portA))
    val expected = s"[${clientFingerprint.canonical}]"
    record(
      question = "c",
      claim = "Uni connects by IP with the PKCS#12 identity and relay A pinned",
      passed = report == Right(expected),
      evidence =
        s"expected $expected; ${show(report)}; pin checks so far: ${pins.serverCheckCount}"
    )

  private def checkWrongPin(pins: PinningTrustManager): Unit =
    val report = RelayClient.fetchReport(relayUri(edge.portB))
    record(
      question = "c",
      claim =
        "the connection fails when the relay certificate (B) is not pinned",
      passed = report.left.exists(_.contains("is not pinned")),
      evidence = s"${show(report)}; pin checks so far: ${pins.serverCheckCount}"
    )

  private def checkPinAddedLater(pins: PinningTrustManager): Unit =
    pins.addPin(pinB)
    val report = RelayClient.fetchReport(relayUri(edge.portB))
    record(
      question = "d",
      claim =
        "relay B is accepted once its pin is added, in the same process and HttpClient",
      passed = report.isRight,
      evidence = s"${show(report)}; pin checks so far: ${pins.serverCheckCount}"
    )

  private def observePinRemoved(pins: PinningTrustManager): Unit =
    val checksBefore = pins.serverCheckCount
    pins.removePin(pinA)
    val report = RelayClient.fetchReport(relayUri(edge.portA))
    record(
      question = "d",
      claim = "(removal) relay A is refused once its pin is removed",
      passed = report.left.exists(_.contains("is not pinned")),
      evidence =
        s"${show(report)}; pin checks during this connection: ${pins.serverCheckCount - checksBefore}"
    )

  private def relayUri(port: Int): String = s"wss://127.0.0.1:$port/"

  private def show(result: Either[String, String]): String =
    result.fold(failure => s"failed: $failure", answer => s"answered: $answer")

  private def record(
      question: String,
      claim: String,
      passed: Boolean,
      evidence: String
  ): Unit =
    val outcome = Outcome(
      question = question,
      claim = claim,
      passed = passed,
      evidence = evidence
    )
    println(outcome)
    outcomes += outcome
