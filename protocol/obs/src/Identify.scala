package com.worxbend.obsctl.protocol.obs

/** The client's answer to Hello (op 1). An absent `eventSubscriptions` stays absent (SPEC 4.3 rule 4). */
final case class Identify(rpcVersion: Int, authentication: Option[String], eventSubscriptions: Option[Long]):
  /** Shows only whether `authentication` is present: it proves the password for this challenge (SPEC 5, Logging). */
  override def toString: String =
    s"Identify($rpcVersion,${authentication.map(_ => Identify.Redacted)},$eventSubscriptions)"

object Identify:
  private val Redacted = "<redacted>"
