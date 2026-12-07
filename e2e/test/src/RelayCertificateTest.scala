package com.worxbend.obsctl.e2e

import java.nio.file.{Files, Path}
import java.security.cert.{CertificateFactory, X509Certificate}
import scala.jdk.CollectionConverters.*
import scala.util.Using
import wvlet.uni.test.*

/** The relay certificate `deploy/certs/new-cert.sh` writes (SPEC 4.6, SPEC 5). No Docker. */
class RelayCertificateTest extends UniTest:
  private val Address       = "203.0.113.10"
  private val IpAddressType = 7

  test(
    "the certificate new-cert.sh writes for role relay is self-signed and its subject alternative name contains the given IP"
  ) {
    val directory = Files.createTempDirectory("obsctl-relay-cert")
    IssuedRelay.issue(directory = directory, address = Address) match
      case Left(problem) =>
        StackFiles.deleteTree(directory = directory)
        fail(problem)
      case Right(issued) =>
        try
          val certificate = readCertificate(file = issued.certificate)
          certificate.verify(certificate.getPublicKey)
          certificate.getSubjectX500Principal shouldBe certificate.getIssuerX500Principal
          ipNames(certificate = certificate) shouldContain Address
        finally issued.close()
  }

  private def readCertificate(file: Path): X509Certificate =
    val factory = CertificateFactory.getInstance("X.509")
    Using.resource(Files.newInputStream(file))(factory.generateCertificate) match
      case certificate: X509Certificate => certificate
      case _                            => fail(s"${file.getFileName} is not an X.509 certificate")

  private def ipNames(certificate: X509Certificate): Seq[String] =
    val names = Option(certificate.getSubjectAlternativeNames).map(_.asScala).getOrElse(Iterable.empty)
    names.flatMap { entry =>
      entry.asScala.toList match
        case kind :: name :: _ if isIpAddress(kind = kind) => ipText(name = name)
        case _                                             => None
    }.toSeq

  private def isIpAddress(kind: Any): Boolean = kind match
    case number: java.lang.Integer => number.intValue == IpAddressType
    case _                         => false

  private def ipText(name: Any): Option[String] = name match
    case text: String       => Some(text)
    case bytes: Array[Byte] => Some(bytes.map(byte => (byte & 0xff).toString).mkString("."))
    case _                  => None
