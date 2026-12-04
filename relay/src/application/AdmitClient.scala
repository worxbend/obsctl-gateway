package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.relay.domain.{AgentPresence, ClientRefusal, ObsVersions, SessionCapacity, SessionPermit}

/** A client the filter has admitted, and the slot that counts until its socket closes. */
final case class AdmittedClient(versions: ObsVersions, permit: SessionPermit)

/** Decides before the upgrade whether a client may open a WebSocket (SPEC 4.2 rule 2), and with which OBS versions its
  * Hello goes out. A refusal does not take a slot. The allow-list and the lockout are decided in `ClientRoute` before
  * this, so a blocked address never takes a slot and is not answered with 503.
  */
final class AdmitClient(presence: AgentPresence, capacity: SessionCapacity):
  def apply(subprotocols: Seq[String]): Either[ClientRefusal, AdmittedClient] =
    for
      _ <-
        Either.cond(!AdmitClient.asksOnlyForMsgPack(subprotocols = subprotocols), (), ClientRefusal.MsgPackRequested)
      versions <- ObsVersions.of(status = presence.status)
      permit   <- capacity.tryReserve()
    yield AdmittedClient(versions = versions, permit = permit)

object AdmitClient:
  /** The relay speaks JSON only. `obswebsocket.json`, or no subprotocol at all, is JSON. */
  val MsgPack: String = "obswebsocket.msgpack"
  val Json: String    = "obswebsocket.json"

  /** A client that also offers JSON is served JSON (SPEC 4.2 rule 2). */
  private def asksOnlyForMsgPack(subprotocols: Seq[String]): Boolean =
    subprotocols.contains(MsgPack) && !subprotocols.contains(Json)
