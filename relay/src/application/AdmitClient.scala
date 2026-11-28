package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.relay.domain.{AgentPresence, ClientRefusal, ObsVersions}

/** Decides before the upgrade whether a client may open a WebSocket (SPEC 4.2 rule 2), and with which OBS versions its
  * Hello goes out. The limits (T2.3), the lockout and the address allow-list (T2.5) join this decision.
  */
final class AdmitClient(presence: AgentPresence):
  def apply(subprotocols: Seq[String]): Either[ClientRefusal, ObsVersions] =
    for
      _ <- Either.cond(!AdmitClient.asksOnlyForMsgPack(subprotocols = subprotocols), (), ClientRefusal.MsgPackRequested)
      versions <- ObsVersions.of(status = presence.status)
    yield versions

object AdmitClient:
  /** The relay speaks JSON only. `obswebsocket.json`, or no subprotocol at all, is JSON. */
  val MsgPack: String = "obswebsocket.msgpack"
  val Json: String    = "obswebsocket.json"

  /** A client that also offers JSON is served JSON (SPEC 4.2 rule 2). */
  private def asksOnlyForMsgPack(subprotocols: Seq[String]): Boolean =
    subprotocols.contains(MsgPack) && !subprotocols.contains(Json)
