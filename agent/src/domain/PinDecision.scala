package com.worxbend.obsctl.agent.domain

import com.worxbend.obsctl.kernel.CertificateFingerprint

/** Rule 6 of SPEC 4.3: a pin set is applied only when it is not empty and contains this connection's certificate. */
enum PinDecision:
  case Apply(pins: Set[CertificateFingerprint])
  case Refuse(reason: String)

object PinDecision:
  def decide(
    offered:    Set[CertificateFingerprint],
    connection: Option[CertificateFingerprint],
  ): PinDecision =
    connection match
      case None =>
        PinDecision.Refuse(reason = "the connection certificate is not known")
      case Some(_) if offered.isEmpty =>
        PinDecision.Refuse(reason = "the offered pin set is empty")
      case Some(seen) if !offered.contains(seen) =>
        PinDecision.Refuse(reason =
          s"the offered pin set does not contain the connection certificate ${seen.canonical}"
        )
      case Some(_) =>
        PinDecision.Apply(pins = offered)
