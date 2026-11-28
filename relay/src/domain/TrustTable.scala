package com.worxbend.obsctl.relay.domain

import com.worxbend.obsctl.kernel.CertificateFingerprint

final case class TrustedClient(name: String, certificates: Seq[CertificateFingerprint])

/** Whose certificate a registered fingerprint is. The relay's own certificate is registered but is no caller role. */
enum CertificateHolder:
  case Gateway
  case Agent
  case Client(name: String)

  def description: String = this match
    case Gateway      => "the relay itself"
    case Agent        => "the agent"
    case Client(name) => s"client '$name'"

/** The certificate lists of one configuration, checked so that every fingerprint has exactly one holder (SPEC 4.4). */
final class TrustTable private (
  val gatewayCertificates: Seq[CertificateFingerprint],
  val agentCertificates:   Seq[CertificateFingerprint],
  val clients:             Seq[TrustedClient],
  roles:                   Map[CertificateFingerprint, CallerRole],
) extends TrustRegistry:
  def roleOf(fingerprint: CertificateFingerprint): Option[CallerRole] = roles.get(fingerprint)

object TrustTable:
  def from(
    gateway: Seq[CertificateFingerprint],
    agent:   Seq[CertificateFingerprint],
    clients: Seq[TrustedClient],
  ): Either[RelayConfigError, TrustTable] =
    val holdings = gateway.map(_ -> CertificateHolder.Gateway) ++ agent.map(_ -> CertificateHolder.Agent) ++
      clients.flatMap(client => client.certificates.map(_ -> CertificateHolder.Client(name = client.name)))
    for
      _ <- uniqueNames(clients = clients)
      _ <- oneHolderEach(holdings = holdings)
    yield new TrustTable(
      gatewayCertificates = gateway.distinct,
      agentCertificates   = agent.distinct,
      clients             = clients.map(client => client.copy(certificates = client.certificates.distinct)),
      roles               = holdings.collect(callerRole).toMap,
    )

  private val callerRole
    : PartialFunction[(CertificateFingerprint, CertificateHolder), (CertificateFingerprint, CallerRole)] =
    case (fingerprint, CertificateHolder.Agent)        => fingerprint -> CallerRole.Agent
    case (fingerprint, CertificateHolder.Client(name)) => fingerprint -> CallerRole.Client(name = name)

  private def uniqueNames(clients: Seq[TrustedClient]): Either[RelayConfigError, Unit] =
    val names = clients.map(_.name)
    names.diff(names.distinct).headOption.map(name => RelayConfigError.DuplicateClientName(name = name)).toLeft(())

  // The same fingerprint listed twice for one holder is still one role; for two holders it is ambiguous.
  private def oneHolderEach(holdings: Seq[(CertificateFingerprint, CertificateHolder)])
    : Either[RelayConfigError, Unit] =
    val holders = holdings.groupMap(_._1)(_._2)
    holdings
      .map(_._1)
      .distinct
      .map(fingerprint => fingerprint -> holders(fingerprint).distinct)
      .collectFirst {
        case (fingerprint, several) if several.sizeIs > 1 =>
          RelayConfigError.FingerprintWithSeveralRoles(fingerprint = fingerprint, holders = several)
      }
      .toLeft(())
