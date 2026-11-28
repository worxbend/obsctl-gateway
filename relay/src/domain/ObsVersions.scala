package com.worxbend.obsctl.relay.domain

import com.worxbend.obsctl.protocol.obs.{AuthenticationParameters, Hello}

/** The versions of the OBS behind the agent, which every Hello carries (SPEC 4.2 rule 3, F3). */
final case class ObsVersions(obsStudioVersion: Option[String], obsWebSocketVersion: String, rpcVersion: Int):
  def hello(authentication: AuthenticationParameters): Hello =
    Hello(
      obsStudioVersion    = obsStudioVersion.getOrElse(Hello.UnknownObsStudioVersion),
      obsWebSocketVersion = obsWebSocketVersion,
      rpcVersion          = rpcVersion,
      authentication      = Some(authentication),
    )

object ObsVersions:
  /** A reachable OBS whose versions the agent did not report cannot fill a Hello, so it counts as unreachable. */
  def of(status: AgentStatus): Either[ClientRefusal, ObsVersions] = status match
    case AgentStatus.Offline                      => Left(ClientRefusal.AgentOffline)
    case AgentStatus.Online(obs) if obs.reachable =>
      obs.obsWebSocketVersion
        .zip(obs.rpcVersion)
        .map((webSocketVersion, rpcVersion) =>
          ObsVersions(
            obsStudioVersion    = obs.obsStudioVersion,
            obsWebSocketVersion = webSocketVersion,
            rpcVersion          = rpcVersion,
          )
        )
        .toRight(ClientRefusal.ObsUnreachable)
    case AgentStatus.Online(_) => Left(ClientRefusal.ObsUnreachable)
