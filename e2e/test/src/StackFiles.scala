package com.worxbend.obsctl.e2e

import com.worxbend.obsctl.kernel.{CertificateFingerprint, PemCertificate, Sensitive}
import java.io.IOException
import java.nio.file.{Files, Path, StandardCopyOption}
import java.nio.file.attribute.PosixFilePermissions
import java.util.Comparator
import scala.util.control.NonFatal

/** Test-kit certificates and the Caddy file the stack mounts. The image tag is read from `deploy/caddy/image`. */
object StackFiles:
  val IdentityPassword: Sensitive[String] = Sensitive("spike")

  /** Long enough for the relay's minimum. A local stack uses this; an addressed stack uses the environment. */
  val GatewayPassword: String = "stack-gateway-password"

  val ObsPassword: String = "stack-obs-password-1"

  final case class Material(
    relayCertificate:    Path,
    relayKey:            Path,
    relayFingerprint:    CertificateFingerprint,
    agentIdentity:       Path,
    agentFingerprint:    CertificateFingerprint,
    clientIdentity:      Path,
    clientFingerprint:   CertificateFingerprint,
    clientBCertificate:  Path,
    clientBIdentity:     Path,
    clientBFingerprint:  CertificateFingerprint,
    strangerIdentity:    Path,
    strangerFingerprint: CertificateFingerprint,
    caddyfile:           Path,
    image:               String,
  )

  def load(): Either[String, Material] =
    for
      relayCertificate    <- locate(relative = Path.of("testkit", "resources", "certs", "relay.crt"))
      relayKey            <- locate(relative = Path.of("testkit", "resources", "certs", "relay.key"))
      agentIdentity       <- locate(relative = Path.of("testkit", "resources", "certs", "agent.p12"))
      agentCertificate    <- locate(relative = Path.of("testkit", "resources", "certs", "agent.crt"))
      clientIdentity      <- locate(relative = Path.of("testkit", "resources", "certs", "client-a.p12"))
      clientCertificate   <- locate(relative = Path.of("testkit", "resources", "certs", "client-a.crt"))
      clientBIdentity     <- locate(relative = Path.of("testkit", "resources", "certs", "client-b.p12"))
      clientBCertificate  <- locate(relative = Path.of("testkit", "resources", "certs", "client-b.crt"))
      strangerIdentity    <- locate(relative = Path.of("testkit", "resources", "certs", "stranger.p12"))
      strangerCertificate <- locate(relative = Path.of("testkit", "resources", "certs", "stranger.crt"))
      caddyfile           <- locate(relative = Path.of("deploy", "caddy", "Caddyfile"))
      imageFile           <- locate(relative = Path.of("deploy", "caddy", "image"))
      relayFingerprint    <- fingerprint(file = relayCertificate)
      agentFingerprint    <- fingerprint(file = agentCertificate)
      clientFingerprint   <- fingerprint(file = clientCertificate)
      clientBFingerprint  <- fingerprint(file = clientBCertificate)
      strangerFingerprint <- fingerprint(file = strangerCertificate)
      image               <- imageTag(file = imageFile)
    yield Material(
      relayCertificate    = relayCertificate,
      relayKey            = relayKey,
      relayFingerprint    = relayFingerprint,
      agentIdentity       = agentIdentity,
      agentFingerprint    = agentFingerprint,
      clientIdentity      = clientIdentity,
      clientFingerprint   = clientFingerprint,
      clientBCertificate  = clientBCertificate,
      clientBIdentity     = clientBIdentity,
      clientBFingerprint  = clientBFingerprint,
      strangerIdentity    = strangerIdentity,
      strangerFingerprint = strangerFingerprint,
      caddyfile           = caddyfile,
      image               = image,
    )

  /** Copies only the relay certificate and key. Caddy does not receive the agent or client keys. */
  def stage(material: Material): Either[String, StagedCertificates] =
    val directory = Files.createTempDirectory("obsctl-caddy-certs")
    try
      val _   = Files.copy(material.relayCertificate, directory.resolve("relay.crt"))
      val key = Files.copy(material.relayKey, directory.resolve("relay.key"))
      readable(path = key)
      Right(StagedCertificates(directory = directory))
    catch
      case error: IOException =>
        deleteTree(directory = directory)
        Left(s"could not stage the relay certificate: ${error.getClass.getSimpleName}")

  /** Copy to a sibling, then rename. Caddy keeps the previous files until `SIGUSR1`. */
  def installRelay(directory: Path, certificate: Path, key: Path): Either[String, Unit] =
    swap(target = directory.resolve("relay.crt"), source = certificate).flatMap { _ =>
      swap(target = directory.resolve("relay.key"), source = key).map { _ =>
        readable(path = directory.resolve("relay.key"))
      }
    }

  def deleteTree(directory: Path): Unit =
    if Files.exists(directory) then
      Files.walk(directory).sorted(Comparator.reverseOrder()).forEach(path => Files.delete(path))

  def find(relative: Path): Either[String, Path] = locate(relative)

  private def locate(relative: Path): Either[String, Path] =
    Iterator
      .iterate(Path.of("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .map(_.resolve(relative))
      .find(Files.isRegularFile(_))
      .toRight(s"missing $relative")
      .map(found => ownerOnlyIdentity(relative = relative, file = found))

  private def fingerprint(file: Path): Either[String, CertificateFingerprint] =
    PemCertificate.read(file = file).left.map(_.message).map(_.fingerprint)

  private def imageTag(file: Path): Either[String, String] =
    val tag =
      try Files.readString(file).trim
      catch case _: IOException => ""
    if tag.isEmpty || tag.exists(character => character.isWhitespace) then
      Left(s"$file must contain one Caddy image tag")
    else Right(tag)

  private def swap(target: Path, source: Path): Either[String, Unit] =
    val pending = target.resolveSibling(s".${target.getFileName}.next")
    try
      val _ = Files.copy(source, pending, StandardCopyOption.REPLACE_EXISTING)
      val _ = Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
      Right(())
    catch
      case NonFatal(error) =>
        try Files.deleteIfExists(pending)
        catch case NonFatal(_) => ()
        Left(s"could not replace ${target.getFileName}: ${error.getClass.getSimpleName}")

  /** Git stores the fixture as 0644. PKCS#12 load refuses group or other bits. The edge key stays widened below. */
  private def ownerOnlyIdentity(relative: Path, file: Path): Path =
    if relative.getFileName.toString.endsWith(".p12") then
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------")): Unit
    file

  /** The key is mounted into the container. A non-root image user could not read mode 0600. */
  private def readable(path: Path): Unit =
    try
      val permissions = PosixFilePermissions.fromString("rw-r--r--")
      val _           = Files.setPosixFilePermissions(path, permissions)
    catch case _: UnsupportedOperationException => ()

/** The staged relay certificate directory. `close` deletes it, so close Caddy first. */
final class StagedCertificates(val directory: Path) extends AutoCloseable:
  def close(): Unit =
    try StackFiles.deleteTree(directory = directory)
    catch case NonFatal(_) => ()
