package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.kernel.CertificateFingerprint
import com.worxbend.obsctl.relay.domain.CertificateHolder
import java.nio.file.Path
import scala.annotation.tailrec

/** `fingerprint` and `cert` are parsed here. The shared argument check allows only `--config`, and these commands
  * also take a certificate file, a fingerprint, or a holder flag.
  */
object CertificateArguments:
  private val HelpFlags     = Set("-h", "--help")
  private val ConfigOption  = "--config"
  private val ClientOption  = "--client"
  private val AgentOption   = "--agent"
  private val GatewayOption = "--gateway"

  def asksForHelp(args: Seq[String]): Boolean = args.exists(HelpFlags.contains)

  def help(args: Seq[String]): String =
    if args.contains("add") then
      "Adds one certificate fingerprint to relay.yml.\n" +
        "obsctl-relay cert add --client NAME | --agent | --gateway <cert.pem> --config relay.yml"
    else if args.contains("remove") then
      "Removes one certificate fingerprint from relay.yml.\n" +
        "obsctl-relay cert remove <fingerprint> --config relay.yml"
    else
      "Lists registered fingerprints by role and name.\nobsctl-relay cert list --config relay.yml"

  def parseFingerprint(args: Seq[String]): Either[String, RelayCommand] = args.toList match
    case Nil                               => Left("fingerprint needs a certificate file")
    case flag :: _ if flag.startsWith("-") => Left(s"unexpected argument '$flag'; see obsctl-relay fingerprint --help")
    case file :: Nil                       => Right(RelayCommand.Fingerprint(certificate = Path.of(file)))
    case _ :: extra :: _                   => Left(s"unexpected argument '$extra'; see obsctl-relay fingerprint --help")

  def parseCert(args: Seq[String]): Either[String, RelayCommand] = args.headOption match
    case None           => Left("cert needs list, add or remove")
    case Some("list")   => parseList(args = args.tail)
    case Some("add")    => parseAdd(args = args.tail)
    case Some("remove") => parseRemove(args = args.tail)
    case Some(other)    => Left(s"unexpected argument '$other'; see obsctl-relay cert --help")

  private def parseList(args: Seq[String]): Either[String, RelayCommand] =
    configOnly(command = "cert list", args = args.toList, config = None)

  @tailrec
  private def configOnly(command: String, args: List[String], config: Option[Path]): Either[String, RelayCommand] =
    args match
      case Nil => config.toRight(s"$command needs --config <relay.yml>").map { file =>
          RelayCommand.CertList(configFile = file)
        }
      case ConfigOption :: Nil                                 => Left(s"$command needs --config <relay.yml>")
      case ConfigOption :: value :: _ if value.startsWith("-") =>
        Left(s"unexpected argument '$value'; see obsctl-relay $command --help")
      case ConfigOption :: _ :: _ if config.isDefined =>
        Left(s"unexpected argument '--config'; see obsctl-relay $command --help")
      case ConfigOption :: value :: rest =>
        configOnly(command = command, args = rest, config = Some(Path.of(value)))
      case flag :: _ if flag.startsWith("-") =>
        Left(s"unexpected argument '$flag'; see obsctl-relay $command --help")
      case value :: _ => Left(s"unexpected argument '$value'; see obsctl-relay $command --help")

  private def parseAdd(args: Seq[String]): Either[String, RelayCommand] =
    collectAdd(remaining = args.toList, config = None, holder = None, certificate = None)

  @tailrec
  private def collectAdd(
    remaining:   List[String],
    config:      Option[Path],
    holder:      Option[CertificateHolder],
    certificate: Option[String],
  ): Either[String, RelayCommand] =
    remaining match
      case Nil                 => finishAdd(config = config, holder = holder, certificate = certificate)
      case ConfigOption :: Nil => Left("cert add needs --config <relay.yml>")
      case ConfigOption :: value :: _ if value.startsWith("-") =>
        Left(s"unexpected argument '$value'; see obsctl-relay cert add --help")
      case ConfigOption :: _ :: _ if config.isDefined =>
        Left("unexpected argument '--config'; see obsctl-relay cert add --help")
      case ConfigOption :: value :: rest =>
        collectAdd(remaining = rest, config = Some(Path.of(value)), holder = holder, certificate = certificate)
      case ClientOption :: (name :: rest) if !name.startsWith("-") && !name.isBlank =>
        oneHolder(current = holder, chosen = CertificateHolder.Client(name = name)) match
          case Left(problem) => Left(problem)
          case Right(place)  =>
            collectAdd(remaining = rest, config = config, holder = Some(place), certificate = certificate)
      case ClientOption :: _   => Left("cert add needs a client name")
      case AgentOption :: rest =>
        oneHolder(current = holder, chosen = CertificateHolder.Agent) match
          case Left(problem) => Left(problem)
          case Right(place)  =>
            collectAdd(remaining = rest, config = config, holder = Some(place), certificate = certificate)
      case GatewayOption :: rest =>
        oneHolder(current = holder, chosen = CertificateHolder.Gateway) match
          case Left(problem) => Left(problem)
          case Right(place)  =>
            collectAdd(remaining = rest, config = config, holder = Some(place), certificate = certificate)
      case flag :: _ if flag.startsWith("-") =>
        Left(s"unexpected argument '$flag'; see obsctl-relay cert add --help")
      case value :: _ if certificate.isDefined =>
        Left(s"unexpected argument '$value'; see obsctl-relay cert add --help")
      case value :: rest =>
        collectAdd(remaining = rest, config = config, holder = holder, certificate = Some(value))

  private def oneHolder(
    current: Option[CertificateHolder],
    chosen:  CertificateHolder,
  ): Either[String, CertificateHolder] =
    current match
      case None    => Right(chosen)
      case Some(_) => Left("choose one of --client NAME, --agent or --gateway")

  private def finishAdd(
    config:      Option[Path],
    holder:      Option[CertificateHolder],
    certificate: Option[String],
  ): Either[String, RelayCommand] =
    for
      file  <- config.toRight("cert add needs --config <relay.yml>")
      place <- holder.toRight("cert add needs one of --client NAME, --agent or --gateway")
      pem   <- certificate.toRight("cert add needs a certificate file")
    yield RelayCommand.CertAdd(configFile = file, holder = place, certificate = Path.of(pem))

  private def parseRemove(args: Seq[String]): Either[String, RelayCommand] =
    collectRemove(remaining = args.toList, config = None, fingerprint = None)

  @tailrec
  private def collectRemove(
    remaining:   List[String],
    config:      Option[Path],
    fingerprint: Option[String],
  ): Either[String, RelayCommand] =
    remaining match
      case Nil                 => finishRemove(config = config, fingerprint = fingerprint)
      case ConfigOption :: Nil => Left("cert remove needs --config <relay.yml>")
      case ConfigOption :: value :: _ if value.startsWith("-") =>
        Left(s"unexpected argument '$value'; see obsctl-relay cert remove --help")
      case ConfigOption :: _ :: _ if config.isDefined =>
        Left("unexpected argument '--config'; see obsctl-relay cert remove --help")
      case ConfigOption :: value :: rest =>
        collectRemove(remaining = rest, config = Some(Path.of(value)), fingerprint = fingerprint)
      case flag :: _ if flag.startsWith("-") =>
        Left(s"unexpected argument '$flag'; see obsctl-relay cert remove --help")
      case value :: _ if fingerprint.isDefined =>
        Left(s"unexpected argument '$value'; see obsctl-relay cert remove --help")
      case value :: rest =>
        collectRemove(remaining = rest, config = config, fingerprint = Some(value))

  private def finishRemove(config: Option[Path], fingerprint: Option[String]): Either[String, RelayCommand] =
    config match
      case None       => Left("cert remove needs --config <relay.yml>")
      case Some(file) =>
        fingerprint match
          case None       => Left("cert remove needs a fingerprint")
          case Some(text) =>
            CertificateFingerprint.parse(text = text).left.map(_.message).map { parsed =>
              RelayCommand.CertRemove(configFile = file, fingerprint = parsed)
            }
