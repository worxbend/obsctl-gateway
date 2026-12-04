package com.worxbend.obsctl.agent.adapter

import com.worxbend.obsctl.agent.domain.{PinDecision, RelayPins}
import com.worxbend.obsctl.kernel.CertificateFingerprint
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.util.control.NonFatal
import wvlet.uni.log.LogSupport

/** The pin set in memory, stored in `trust.yml` when a rule-6 update is accepted, and re-read while the agent runs. */
final class FileRelayPins private (
  file:        Path,
  initial:     Set[CertificateFingerprint],
  initialHash: String,
) extends RelayPins with LogSupport:
  private val pins         = AtomicReference(initial)
  private val appliedHash  = AtomicReference(initialHash)
  private val reportedHash = AtomicReference("")
  private val running      = AtomicBoolean(false)
  private val worker       = AtomicReference[Option[Thread]](None)

  def current: Set[CertificateFingerprint] = pins.get()

  def offer(
    offered:    Set[CertificateFingerprint],
    connection: Option[CertificateFingerprint],
  ): Set[CertificateFingerprint] =
    PinDecision.decide(offered = offered, connection = connection) match
      case PinDecision.Refuse(reason)  => refuse(reason)
      case PinDecision.Apply(accepted) => store(accepted)

  def start(): Unit =
    if running.compareAndSet(false, true) then
      val thread = Thread.ofVirtual().name("trust-yml").unstarted(() => poll())
      worker.set(Some(thread))
      thread.start()

  def stop(): Unit =
    if running.compareAndSet(true, false) then worker.getAndSet(None).foreach(_.interrupt())

  private def refuse(reason: String): Set[CertificateFingerprint] =
    val held = current
    warn(s"refusing the relay pin set: $reason; holding ${TrustFile.listed(held)}")
    held

  private def store(accepted: Set[CertificateFingerprint]): Set[CertificateFingerprint] =
    TrustFile.write(file = file, pins = accepted) match
      case Left(error) =>
        warn(s"the relay pin set was not stored: ${error.message}")
        current
      case Right(stored) =>
        pins.set(stored)
        appliedHash.set(hashOf(file))
        info(s"the relay pin set is now ${TrustFile.listed(stored)}")
        stored

  private def poll(): Unit =
    while running.get() do
      try
        reload()
        Thread.sleep(FileRelayPins.PollInterval.toMillis)
      catch
        case _: InterruptedException => running.set(false)
        case NonFatal(error)         => warn(s"trust.yml was not read (${error.getClass.getSimpleName})")

  private def reload(): Unit =
    TrustFile.load(file = file) match
      case Left(error) => reportOnce(marker = error.message, text = s"keeping the pin set: ${error.message}")
      case Right(TrustSnapshot.Absent)                => ()
      case Right(TrustSnapshot.Present(loaded, hash)) =>
        if hash != appliedHash.get() then applyLoaded(loaded = loaded, hash = hash)

  private def applyLoaded(loaded: Set[CertificateFingerprint], hash: String): Unit =
    val previous = pins.getAndSet(loaded)
    appliedHash.set(hash)
    reportedHash.set("")
    if previous != loaded then info(s"trust.yml now pins ${TrustFile.listed(loaded)}")

  private def reportOnce(marker: String, text: String): Unit =
    if reportedHash.getAndSet(marker) != marker then warn(text)

  private def hashOf(path: Path): String =
    TrustFile.load(file = path) match
      case Right(TrustSnapshot.Present(_, hash)) => hash
      case _                                     => ""

  private def warnDifference(seed: Set[CertificateFingerprint]): Unit =
    warn(
      s"trust.yml differs from gateway.certificates; trust.yml wins. " +
        s"trust.yml pins ${TrustFile.listed(current)}; gateway.certificates pins ${TrustFile.listed(seed)}"
    )

object FileRelayPins:
  /** The relay re-reads its configuration every second and applies a change within 5 s. Match that cadence. */
  private val PollInterval = Duration.ofSeconds(1)

  def open(directory: Path, seed: Set[CertificateFingerprint]): Either[TrustError, FileRelayPins] =
    val file = TrustFile.location(directory)
    TrustFile.load(file = file).map {
      case TrustSnapshot.Absent =>
        new FileRelayPins(file = file, initial = seed, initialHash = "")
      case TrustSnapshot.Present(loaded, hash) =>
        val pins = new FileRelayPins(file = file, initial = loaded, initialHash = hash)
        if loaded != seed then pins.warnDifference(seed = seed)
        pins
    }
