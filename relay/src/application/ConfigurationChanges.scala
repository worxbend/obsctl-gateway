package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.protocol.obs.ObsCloseCode
import com.worxbend.obsctl.relay.domain.{ConfigurationRevision, OpenClients, PlainDoor, RelayConfigSlot}
import scala.util.control.NonFatal
import wvlet.uni.log.LogSupport

/** Applies one validated revision: the snapshot first, then the closes SPEC 4.2 rule 8 names for what it removed. */
final class ConfigurationChanges(
  slot:     RelayConfigSlot,
  door:     PlainDoor,
  control:  AgentControl,
  sessions: AgentSessions,
  clients:  OpenClients,
) extends LogSupport:
  private val PolicyViolation         = 1008
  private val CertificateRemoved      = "certificate removed"
  private val PlainDoorSwitchedOff    = "the plain door is switched off"
  private val AgentCertificateRemoved = "the agent certificate was removed"

  def apply(revision: ConfigurationRevision): Unit =
    slot.replace(config = revision.applied)
    if control.presentedFingerprintIsIn(fingerprints = revision.removedAgentFingerprints) then revokeAgent()
    else closeRemovedClients(revision                = revision)
    if revision.plainDoorStopped then stopPlainDoor()
    if revision.plainDoorStarted then startPlainDoor()
    if revision.gatewayCertificatesChanged then
      control.sendTrustUpdate(certificates = revision.applied.trust.gatewayCertificates.toSet)
    if revision.restartKeys.nonEmpty then warn(s"restart required to apply ${revision.restartKeys.mkString(", ")}")

  private def closeRemovedClients(revision: ConfigurationRevision): Unit =
    revision.removedClientFingerprints.foreach { fingerprint =>
      clients.closeCertificate(
        fingerprint = fingerprint,
        code        = ObsCloseCode.SessionInvalidated.code,
        reason      = CertificateRemoved,
      )
    }

  /** Data channels first: closing the client first would close them with 1000, "the client left". */
  private def revokeAgent(): Unit =
    sessions.closeDataChannels(code = PolicyViolation, reason             = AgentCertificateRemoved)
    clients.closeAll(code           = AgentControl.ServiceRestart, reason = AgentCertificateRemoved)
    control.disconnectHeld(code     = PolicyViolation, reason             = AgentCertificateRemoved)

  private def stopPlainDoor(): Unit =
    clients.closePlainDoor(code = AgentControl.ServiceRestart, reason = PlainDoorSwitchedOff)
    door.stopPlain()

  /** A port that is taken is logged. The process keeps running; `/healthz` shows the door is down. */
  private def startPlainDoor(): Unit =
    try door.startPlain()
    catch case NonFatal(error) => warn(s"the plain door did not start: ${error.getMessage}")
