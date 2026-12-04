package com.worxbend.obsctl.agent.adapter

import com.worxbend.obsctl.agent.domain.{AgentConfig, AgentConfigError, AgentIdentity, GatewayEndpoint, ObsEndpoint}
import com.worxbend.obsctl.kernel.{CertificateFingerprint, ConfigFile}
import java.net.{URI, URISyntaxException}
import java.nio.file.Path

/** Reads the agent's `config.yml`, its identity password file and the OBS password variable into a validated snapshot.
  */
final class AgentConfigReader(environment: Map[String, String]):
  import AgentConfigReader.*

  def read(file: Path): Either[AgentConfigError, AgentConfig] =
    ConfigFile
      .load[AgentConfigFile](file = file, environment = environment)
      .left
      .map(error => AgentConfigError.Unloadable(error = error))
      .flatMap(loaded => toSnapshot(configFile = file, file = loaded))

  private def toSnapshot(configFile: Path, file: AgentConfigFile): Either[AgentConfigError, AgentConfig] =
    for
      gateway <- gatewayEndpoint(section = file.gateway)
      obsUrl  <- webSocketUrl(key = "obs.url", text = file.obs.url)
    yield AgentConfig(
      gateway   = gateway,
      identity  = AgentIdentity(file = file.identity.file, password = file.identity.password_file),
      obs       = ObsEndpoint(url = obsUrl, password = file.obs.password_env),
      directory = directoryOf(configFile),
    )

  private def directoryOf(configFile: Path): Path =
    val absolute = configFile.toAbsolutePath.normalize
    Option(absolute.getParent).getOrElse(absolute)

  private def gatewayEndpoint(section: GatewaySection): Either[AgentConfigError, GatewayEndpoint] =
    for
      host <- Either.cond(!section.host.isBlank, section.host, AgentConfigError.BlankValue(key = "gateway.host"))
      port <- gatewayPort(value = section.port)
      certificates <- pinSet(certificates = section.certificates)
    yield GatewayEndpoint(host = host, port = port, certificates = certificates)

  private def gatewayPort(value: Int): Either[AgentConfigError, Int] =
    Either.cond(
      value >= 1 && value <= MaxPort,
      value,
      AgentConfigError.OutOfRange(key = "gateway.port", value = value, range = s"between 1 and $MaxPort"),
    )

  // An empty pin set would trust no relay at all (SPEC 4.3 rule 6).
  private def pinSet(certificates: Seq[CertificateFingerprint]): Either[AgentConfigError, Set[CertificateFingerprint]] =
    Either.cond(certificates.nonEmpty, certificates.toSet, AgentConfigError.EmptyList(key = "gateway.certificates"))

  private def webSocketUrl(key: String, text: String): Either[AgentConfigError, String] =
    parseUri(text = text)
      .filter(uri => Option(uri.getScheme).contains("ws") && Option(uri.getHost).isDefined)
      .map(_ => text)
      .toRight(AgentConfigError.NotWebSocketUrl(key = key, text = text))

object AgentConfigReader:
  private val MaxPort = 65535

  private def parseUri(text: String): Option[URI] =
    try Some(URI(text))
    catch case _: URISyntaxException => None
