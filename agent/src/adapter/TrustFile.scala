package com.worxbend.obsctl.agent.adapter

import com.worxbend.obsctl.kernel.{CertificateFingerprint, ConfigError, ConfigFile}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path, StandardCopyOption}
import java.security.MessageDigest
import java.util.HexFormat
import scala.util.control.NonFatal
import wvlet.uni.weaver.Weaver

/** Why `trust.yml` was not applied. Messages name the file and never a secret. */
enum TrustError:
  case Unreadable(file: Path)
  case Invalid(file: Path, reason: String)
  case Empty(file: Path)
  case NotStored(file: Path)

  def message: String = this match
    case Unreadable(file)      => s"cannot read trust file $file"
    case Invalid(file, reason) => s"$file: $reason"
    case Empty(file)           => s"$file must list at least one certificate"
    case NotStored(file)       => s"cannot store trust file $file"

/** What reading `trust.yml` found. Absence is not an error: the seed in `config.yml` is still in force. */
enum TrustSnapshot:
  case Absent
  case Present(pins: Set[CertificateFingerprint], hash: String)

/** `trust.yml` beside the agent configuration: mode 0600, written by a temporary file and a rename (SPEC 4.5). */
object TrustFile:
  val FileName: String = "trust.yml"

  private val OwnerOnly = PosixFilePermissions.fromString("rw-------")

  def location(directory: Path): Path = directory.resolve(FileName)

  def listed(pins: Set[CertificateFingerprint]): String =
    pins.toSeq.map(_.canonical).sorted.mkString(", ")

  def load(file: Path): Either[TrustError, TrustSnapshot] =
    if !Files.exists(file) then Right(TrustSnapshot.Absent)
    else readBytes(file).flatMap(bytes => parse(file = file, bytes = bytes))

  def add(
    directory:   Path,
    seed:        Set[CertificateFingerprint],
    fingerprint: CertificateFingerprint,
  ): Either[TrustError, Set[CertificateFingerprint]] =
    held(directory = directory, seed = seed).flatMap { pins =>
      write(file = location(directory), pins = pins + fingerprint)
    }

  def replace(directory: Path, fingerprint: CertificateFingerprint): Either[TrustError, Set[CertificateFingerprint]] =
    write(file = location(directory), pins = Set(fingerprint))

  def write(file: Path, pins: Set[CertificateFingerprint]): Either[TrustError, Set[CertificateFingerprint]] =
    if pins.isEmpty then Left(TrustError.Empty(file = file))
    else store(file = file, pins = pins)

  private def held(
    directory: Path,
    seed:      Set[CertificateFingerprint],
  ): Either[TrustError, Set[CertificateFingerprint]] =
    load(file = location(directory)).map {
      case TrustSnapshot.Absent           => seed
      case TrustSnapshot.Present(pins, _) => pins
    }

  private def readBytes(file: Path): Either[TrustError, Array[Byte]] =
    try Right(Files.readAllBytes(file))
    catch case NonFatal(_) => Left(TrustError.Unreadable(file = file))

  private def parse(file: Path, bytes: Array[Byte]): Either[TrustError, TrustSnapshot] =
    ConfigFile
      .load[TrustDocument](file = file, environment = Map.empty)
      .left
      .map(error => classify(file = file, error = error))
      .flatMap(document => present(file = file, certificates = document.certificates, hash = digest(bytes)))

  private def classify(file: Path, error: ConfigError): TrustError = error match
    case ConfigError.Unreadable(_, _) => TrustError.Unreadable(file = file)
    case other                        => TrustError.Invalid(file = file, reason = other.message)

  private def present(
    file:         Path,
    certificates: Seq[CertificateFingerprint],
    hash:         String,
  ): Either[TrustError, TrustSnapshot] =
    if certificates.isEmpty then Left(TrustError.Empty(file = file))
    else Right(TrustSnapshot.Present(pins = certificates.toSet, hash = hash))

  private def store(file: Path, pins: Set[CertificateFingerprint]): Either[TrustError, Set[CertificateFingerprint]] =
    Option(file.getParent) match
      case None            => Left(TrustError.NotStored(file = file))
      case Some(directory) => writeStaged(directory = directory, file = file, text = text(pins)).map(_ => pins)

  private def writeStaged(directory: Path, file: Path, text: String): Either[TrustError, Unit] =
    val staged =
      try Right(Files.createTempFile(directory, ".trust-", ".tmp"))
      catch case NonFatal(_) => Left(TrustError.NotStored(file = file))
    staged.flatMap(pending => commit(pending = pending, file = file, text = text))

  private def commit(pending: Path, file: Path, text: String): Either[TrustError, Unit] =
    try
      Files.setPosixFilePermissions(pending, OwnerOnly)
      Files.writeString(pending, text, UTF_8)
      Files.move(pending, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
      Files.setPosixFilePermissions(file, OwnerOnly)
      Right(())
    catch
      case NonFatal(_) =>
        try Files.deleteIfExists(pending)
        catch case NonFatal(_) => ()
        Left(TrustError.NotStored(file = file))

  private def text(pins: Set[CertificateFingerprint]): String =
    val lines = pins.toSeq.map(_.canonical).sorted.map(fingerprint => s"""  - "$fingerprint"""").mkString("\n")
    s"certificates:\n$lines\n"

  private def digest(bytes: Array[Byte]): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

final case class TrustDocument(certificates: Seq[CertificateFingerprint]) derives Weaver
