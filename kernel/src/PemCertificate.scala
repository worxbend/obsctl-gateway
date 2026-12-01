package com.worxbend.obsctl.kernel

import java.io.{ByteArrayInputStream, IOException}
import java.nio.file.{Files, Path}
import java.security.cert.{CertificateException, CertificateFactory, X509Certificate}
import java.time.Instant
import scala.util.Using

/** A certificate read from PEM, reduced to the fingerprint and the expiry the `fingerprint` command prints. */
final case class PemCertificate(fingerprint: CertificateFingerprint, expiresAt: Instant)

enum CertificateReadError:
  case Unreadable(file: Path)
  case NotACertificate(file: Path)

  def message: String = this match
    case Unreadable(file)      => s"cannot read certificate file $file"
    case NotACertificate(file) => s"$file is not a PEM certificate"

object PemCertificate:
  def read(file: Path): Either[CertificateReadError, PemCertificate] =
    val bytes =
      try Right(Files.readAllBytes(file))
      catch case _: IOException => Left(CertificateReadError.Unreadable(file = file))
    bytes.flatMap(parse(file, _))

  private def parse(file: Path, bytes: Array[Byte]): Either[CertificateReadError, PemCertificate] =
    try
      val factory     = CertificateFactory.getInstance("X.509")
      val certificate = Using.resource(ByteArrayInputStream(bytes))(factory.generateCertificate)
      certificate match
        case x509: X509Certificate =>
          Right(PemCertificate(fingerprint = CertificateFingerprint.of(x509), expiresAt = x509.getNotAfter.toInstant))
        case _ => Left(CertificateReadError.NotACertificate(file = file))
    catch case _: CertificateException => Left(CertificateReadError.NotACertificate(file = file))
