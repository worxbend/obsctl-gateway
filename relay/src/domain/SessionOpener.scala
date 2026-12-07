package com.worxbend.obsctl.relay.domain

import com.worxbend.obsctl.protocol.tunnel.SessionId

/** Opens the upstream OBS session of an authenticated client (SPEC 4.2 rule 5); `AgentSessions` does it through the
  * agent.
  */
trait SessionOpener:
  /** Returns at once. From then on, and from any thread, the session may hear `ready`, `failed`, `deliver` and
    * `upstreamClosed`.
    */
  def open(client: IdentifiedClient, session: ClientSession): UpstreamSession

/** The client's side of a session whose upstream is being opened or is open. */
trait ClientSession:
  /** OBS identified the upstream session; the client gets its Identified now, before any upstream frame. It sends to
    * the client, so it may block for up to the write timeout (F19); call it from a thread that may wait.
    */
  def ready(negotiatedRpcVersion: Int): Unit

  /** The upstream session cannot be opened; the client is closed with 1011 (SPEC 4.2 rule 9). */
  def failed(): Unit

  /** A frame from OBS, passed to the client unchanged once it is identified, and held until then (SPEC 4.3 rule 3). */
  def deliver(frame: String): Unit

  /** The upstream closed with this code; the client is closed too (SPEC 4.2 rule 8). */
  def upstreamClosed(code: Int, reason: String): Unit

  /** Stored before `open` can block in `send`, so a refusal during that wait still has an id. */
  def adopt(sessionId: SessionId): Unit = ()

/** Where an identified client's frames go. */
trait UpstreamSession:
  /** The id `open` returned with this upstream. */
  def sessionId: SessionId

  def send(frame: String): Unit

  /** The client is gone, or was closed before Identified. Closing twice is harmless. */
  def close(): Unit
