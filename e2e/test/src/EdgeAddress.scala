package com.worxbend.obsctl.e2e

/** An edge that is already running.
  *
  * `OBSCTL_STACK_ADDRESS` is `host:tlsPort` or `host:tlsPort:plainPort` (an IPv4 address or a hostname, not IPv6).
  * When it is set, the fixture dials that edge and starts nothing of its own. The stack must already present the
  * test-kit certificates, the gateway password from `OBSCTL_GATEWAY_PASSWORD`, and an agent. S11 also needs the plain
  * port, and that plain door switched off. When the variable is absent, the fixture starts Caddy, the relay, the
  * agent and a fake OBS.
  */
final case class EdgeAddress(host: String, tlsPort: Int, plainPort: Option[Int])

object EdgeAddress:
  val Variable: String = "OBSCTL_STACK_ADDRESS"

  private val MaxPort = 65535

  def from(environment: Map[String, String]): Either[String, Option[EdgeAddress]] =
    environment.get(Variable) match
      case None        => Right(None)
      case Some(value) => parse(text = value).map(address => Some(address))

  def parse(text: String): Either[String, EdgeAddress] =
    val trimmed = text.trim
    if trimmed.isEmpty then Left(s"$Variable is blank")
    else if trimmed.contains('[') then Left(s"$Variable does not accept an IPv6 host")
    else
      trimmed.split(":", -1).toSeq match
        case Seq(host, tls) if !host.isBlank =>
          port(text = tls).map(tlsPort => EdgeAddress(host = host, tlsPort = tlsPort, plainPort = None))
        case Seq(host, tls, plain) if !host.isBlank =>
          for
            tlsPort   <- port(text = tls)
            plainPort <- port(text = plain)
          yield EdgeAddress(host = host, tlsPort = tlsPort, plainPort = Some(plainPort))
        case _ => Left(s"$Variable must be host:tlsPort or host:tlsPort:plainPort")

  private def port(text: String): Either[String, Int] =
    text.toIntOption
      .filter(value => value >= 1 && value <= MaxPort)
      .toRight(s"$Variable port '$text' is outside 1 to $MaxPort")
