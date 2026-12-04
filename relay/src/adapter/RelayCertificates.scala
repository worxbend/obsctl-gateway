package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.kernel.{CertificateFingerprint, ConfigFile, PemCertificate}
import com.worxbend.obsctl.relay.domain.{CertificateHolder, RelayConfig, RelayConfigError, TrustedClient, TrustTable}
import java.io.IOException
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardCopyOption}
import java.security.SecureRandom
import scala.util.control.NonFatal
import wvlet.uni.json.JSON.{JSONArray, JSONObject, JSONString, JSONValue}
import wvlet.uni.text.yaml.{YAML, YAMLDocument}

/** Why a certificate command did not change `relay.yml`. Messages name the file and never a secret. */
enum CertificateEditError:
  case Unreadable(file: Path, reason: String)
  case Rejected(detail: String)
  case NotStored(file: Path)

  def message: String = this match
    case Unreadable(file, reason) => s"cannot read $file: $reason"
    case Rejected(detail)         => detail
    case NotStored(file)          => s"cannot store $file"

/** Reads and edits the certificate lists in `relay.yml`. A change is written to a temporary file and renamed, so the
  * running relay's watcher sees the whole file or the previous one (SPEC 4.5).
  */
object RelayCertificates:
  private enum Claim:
    case Absent
    case Present

  def list(file: Path, environment: Map[String, String]): Either[CertificateEditError, Seq[String]] =
    read(file = file, environment = environment).map(linesOf)

  def add(
    file:        Path,
    environment: Map[String, String],
    holder:      CertificateHolder,
    certificate: Path,
  ): Either[CertificateEditError, Unit] =
    PemCertificate.read(file = certificate).left.map(error =>
      CertificateEditError.Rejected(detail = error.message)
    ).flatMap {
      readCertificate =>
        change(file = file, environment = environment) { (text, loaded) =>
          for
            _      <- valid(file = file, loaded = loaded)
            claim  <- claimed(file = file, loaded = loaded, holder = holder, fingerprint = readCertificate.fingerprint)
            edited <- claim match
                        case Claim.Present => Right(None)
                        case Claim.Absent  =>
                          rewrite(text)(document => insert(document, loaded, holder, readCertificate.fingerprint))
                            .left
                            .map(kind =>
                              rejected(file = file, message = s"could not edit the certificate list ($kind)")
                            )
                            .map(Some(_))
          yield edited
        }
    }

  def remove(
    file:        Path,
    environment: Map[String, String],
    fingerprint: CertificateFingerprint,
  ): Either[CertificateEditError, Unit] =
    change(file = file, environment = environment) { (text, loaded) =>
      val paths = removalPaths(loaded = loaded, fingerprint = fingerprint)
      if paths.isEmpty then Left(rejected(file = file, message = s"${fingerprint.canonical} is not registered"))
      else
        rewrite(text)(document => paths.foldLeft(document)((current, path) => current.remove(path)))
          .left
          .map(kind => rejected(file = file, message = s"could not edit the certificate list ($kind)"))
          .map(Some(_))
    }

  private def linesOf(config: RelayConfig): Seq[String] =
    val trust = config.trust
    trust.gatewayCertificates.map(fingerprint => s"gateway ${fingerprint.canonical}") ++
      trust.agentCertificates.map(fingerprint => s"agent ${fingerprint.canonical}") ++
      trust.clients.flatMap(client =>
        client.certificates.map(fingerprint => s"client ${client.name} ${fingerprint.canonical}")
      )

  private def read(file: Path, environment: Map[String, String]): Either[CertificateEditError, RelayConfig] =
    RelayConfigReader(environment = environment, random = SecureRandom())
      .read(file = file)
      .left
      .map(error => rejected(file = file, message = error.message))

  private def change(
    file:        Path,
    environment: Map[String, String],
  )(
    decide: (String, RelayConfigFile) => Either[CertificateEditError, Option[String]]
  ): Either[CertificateEditError, Unit] =
    load(file = file, environment = environment).flatMap { (text, loaded) =>
      decide(text, loaded).flatMap {
        case None         => Right(())
        case Some(edited) => publish(file = file, text = edited, environment = environment)
      }
    }

  private def load(
    file:        Path,
    environment: Map[String, String],
  ): Either[CertificateEditError, (String, RelayConfigFile)] =
    readText(file).flatMap { text =>
      ConfigFile
        .load[RelayConfigFile](file = file, environment = environment)
        .left
        .map(error => rejected(file = file, message = error.message))
        .map(loaded => (text, loaded))
    }

  private def readText(file: Path): Either[CertificateEditError, String] =
    try Right(Files.readString(file, UTF_8))
    catch case e: IOException => Left(CertificateEditError.Unreadable(file = file, reason = e.toString))

  private def valid(file: Path, loaded: RelayConfigFile): Either[CertificateEditError, Unit] =
    trust(loaded).left.map(error => rejected(file = file, message = error.message)).map(_ => ())

  private def claimed(
    file:        Path,
    loaded:      RelayConfigFile,
    holder:      CertificateHolder,
    fingerprint: CertificateFingerprint,
  ): Either[CertificateEditError, Claim] =
    val holders = holdersOf(loaded = loaded, fingerprint = fingerprint).distinct
    if holders.isEmpty then Right(Claim.Absent)
    else if holders == Seq(holder) then Right(Claim.Present)
    else
      val ordered = order(holders = (holders :+ holder).distinct)
      Left(rejected(
        file    = file,
        message = RelayConfigError.FingerprintWithSeveralRoles(fingerprint = fingerprint, holders = ordered).message,
      ))

  private def trust(loaded: RelayConfigFile): Either[RelayConfigError, TrustTable] =
    TrustTable.from(
      gateway = loaded.gateway_certificates,
      agent   = loaded.agent.certificates,
      clients = loaded.clients.map(client => TrustedClient(name = client.name, certificates = client.certificates)),
    )

  private def holdersOf(loaded: RelayConfigFile, fingerprint: CertificateFingerprint): Seq[CertificateHolder] =
    val gateway =
      if loaded.gateway_certificates.contains(fingerprint) then Seq(CertificateHolder.Gateway) else Seq.empty
    val agent   = if loaded.agent.certificates.contains(fingerprint) then Seq(CertificateHolder.Agent) else Seq.empty
    val clients = loaded.clients.collect {
      case client if client.certificates.contains(fingerprint) => CertificateHolder.Client(name = client.name)
    }
    gateway ++ agent ++ clients

  private def order(holders: Seq[CertificateHolder]): Seq[CertificateHolder] =
    holders.sortBy {
      case CertificateHolder.Gateway      => (0, "")
      case CertificateHolder.Agent        => (1, "")
      case CertificateHolder.Client(name) => (2, name)
    }

  private def insert(
    document:    YAMLDocument,
    loaded:      RelayConfigFile,
    holder:      CertificateHolder,
    fingerprint: CertificateFingerprint,
  ): YAMLDocument = holder match
    case CertificateHolder.Gateway =>
      append(
        document    = document,
        path        = Seq("gateway_certificates", loaded.gateway_certificates.size),
        fingerprint = fingerprint,
      )
    case CertificateHolder.Agent =>
      append(
        document    = document,
        path        = Seq("agent", "certificates", loaded.agent.certificates.size),
        fingerprint = fingerprint,
      )
    case CertificateHolder.Client(name) =>
      val index = loaded.clients.indexWhere(_.name == name)
      if index < 0 then
        document.set(Seq("clients", loaded.clients.size), clientEntry(name = name, fingerprint = fingerprint))
      else
        append(
          document    = document,
          path        = Seq("clients", index, "certificates", loaded.clients(index).certificates.size),
          fingerprint = fingerprint,
        )

  private def append(
    document:    YAMLDocument,
    path:        Seq[String | Int],
    fingerprint: CertificateFingerprint,
  ): YAMLDocument =
    document.set(path, JSONString(fingerprint.canonical))

  private def clientEntry(name: String, fingerprint: CertificateFingerprint): JSONValue =
    JSONObject(
      Seq(
        "name"         -> JSONString(name),
        "certificates" -> JSONArray(IndexedSeq(JSONString(fingerprint.canonical))),
      )
    )

  private def removalPaths(loaded: RelayConfigFile, fingerprint: CertificateFingerprint): Seq[Seq[String | Int]] =
    val gateway = indexes(loaded.gateway_certificates, fingerprint).map(index => Seq("gateway_certificates", index))
    val agent   = indexes(loaded.agent.certificates, fingerprint).map(index => Seq("agent", "certificates", index))
    val clients = loaded.clients.zipWithIndex.reverse.flatMap { (client, clientIndex) =>
      indexes(client.certificates, fingerprint).map(index => Seq("clients", clientIndex, "certificates", index))
    }
    gateway ++ agent ++ clients

  private def indexes(certificates: Seq[CertificateFingerprint], fingerprint: CertificateFingerprint): Seq[Int] =
    certificates.zipWithIndex.collect { case (listed, index) if listed == fingerprint => index }.reverse

  private def rewrite(text: String)(edit: YAMLDocument => YAMLDocument): Either[String, String] =
    try Right(edit(YAML.parseDocument(text)).toYaml)
    catch case NonFatal(error) => Left(error.getClass.getSimpleName)

  private def publish(file: Path, text: String, environment: Map[String, String]): Either[CertificateEditError, Unit] =
    directoryOf(file).flatMap { directory =>
      stage(directory = directory, file = file, text = text).flatMap { pending =>
        read(file = pending, environment = environment) match
          case Left(error) =>
            deleteQuiet(pending)
            Left(retarget(error = error, pending = pending, file = file))
          case Right(_) => commit(pending = pending, file = file)
      }
    }

  // `ConfigError` embeds the path it opened. That path is the temporary file; the operator named `file`.
  private def retarget(error: CertificateEditError, pending: Path, file: Path): CertificateEditError =
    error match
      case CertificateEditError.Rejected(detail) =>
        CertificateEditError.Rejected(detail = detail.replace(pending.toString, file.toString))
      case unread @ CertificateEditError.Unreadable(_, _) => unread
      case stored @ CertificateEditError.NotStored(_)     => stored

  private def directoryOf(file: Path): Either[CertificateEditError, Path] =
    Option(file.toAbsolutePath.normalize().getParent) match
      case Some(directory) => Right(directory)
      case None            => Left(CertificateEditError.NotStored(file = file))

  private def stage(directory: Path, file: Path, text: String): Either[CertificateEditError, Path] =
    val created =
      try Right(Files.createTempFile(directory, ".relay-", ".tmp"))
      catch case _: IOException => Left(CertificateEditError.NotStored(file = file))
    created.flatMap { pending =>
      try
        copyMode(from = file, to = pending)
        Files.writeString(pending, text, UTF_8): Unit
        Right(pending)
      catch
        case _: IOException =>
          deleteQuiet(pending)
          Left(CertificateEditError.NotStored(file = file))
    }

  // The rename replaces relay.yml with the temporary file, so the mode has to be copied first.
  private def copyMode(from: Path, to: Path): Unit =
    try
      val mode = Files.getPosixFilePermissions(from)
      Files.setPosixFilePermissions(to, mode): Unit
    catch case _: UnsupportedOperationException => ()

  private def commit(pending: Path, file: Path): Either[CertificateEditError, Unit] =
    try
      Files.move(pending, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING): Unit
      Right(())
    catch
      case _: IOException =>
        deleteQuiet(pending)
        Left(CertificateEditError.NotStored(file = file))

  private def deleteQuiet(path: Path): Unit =
    try Files.deleteIfExists(path): Unit
    catch case _: IOException => ()

  private def rejected(file: Path, message: String): CertificateEditError =
    CertificateEditError.Rejected(detail = s"$file: $message")
