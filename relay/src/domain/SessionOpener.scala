package com.worxbend.obsctl.relay.domain

/** Opens the upstream OBS session of an authenticated client (SPEC 4.2 rule 5); T1.11 does it through the agent. */
trait SessionOpener:
  /** Returns at once. The session then hears `failed` at any time, or `ready` once this call has returned. */
  def open(client: IdentifiedClient, session: ClientSession): UpstreamSession

/** The client's side of a session whose upstream is being opened. */
trait ClientSession:
  /** OBS identified the upstream session; the client gets its Identified now, before any upstream frame. */
  def ready(negotiatedRpcVersion: Int): Unit

  /** The upstream session cannot be opened; the client is closed with 1011 (SPEC 4.2 rule 9). */
  def failed(): Unit

/** Where an identified client's frames go. */
trait UpstreamSession:
  def send(frame: String): Unit

  /** The client is gone, or was closed before Identified. */
  def close(): Unit
