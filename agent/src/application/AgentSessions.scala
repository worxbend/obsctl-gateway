package com.worxbend.obsctl.agent.application

import com.worxbend.obsctl.agent.domain.{GatewayDialer, ObsConnector}
import com.worxbend.obsctl.protocol.tunnel.{AgentMessage, RelayMessage, SessionFailure, SessionId}
import java.util.concurrent.ConcurrentHashMap
import scala.util.control.NonFatal
import wvlet.uni.log.LogSupport

/** The client sessions the relay asked for. Each has its own OBS connection and data channel (SPEC 4.2 rule 7) and is
  * opened on its own virtual thread, because opening blocks for up to the OBS timeout and the control channel must
  * keep reading meanwhile; a session that fails ends only itself.
  */
final class AgentSessions(obs: ObsConnector, gateway: GatewayDialer, sessionLog: SessionLog) extends LogSupport:
  private val live = ConcurrentHashMap[SessionId, BridgedSession]()

  /** Opens the session `request` names; `reply` carries `SessionReady` or `SessionFailed` to the relay. */
  def open(request: RelayMessage.OpenSession, reply: AgentMessage => Unit): Unit =
    val sessionId                    = request.sessionId
    lazy val session: BridgedSession =
      BridgedSession(
        request    = request,
        reply      = reply,
        onEnd      = () => live.remove(sessionId, session): Unit,
        sessionLog = sessionLog,
      )
    if Option(live.putIfAbsent(sessionId, session)).isDefined then
      warn(s"session ${sessionId.text} is already open; the second OpenSession is ignored")
    else
      sessionLog.sessionOpened(session = sessionId.text)
      Thread
        .ofVirtual()
        .name(s"session-${sessionId.text}")
        .start(() => establish(session = session, sessionId = sessionId, reply = reply)): Unit

  def cancel(sessionId: SessionId): Unit = Option(live.get(sessionId)).foreach(_.cancel())

  /** Closes every session; the agent is stopping. */
  def stopAll(): Unit = live.values.forEach(_.stop())

  private def establish(session: BridgedSession, sessionId: SessionId, reply: AgentMessage => Unit): Unit =
    try session.establish(obs = obs, gateway = gateway)
    catch
      case NonFatal(defect) =>
        error(s"session ${sessionId.text} failed to open", defect)
        // Sampled before `stop`, which drops the phase. After `SessionReady` the relay already has the session, so a
        // later defect just ends it.
        val told = session.relayWasTold
        session.stop()
        if !told then
          sessionLog.refused(session = sessionId.text, reason = SessionFailure.Internal.productPrefix)
          reply(AgentMessage.SessionFailed(sessionId = sessionId, reason = SessionFailure.Internal))
