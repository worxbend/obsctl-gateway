package com.worxbend.obsctl.spikes.t06

import java.nio.file.{Files, Path}
import java.security.KeyStore
import java.security.cert.{CertificateFactory, X509Certificate}
import javax.net.ssl.{KeyManager, KeyManagerFactory}
import scala.util.Using

/** A certificate file and its key file. */
final case class KeyPairFiles(certificate: Path, key: Path):
  def load(): X509Certificate =
    Using.resource(Files.newInputStream(certificate)) { stream =>
      CertificateFactory.getInstance("X.509").generateCertificate(stream) match
        case x509: X509Certificate => x509
        case other                 =>
          throw IllegalStateException(
            s"$certificate is not X.509: ${other.getType}"
          )
    }

/** Self-signed EC P-256 certificates made with openssl: the relay certificate
  * before (A) and after (B) a rotation, and one client identity.
  *
  * Spike-only fixture code: throwaway keys in a temp directory deleted on exit,
  * a plain-text PKCS#12 password. Our components never create keys (SPEC 11);
  * real tests use the files under `testkit`.
  */
final case class SpikePki(
    relayA: KeyPairFiles,
    relayB: KeyPairFiles,
    client: KeyPairFiles,
    clientP12: Path
):
  def clientKeyManagers: Array[KeyManager] =
    val keyStore = KeyStore.getInstance("PKCS12")
    Using.resource(Files.newInputStream(clientP12))(stream =>
      keyStore.load(stream, SpikePki.P12Password.toCharArray)
    )
    val factory =
      KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm)
    factory.init(keyStore, SpikePki.P12Password.toCharArray)
    factory.getKeyManagers

object SpikePki:
  private val P12Password = "spike"

  def create(directory: Path): SpikePki =
    val pki = SpikePki(
      relayA = selfSigned(directory = directory, name = "relay-a"),
      relayB = selfSigned(directory = directory, name = "relay-b"),
      client = selfSigned(directory = directory, name = "client"),
      clientP12 = directory.resolve("client.p12")
    )
    val _ = Commands.run(
      Seq(
        "openssl",
        "pkcs12",
        "-export",
        "-in",
        pki.client.certificate.toString,
        "-inkey",
        pki.client.key.toString
      ) ++
        Seq(
          "-name",
          "client",
          "-passout",
          s"pass:$P12Password",
          "-out",
          pki.clientP12.toString
        )
    )
    pki

  private def selfSigned(directory: Path, name: String): KeyPairFiles =
    val files = KeyPairFiles(
      certificate = directory.resolve(s"$name.crt"),
      key = directory.resolve(s"$name.key")
    )
    val _ = Commands.run(
      Seq(
        "openssl",
        "req",
        "-x509",
        "-newkey",
        "ec",
        "-pkeyopt",
        "ec_paramgen_curve:prime256v1",
        "-nodes"
      ) ++
        Seq(
          "-days",
          "3650",
          "-subj",
          s"/CN=obsctl-$name",
          "-addext",
          s"subjectAltName=DNS:obsctl-$name"
        ) ++
        Seq("-keyout", files.key.toString, "-out", files.certificate.toString)
    )
    files
