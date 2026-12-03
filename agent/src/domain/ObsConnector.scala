package com.worxbend.obsctl.agent.domain

import com.worxbend.obsctl.protocol.tunnel.{ObsStatus, SessionFailure}

/** The agent's way to the local OBS. Each call opens its own connection; none is shared (SPEC 4.2 rule 7). */
trait ObsConnector:
  /** Opens a connection for one client session and completes the OBS handshake with the local password. OBS's Hello
    * and Identified are consumed here (SPEC 4.3 rule 1); every later frame from OBS goes to `sink`.
    */
  def open(request: ObsSessionRequest, sink: ObsFrameSink): Either[SessionFailure, ObsPipe]

  /** One light connection that stays open after Identified and reports reachability. It subscribes to no events. */
  def watch(sink: ObsFrameSink): Either[SessionFailure, ObsSight]

  /** Connects once, reads OBS's Hello and leaves. An OBS that cannot be reached is a status, not a failure. */
  def probe(): ObsStatus

object ObsConnector:
  val Unreachable: ObsStatus =
    ObsStatus(reachable = false, obsStudioVersion = None, obsWebSocketVersion = None, rpcVersion = None)
