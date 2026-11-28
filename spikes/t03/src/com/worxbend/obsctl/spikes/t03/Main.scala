package com.worxbend.obsctl.spikes.t03

import java.nio.file.{Files, Path}
import java.util.Comparator
import javax.net.ssl.SSLContext
import scala.collection.mutable.ListBuffer
import scala.jdk.StreamConverters.*
import scala.util.Using

/** Spike T0.3: answers (a) to (d) against a live Caddy edge and exits non-zero
  * when an answer is "no".
  */
object Main:
  def main(args: Array[String]): Unit =
    val workDirectory = Files.createTempDirectory("obsctl-t03-")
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
      val edge = CaddyEdge.start(workDirectory, upstreamPort = server.localPort)
      try SpikeChecks(pki, edge).runAll()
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

/** The checks, in the order they must run: the default `SSLContext` is
  * installed once, half way through.
  */
final class SpikeChecks(pki: SpikePki, edge: CaddyEdge):
  private val pinA = Fingerprint.of(pki.relayA)
  private val pinB = Fingerprint.of(pki.relayB)
  private val clientFingerprint = Fingerprint.of(pki.client)
  private val certificateHeader = HeaderReportServer.CertificateHeader
  private val outcomes = ListBuffer.empty[Outcome]

  def runAll(): Seq[Outcome] =
    println(
      s"Caddy ${CaddyEdge.Image}: port A ${edge.portA} (relay A), port B ${edge.portB} (relay B)"
    )
    println(s"relay A $pinA\nrelay B $pinB\nclient  $clientFingerprint\n")
    checkRefusalWithoutCertificate()
    checkHostnameVerification()
    val pins = PinningTrustManager(initialPins = Set(pinA))
    installDefaultContext(pins)
    checkPinnedConnectionByIp(pins)
    checkFingerprintHeader()
    checkWrongPin(pins)
    checkPinAddedLater(pins)
    observePinRemoved(pins)
    outcomes.toList

  private def checkRefusalWithoutCertificate(): Unit =
    val refusal = RawTlsProbe.refusalWithoutCertificate(
      edge.portA,
      PinningTrustManager(initialPins = Set(pinA))
    )
    record(
      "a",
      "Caddy refuses a caller without a client certificate",
      refusal.left.exists(_.contains("certificate_required")),
      show(refusal)
    )

  private def checkHostnameVerification(): Unit =
    val pinning = PinningTrustManager(initialPins = Set(pinA))
    val extended = RawTlsProbe.requestUnderHostnameCheck(
      edge.portA,
      pinning,
      pki.clientKeyManagers
    )
    record(
      "c",
      "an X509ExtendedTrustManager passes the HTTPS check by IP address",
      extended.isRight,
      show(extended)
    )
    val plain = RawTlsProbe.requestUnderHostnameCheck(
      edge.portA,
      RawTlsProbe.plain(pinning),
      pki.clientKeyManagers
    )
    record(
      "c",
      "(contrast) a plain X509TrustManager fails the same check",
      plain.isLeft,
      show(plain)
    )

  private def installDefaultContext(pins: PinningTrustManager): Unit =
    val context = SSLContext.getInstance("TLS")
    context.init(pki.clientKeyManagers, Array(pins), null)
    SSLContext.setDefault(context)

  private def checkPinnedConnectionByIp(pins: PinningTrustManager): Unit =
    val report =
      RelayClient.fetchReport(relayUri(edge.portA), sentHeaders = Seq.empty)
    record(
      "a, c",
      "Uni connects by IP with the PKCS#12 identity and relay A pinned; Caddy accepts the self-signed certificate",
      report.isRight,
      s"${show(report)}; pin checks so far: ${pins.serverCheckCount}"
    )

  private def checkFingerprintHeader(): Unit =
    val forged = Seq(
      certificateHeader -> "sha256:forged",
      certificateHeader.toLowerCase -> pinA.canonical
    )
    val report =
      RelayClient.fetchReport(relayUri(edge.portA), sentHeaders = forged)
    val expected = s"[${clientFingerprint.canonical}]"
    record(
      "b",
      s"$certificateHeader is the client fingerprint and replaces two caller-sent values",
      report == Right(expected),
      s"expected $expected; ${show(report)}"
    )

  private def checkWrongPin(pins: PinningTrustManager): Unit =
    val report =
      RelayClient.fetchReport(relayUri(edge.portB), sentHeaders = Seq.empty)
    record(
      "c",
      "the connection fails when the relay certificate (B) is not pinned",
      report.left.exists(_.contains("is not pinned")),
      s"${show(report)}; pin checks so far: ${pins.serverCheckCount}"
    )

  private def checkPinAddedLater(pins: PinningTrustManager): Unit =
    pins.addPin(pinB)
    val report =
      RelayClient.fetchReport(relayUri(edge.portB), sentHeaders = Seq.empty)
    record(
      "d",
      "relay B is accepted once its pin is added, in the same JVM and HttpClient",
      report.isRight,
      s"${show(report)}; pin checks so far: ${pins.serverCheckCount}"
    )

  private def observePinRemoved(pins: PinningTrustManager): Unit =
    val checksBefore = pins.serverCheckCount
    pins.removePin(pinA)
    val report =
      RelayClient.fetchReport(relayUri(edge.portA), sentHeaders = Seq.empty)
    record(
      "d",
      "(removal) relay A is refused once its pin is removed",
      report.isLeft,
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
    val outcome = Outcome(question, claim, passed, evidence)
    println(outcome)
    outcomes += outcome
