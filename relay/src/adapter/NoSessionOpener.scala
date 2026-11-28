package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.relay.domain.{ClientSession, IdentifiedClient, SessionOpener, UpstreamSession}

/** Stands in until sessions are paired with the agent (T1.11): an authenticated client is closed with 1011, as when its
  * session cannot be opened (SPEC 4.2 rule 9).
  */
final class NoSessionOpener extends SessionOpener:
  def open(client: IdentifiedClient, session: ClientSession): UpstreamSession =
    session.failed()
    NoSessionOpener.NoUpstream

object NoSessionOpener:
  private object NoUpstream extends UpstreamSession:
    def send(frame: String): Unit = ()

    def close(): Unit = ()
