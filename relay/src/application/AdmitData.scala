package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.protocol.tunnel.SessionId
import com.worxbend.obsctl.relay.domain.DataRefusal

/** Decides before the upgrade whether a caller may open the data route (SPEC 4.3): the agent's certificate, then a
  * session that waits for its channel, which this claims. The certificate comes first, so no one else learns which
  * session ids are waiting.
  */
final class AdmitData(admitAgent: AdmitAgent, sessions: AgentSessions):
  def apply(certificateHeader: Seq[String], sessionHeader: Seq[String]): Either[DataRefusal, SessionId] =
    for
      _ <- admitAgent(certificateHeader = certificateHeader).left.map(refusal =>
             DataRefusal.NotTheAgent(refusal = refusal)
           )
      sessionId <- AdmitData.sessionOf(sessionHeader = sessionHeader)
      _ <- Either.cond(sessions.claim(sessionId = sessionId), (), DataRefusal.NoWaitingSession(sessionId = sessionId))
    yield sessionId

object AdmitData:
  /** The agent sends the header once, with the exact form `OpenSession` carried. */
  private def sessionOf(sessionHeader: Seq[String]): Either[DataRefusal, SessionId] = sessionHeader match
    case Seq(text) => SessionId.parse(text = text).toRight(DataRefusal.UnreadableSession)
    case _         => Left(DataRefusal.UnreadableSession)
