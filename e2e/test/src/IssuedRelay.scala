package com.worxbend.obsctl.e2e

import com.worxbend.obsctl.kernel.{CertificateFingerprint, PemCertificate, Sensitive}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.security.SecureRandom
import scala.util.control.NonFatal

/** A relay certificate from `deploy/certs/new-cert.sh`. The PKCS#12 password stays in memory and out of `toString`. */
final class IssuedRelay private (
  directory:       Path,
  val certificate: Path,
  val key:         Path,
  val fingerprint: CertificateFingerprint,
  password:        Sensitive[String],
) extends AutoCloseable:
  def pkcs12Password: Sensitive[String] = password

  def close(): Unit = StackFiles.deleteTree(directory = directory)

  override def toString: String = "IssuedRelay(<redacted>)"

object IssuedRelay:
  private val Loopback       = "127.0.0.1"
  private val Name           = "relay-next"
  private val PasswordLength = 24
  private val Alphabet       = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
  private val Script         = Path.of("deploy", "certs", "new-cert.sh")

  def issue(directory: Path): Either[String, IssuedRelay] =
    issue(directory = directory, address = Loopback)

  def issue(directory: Path, address: String): Either[String, IssuedRelay] =
    val secret = password()
    StackFiles.find(relative = Script).flatMap { script =>
      run(script = script, directory = directory, address = address, password = secret).flatMap { text =>
        issued(directory = directory, text = text, password = secret)
      }
    }

  private def issued(directory: Path, text: String, password: Sensitive[String]): Either[String, IssuedRelay] =
    text.trim.split('\n').toList match
      case key :: certificate :: _ :: Nil =>
        val keyPath         = Path.of(key.trim)
        val certificatePath = Path.of(certificate.trim)
        PemCertificate.read(file = certificatePath).left.map(_.message).map { pem =>
          new IssuedRelay(
            directory   = directory,
            certificate = certificatePath,
            key         = keyPath,
            fingerprint = pem.fingerprint,
            password    = password,
          )
        }
      case _ => Left("new-cert.sh did not print the key, certificate and PKCS#12 paths")

  private def run(script: Path, directory: Path, address: String, password: Sensitive[String]): Either[String, String] =
    val command = ProcessBuilder("bash", script.toString, "relay", Name, directory.toString, address)
    command.environment().put("OBSCTL_PKCS12_PASSWORD", password.reveal): Unit
    command.redirectErrorStream(true)
    try
      val process = command.start()
      val text    = String(process.getInputStream.readAllBytes(), UTF_8)
      val code    = process.waitFor()
      if code == 0 then Right(text)
      else Left(redact(text = text, password = password).take(500))
    catch case NonFatal(error) => Left(s"new-cert.sh failed: ${error.getClass.getSimpleName}")

  private def password(): Sensitive[String] =
    val random = SecureRandom()
    val chars  = Array.tabulate(PasswordLength)(_ => Alphabet.charAt(random.nextInt(Alphabet.length)))
    try Sensitive(new String(chars))
    finally java.util.Arrays.fill(chars, '\u0000')

  private def redact(text: String, password: Sensitive[String]): String =
    text
      .replace(password.reveal, "[redacted]")
      .replaceAll("(?s)-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----", "[redacted key]")
