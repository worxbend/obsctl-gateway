package com.worxbend.obsctl.spikes.t07

import java.nio.file.{Files, Path}
import java.security.KeyStore
import java.security.cert.{CertificateFactory, X509Certificate}
import javax.net.ssl.{KeyManager, KeyManagerFactory}
import scala.util.Using

/** Self-signed EC P-256 certificates made with openssl: two relay certificates
  * and one client identity. Spike-only fixture, as in T0.3: our real code never
  * creates keys (SPEC 11).
  */
final case class SpikePki(
    relayA: X509Certificate,
    relayB: X509Certificate,
    client: X509Certificate,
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
  // A throwaway identity generated per run and deleted with the work directory.
  private val P12Password = "spike"

  def create(directory: Path): SpikePki =
    Seq("relay-a", "relay-b", "client").foreach(name =>
      selfSigned(directory = directory, name = name)
    )
    val clientP12 = directory.resolve("client.p12")
    val _ = Commands.run(
      Seq(
        "openssl",
        "pkcs12",
        "-export",
        "-in",
        s"$directory/client.crt",
        "-inkey",
        s"$directory/client.key"
      ) ++
        Seq(
          "-name",
          "client",
          "-passout",
          s"pass:$P12Password",
          "-out",
          clientP12.toString
        )
    )
    SpikePki(
      relayA = load(directory.resolve("relay-a.crt")),
      relayB = load(directory.resolve("relay-b.crt")),
      client = load(directory.resolve("client.crt")),
      clientP12 = clientP12
    )

  private def selfSigned(directory: Path, name: String): Unit =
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
        Seq("-keyout", s"$directory/$name.key", "-out", s"$directory/$name.crt")
    )

  private def load(certificate: Path): X509Certificate =
    Using.resource(Files.newInputStream(certificate)) { stream =>
      CertificateFactory.getInstance("X.509").generateCertificate(stream) match
        case x509: X509Certificate => x509
        case other                 =>
          throw IllegalStateException(
            s"$certificate is not X.509: ${other.getType}"
          )
    }
